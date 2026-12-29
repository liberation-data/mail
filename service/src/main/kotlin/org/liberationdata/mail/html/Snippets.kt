package org.liberationdata.mail.html

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Entities
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Tag
import org.jsoup.select.NodeFilter
import org.jsoup.select.NodeTraversor
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The line the list shows under a message's subject: the start of its text as the reader shows it, on one line, at
 * most [LENGTH] characters. Every snippet is made here, whatever it is made from:
 *
 *  - a body ([ofBody]): its text/plain part, quoted lines (`>`) left out; or, when there is none or the "plain" part
 *    is really HTML ([isHtml]: it starts with markup), the HTML's visible words;
 *  - a provider's own snippet ([ofProvider]): Gmail's comes HTML-escaped (`&#39;`), and holds markup when the
 *    message's text was HTML, cut off wherever its 200 characters end, often in the middle of a tag.
 *
 * HTML's words are read with jsoup, as the reader's are, from its first [MAX_INPUT] characters: scripts, styles and
 * the head go, and so does anything hidden from the reader (`display:none`, `visibility:hidden`, `mso-hide:all`,
 * `hidden`) except a preheader: hidden words before the first visible ones, which senders write as the preview and
 * Gmail and Apple Mail show. Entities are decoded, and the invisible characters mail pads preheaders with are dropped.
 *
 * Codes for padding left in a snippet's text are decoded as it is made into one line ([line]), so the padding goes:
 * senders write a preview's padding as codes (`&zwnj;`, `&#8199;`) in a text/plain part, or escaped once too often in
 * their HTML (`&amp;zwnj;`); shown as codes they are noise, never words (#644). Any other code in the text (`&amp;`,
 * `&lt;div&gt;` in a developer's mail) is what was written, and stays. The reader shows the message as it is.
 */
object Snippets {

    const val LENGTH = 200

    /** Padding characters, for [invisible], [space] and [padding]: ones that show as nothing, the joiners, and spaces. */
    private const val INVISIBLE = "\u00AD\u034F\u200B\u2060\uFEFF"
    private const val JOINERS = "\u200C\u200D"
    private const val SPACES = "\\s\u00A0\u2007\u202F"

    /** The version of these rules: raise it when they change what a stored snippet or body would be, so it is made again ([org.liberationdata.mail.store.SnippetRepair]). */
    const val RULES = 2

    /** The most of a body read for its snippet: plenty for the start of its words, past even a long `<style>`. */
    const val MAX_INPUT = 512 * 1024

    /** Markup a text starts with (after spaces and padding): an element's tag, whole or cut off, a comment or a doctype. */
    private val leadingMarkup = Regex("""^[$SPACES$INVISIBLE$JOINERS]*(?:<!(?:--|doctype\b)|</?([a-zA-Z][a-zA-Z0-9]*)(?=[\s/>]|$))""", RegexOption.IGNORE_CASE)
    /** An element's tag with an attribute (`<div class=`), which prose's `<b>` or `<table>` hasn't. */
    private val tagWithAttribute = Regex("""<([a-zA-Z][a-zA-Z0-9]*)\s+[a-zA-Z_:][-\w:.]*\s*=""")
    /** An element's tag cut off at the end, as Gmail's 200 characters leave one: `… <table` or `… <div data`. */
    private val cutOffTag = Regex("""<([a-zA-Z][a-zA-Z0-9]*)(?:\s[^<>]*)?$""")
    private val markupOther = Regex("""<!(--|doctype\b)""", RegexOption.IGNORE_CASE)
    private val hidden = Regex("""display\s*:\s*none|visibility\s*:\s*hidden|mso-hide\s*:\s*all""", RegexOption.IGNORE_CASE)
    /**
     * Zero-width and soft characters mail pads preheaders with, so they show as nothing; a joiner (`&zwnj;`, `&zwj;`)
     * only outside a word or emoji, where it means nothing: inside one it joins an emoji or writes Persian (a low
     * surrogate before it is an emoji's: the look back sees a character, not a code point).
     */
    private val invisible = Regex("[$INVISIBLE]|(?<![\\p{L}\\p{M}\\p{So}\\p{Sk}\\uDC00-\\uDFFF&&[^\u034F]])[$JOINERS]|[$JOINERS](?![\\p{L}\\p{M}\\p{So}&&[^\u034F]])")
    private val space = Regex("[$SPACES]+")

    private fun known(name: String) = Tag.isKnownTag(name.lowercase())

    /** Whether a whole text (a text/plain part) is really HTML: it starts with markup. `Use <b> for bold` isn't. */
    fun isHtml(s: String): Boolean = leadingMarkup.find(s)?.let { m -> m.groups[1]?.value?.let(::known) ?: true } ?: false

    /**
     * Whether [s] (a snippet) holds HTML markup: it starts with markup, or has an element's tag with an attribute or one
     * cut off at its end, or a comment or a doctype. An element's name in prose (`<b>`, `<table>`) isn't markup.
     */
    fun hasMarkup(s: String): Boolean =
        isHtml(s) || markupOther.containsMatchIn(s) ||
            tagWithAttribute.findAll(s).any { known(it.groupValues[1]) } ||
            cutOffTag.find(s)?.let { known(it.groupValues[1]) } == true

    /** A body's snippet: from [text] (a text/plain part) unless it is missing or HTML, else from [html]. */
    fun ofBody(text: String?, html: String?): String? = when {
        text != null && !isHtml(text) -> ofPlain(text)
        html != null -> ofHtml(html)
        text != null -> ofHtml(text)
        else -> null
    }

    /** A provider's snippet ([escaped]: HTML-escaped, as Gmail's are), as text; null when nothing visible is left. */
    fun ofProvider(snippet: String, escaped: Boolean = true): String? {
        // Padding codes decoded first, so markup after them is still seen as markup.
        val s = unpad(if (escaped) unescape(snippet) else snippet)
        return if (hasMarkup(s)) ofHtml(s) else line(s)
    }

    /** Plain text's start, quoted lines (`>`) left out. */
    fun ofPlain(text: String): String? = line(text.take(MAX_INPUT).lineSequence().filterNot { it.trimStart().startsWith(">") }.joinToString(" "))

    /** HTML's visible words, its preheader first. */
    fun ofHtml(html: String): String? {
        val doc = Jsoup.parse(html.take(MAX_INPUT))
        doc.select("script, style, head, title, template, noscript").remove()
        val body = doc.body()
        val hiddenOnes = body.select("[hidden], [style]").filter { it.hasAttr("hidden") || hidden.containsMatchIn(it.attr("style")) }
        val isHidden = identitySet().apply { addAll(hiddenOnes) }
        // The preheader: the hidden elements holding words before the first visible ones.
        val preheader = identitySet()
        NodeTraversor.filter(object : NodeFilter {
            override fun head(node: Node, depth: Int): NodeFilter.FilterResult {
                if (node !is TextNode || node.text().replace(invisible, "").isBlank()) return NodeFilter.FilterResult.CONTINUE
                val by = generateSequence(node.parent() as? Element) { it.parent() }.filter { it in isHidden }.toList()
                if (by.isEmpty()) return NodeFilter.FilterResult.STOP
                preheader += by
                return NodeFilter.FilterResult.CONTINUE
            }
        }, body)
        hiddenOnes.filter { it !in preheader }.forEach { it.remove() }
        return line(body.text())
    }

    private fun identitySet(): MutableSet<Element> = Collections.newSetFromMap(IdentityHashMap())

    private fun line(s: String): String? {
        val one = unpad(s).replace(invisible, "").replace(space, " ").trim()
        var cut = one.take(LENGTH)
        // Not half a surrogate pair at the end.
        if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut = cut.dropLast(1)
        return cut.trimEnd().ifEmpty { null }
    }

    /** A code in text, escaped once more (`&amp;zwnj;`) or not: decoded only when it stands for padding ([paddingOf]). */
    private const val CODE = "(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z][a-zA-Z0-9]{1,31});"
    private val paddingCode = Regex("&(?:amp;)?$CODE")
    private val padding = Regex("[$SPACES$INVISIBLE$JOINERS]+")

    /** [s] with its codes for padding decoded. */
    private fun unpad(s: String): String = if ('&' !in s) s else s.replace(paddingCode) { paddingOf(it) ?: it.value }

    private fun paddingOf(m: MatchResult): String? = unescape("&${m.groupValues[1]};").takeIf { padding.matches(it) }

    /** Whether [s] (a stored snippet) holds a code for padding, which [line] now decodes (#644): see [org.liberationdata.mail.store.SnippetRepair]. */
    fun hasPaddingCode(s: String): Boolean = '&' in s && paddingCode.findAll(s).any { paddingOf(it) != null }

    private val entity = Regex("&$CODE")

    /** HTML-escaped text (Gmail's snippets: `&#39;`, `&amp;`) as text: any of HTML's named entities, or a code point by number. */
    fun unescape(s: String): String = if ('&' !in s) s else entity.replace(s) { m ->
        val e = m.groupValues[1]
        if (e.startsWith("#")) {
            val code = if (e[1] == 'x' || e[1] == 'X') e.substring(2).toIntOrNull(16) else e.substring(1).toIntOrNull()
            code?.takeIf { Character.isValidCodePoint(it) && it != 0 && it !in 0xD800..0xDFFF }?.let { String(Character.toChars(it)) } ?: m.value
        } else {
            Entities.getByName(e).ifEmpty { m.value }
        }
    }
}
