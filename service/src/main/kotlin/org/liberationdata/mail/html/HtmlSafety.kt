package org.liberationdata.mail.html

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.safety.Cleaner
import org.jsoup.safety.Safelist
import java.util.Locale

/*
 * Mail's HTML, made safe to show. The UI shows it in a sandboxed iframe with no scripts and a Content Security Policy
 * that loads nothing remote (see src/mailHtml.ts); this is the first line, so the HTML the UI gets is already harmless:
 *
 *  - only layout and text elements and their presentational attributes stay (tables, fonts, inline styles and
 *    <style>, which mail lives on); scripts, forms, frames, objects, embeds, SVG, <link>, <meta>, <base> and every
 *    event handler (`onload`, `onerror`, …) go, and so does any `javascript:` or other non-web link;
 *  - remote pictures are not loaded: an <img> with an http(s) (or protocol-relative) src keeps it as
 *    `data-remote-src` and loses its src, so nothing is fetched until the reader asks ("Load Images", as Apple
 *    Mail's privacy default). `remoteImages` says whether there were any (pictures, or CSS `url()`s, which the
 *    iframe's policy blocks);
 *  - a picture the message carries itself (`cid:`) points at the service's copy of it ([cidUrl]);
 *  - links open outside the mail (target _blank, no opener, no referrer);
 *  - what is dropped that a draft made elsewhere would lose, were it replaced by what is shown (#43: a tel: link, a
 *    list item's own number, hidden words, a frame), is marked `data-dropped` on the element that held it.
 */
object HtmlSafety {

    data class Safe(val html: String, val remoteImages: Boolean)

    private val safelist: Safelist = Safelist.relaxed()
        .addTags(
            "style", "center", "font", "span", "div", "hr", "u", "s", "strike", "small", "big", "abbr", "address", "del", "ins",
            "mark", "section", "article", "header", "footer", "main", "figure", "figcaption", "tt", "kbd", "samp", "var",
        )
        .addAttributes(":all", "style", "class", "align", "valign", "width", "height", "bgcolor", "border", "dir", "lang", "title", "id")
        .addAttributes("table", "cellpadding", "cellspacing")
        .addAttributes("font", "color", "face", "size")
        .addAttributes("img", "data-remote-src")
        .addAttributes(":all", "data-dropped")
        .removeProtocols("a", "href", "ftp")
        // Pictures only from the message itself (cid:) or written into it (data:): remote ones were moved aside first.
        .removeProtocols("img", "src", "http", "https")
        .addProtocols("img", "src", "cid", "data")
        .preserveRelativeLinks(true)

    /** Links kept, or that say nothing: the iPhone's own, put on a date or an address it found in the text. */
    private val keptLink = Regex("""^\s*(https?|mailto|x-apple-data-detectors):""", RegexOption.IGNORE_CASE)
    private const val DROPPED = "li[value], ol[reversed], [hidden], svg, math, video, audio, iframe, object, embed, input, textarea, select"

    private val remoteUrl = Regex("""url\(\s*['"]?\s*(https?:|//)""", RegexOption.IGNORE_CASE)

    fun sanitize(html: String, cidUrl: (String) -> String? = { null }): Safe {
        val dirty = Jsoup.parse(html)
        var remote = false
        // <style> in the head is kept: mail styles itself there as often as inline.
        for (style in dirty.head().select("style").reversed()) dirty.body().prependChild(style)
        for (img in dirty.select("img[src]")) {
            val src = img.attr("src").trim()
            val lower = src.lowercase(Locale.ROOT)
            if (lower.startsWith("http:") || lower.startsWith("https:") || lower.startsWith("//")) {
                img.attr("data-remote-src", if (lower.startsWith("//")) "https:$src" else src)
                img.removeAttr("src")
                remote = true
            }
        }
        // Only what the attribute held as a web address may be put back as a src.
        for (img in dirty.select("img[data-remote-src]")) {
            val v = img.attr("data-remote-src").lowercase(Locale.ROOT)
            if (!v.startsWith("http:") && !v.startsWith("https:")) img.removeAttr("data-remote-src")
        }
        if (dirty.select("[style]").any { remoteUrl.containsMatchIn(it.attr("style")) } ||
            dirty.select("style").any { remoteUrl.containsMatchIn(it.data()) } ||
            dirty.select("[background]").any { it.attr("background").isNotBlank() }
        ) remote = true

        // The body's own colour and style, which the cleaner would drop with the <body>, on a wrapper instead.
        val body = dirty.body()
        val wrapper = Element("div").addClass("mail-body")
        for (a in listOf("style", "bgcolor", "dir")) if (body.hasAttr(a)) wrapper.attr(a, body.attr(a))
        wrapper.appendChildren(body.childNodes().toList())
        body.appendChild(wrapper)

        for (e in wrapper.select(DROPPED) + wrapper.select("a[href]").filter { !keptLink.containsMatchIn(it.attr("href")) }) e.parent()?.attr("data-dropped", "")

        val clean: Document = Cleaner(safelist).clean(dirty)
        for (img in clean.select("img[src]")) {
            val src = img.attr("src")
            if (src.lowercase(Locale.ROOT).startsWith("cid:")) {
                val url = cidUrl(src.substring(4).trim().removePrefix("<").removeSuffix(">"))
                if (url != null) img.attr("src", url) else img.removeAttr("src")
            }
        }
        for (a in clean.select("a[href]")) {
            a.attr("target", "_blank")
            a.attr("rel", "noopener noreferrer")
        }
        clean.outputSettings().prettyPrint(false)
        return Safe(clean.body().html(), remote)
    }

    /** The words of an HTML body, for search and as a reader's text when there is no plain part. */
    fun text(html: String): String {
        val doc = Jsoup.parse(html)
        doc.select("style, script, head, title").remove()
        // Blocks and line breaks as line breaks, so passages are sentences rather than one long line.
        // Marked by a character no text has, as text() makes every line break a space.
        doc.select("br").after("\uFDD0")
        doc.select("p, div, tr, li, h1, h2, h3, h4, h5, h6, blockquote, table").after("\uFDD0")
        return doc.body().text().replace('\uFDD0', '\n').lines().joinToString("\n") { it.trim() }
            .replace(Regex("\n{3,}"), "\n\n").trim()
    }
}
