package org.liberationdata.mail.pictures

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.ByteArrayInputStream
import java.io.IOException
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * A BIMI logo made safe to keep and show. BIMI logos must be SVG Tiny PS (no scripts, no outside references), but
 * nothing makes a sender keep to that, so the SVG is rebuilt from an allowlist rather than trusted:
 *
 * - Parsed with a secure XML parser: a DOCTYPE is refused outright, so no entity (external or not: no XXE, no
 *   billion laughs) is ever read; no external DTD or schema is fetched; no XInclude.
 * - At most [MAX_BYTES] in, [MAX_ELEMENTS] elements, [MAX_DEPTH] deep, [MAX_USES] `use` elements; a `use` whose target
 *   is or holds a `use` is dropped, so no `use` copies another and a small file can't draw as millions of shapes.
 * - Only SVG drawing elements ([ELEMENTS]), in the SVG namespace; anything else (script, foreignObject, style, image,
 *   a, animation, other namespaces) is dropped with everything inside it. Text only in title, desc, text and tspan.
 * - Only drawing attributes ([ATTRIBUTES]): no event handler (`on…`), no class. `href` and `xlink:href` only on use and
 *   gradients, and only to a `#fragment` in the same file. A value that refers to anything with `url(…)` other than
 *   `url(#fragment)` is dropped, as is one holding `\`, `javascript:` or `expression(`; `style` keeps only drawing
 *   properties whose values pass the same check.
 * - Written out again by Mail: comments and processing instructions gone, every text and value escaped.
 *
 * The app then shows it only as a picture (`<img src>`), which never runs a script or fetches anything, and the API
 * serves it with a Content-Security-Policy that allows neither: three walls, each enough alone.
 */
object SvgSafety {
    const val MAX_BYTES = 32 * 1024
    const val MAX_ELEMENTS = 4096
    const val MAX_DEPTH = 32
    const val MAX_USES = 64

    private const val SVG = "http://www.w3.org/2000/svg"
    private const val XLINK = "http://www.w3.org/1999/xlink"

    val ELEMENTS = setOf(
        "svg", "g", "defs", "title", "desc", "symbol", "use",
        "path", "rect", "circle", "ellipse", "line", "polyline", "polygon",
        "linearGradient", "radialGradient", "stop", "clipPath", "mask", "text", "tspan",
    )
    private val TEXT_ELEMENTS = setOf("title", "desc", "text", "tspan")
    private val HREF_ELEMENTS = setOf("use", "linearGradient", "radialGradient")

    /** Drawing properties, allowed as attributes and in `style`. */
    private val PRESENTATION = setOf(
        "fill", "fill-opacity", "fill-rule", "stroke", "stroke-width", "stroke-linecap", "stroke-linejoin", "stroke-miterlimit",
        "stroke-dasharray", "stroke-dashoffset", "stroke-opacity", "opacity", "stop-color", "stop-opacity", "clip-path", "clip-rule",
        "mask", "color", "display", "visibility", "font-family", "font-size", "font-weight", "font-style", "text-anchor",
        "letter-spacing", "word-spacing", "solid-color", "solid-opacity", "vector-effect",
    )
    val ATTRIBUTES = PRESENTATION + setOf(
        "id", "viewBox", "width", "height", "x", "y", "x1", "y1", "x2", "y2", "cx", "cy", "r", "rx", "ry", "fx", "fy", "d", "points",
        "transform", "offset", "gradientUnits", "gradientTransform", "spreadMethod", "clipPathUnits", "maskUnits",
        "maskContentUnits", "preserveAspectRatio", "version", "baseProfile", "style", "dx", "dy", "rotate", "textLength",
    )

    private val idValue = Regex("^[A-Za-z_][A-Za-z0-9_.:-]{0,127}$")
    private val fragment = Regex("^#[A-Za-z_][A-Za-z0-9_.:-]{0,127}$")
    private val localUrl = Regex("""url\(\s*(['"]?)#[A-Za-z_][A-Za-z0-9_.:-]{0,127}\1\s*\)""", RegexOption.IGNORE_CASE)
    private val forbidden = Regex("""url|javascript:|expression\(|\\|@import""", RegexOption.IGNORE_CASE)

    /** [input] made safe, as UTF-8 SVG; null when it isn't an SVG Mail can make safe (too large, a DOCTYPE, damaged…). */
    fun sanitise(input: ByteArray): ByteArray? {
        if (input.size > MAX_BYTES) return null
        val root = parse(input)?.documentElement ?: return null
        if (root.namespaceURI != SVG || root.localName != "svg") return null
        val out = StringBuilder(input.size)
        val limits = Limits(HashSet<String>().also { holdsUse(root, it, 0) })
        if (!write(root, out, 0, limits, true)) return null
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private fun parse(input: ByteArray) = try {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        f.isValidating = false
        f.isXIncludeAware = false
        f.isExpandEntityReferences = false
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        f.setFeature("http://xml.org/sax/features/external-general-entities", false)
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        val b = f.newDocumentBuilder()
        // Quiet: the parser's default prints to stderr. Every error ends the parse.
        b.setErrorHandler(object : ErrorHandler {
            override fun warning(e: SAXParseException) {}
            override fun error(e: SAXParseException) = throw e
            override fun fatalError(e: SAXParseException) = throw e
        })
        b.setEntityResolver { _, _ -> throw SAXException("No external entities") }
        b.parse(InputSource(ByteArrayInputStream(input)))
    } catch (_: SAXException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: Exception) {
        null
    }

    /** What the file has used of its limits, and the ids a `use` may not point to. */
    private class Limits(val holdingUse: Set<String>) {
        var elements = 0
        var uses = 0
    }

    private fun isUse(e: Element) = e.namespaceURI == SVG && e.localName == "use"

    /**
     * Whether [e] is or holds a `use`; adds the id of each element that does to [ids]. Past [MAX_DEPTH] counts as one
     * that does (the file is refused there anyway).
     */
    private fun holdsUse(e: Element, ids: MutableSet<String>, depth: Int): Boolean {
        var holds = isUse(e) || depth > MAX_DEPTH
        if (depth <= MAX_DEPTH) {
            val children = e.childNodes
            for (i in 0 until children.length) {
                val c = children.item(i)
                if (c is Element && holdsUse(c, ids, depth + 1)) holds = true
            }
        }
        if (holds && e.hasAttribute("id")) ids += e.getAttribute("id")
        return holds
    }

    /** The ids a `use` points to, by href and xlink:href, without the `#`. */
    private fun useTargets(e: Element): List<String> =
        listOf(e.getAttributeNS(XLINK, "href"), e.getAttribute("href")).map { it.trim() }.filter { it.startsWith("#") }.map { it.substring(1) }

    /** Writes [e] as allowed; false when the file is past a limit (the whole of it is refused then). */
    private fun write(e: Element, out: StringBuilder, depth: Int, limits: Limits, root: Boolean = false): Boolean {
        if (depth > MAX_DEPTH || ++limits.elements > MAX_ELEMENTS) return false
        val name = e.localName
        out.append('<').append(name)
        if (root) out.append(" xmlns=\"").append(SVG).append("\" xmlns:xlink=\"").append(XLINK).append('"')
        val attrs = e.attributes
        // href and xlink:href are both written as xlink:href: the first only, as a name written twice isn't XML.
        val written = HashSet<String>()
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            val value = cleanAttribute(name, a.namespaceURI, a.localName ?: a.nodeName, a.nodeValue) ?: continue
            if (!written.add(value.first)) continue
            out.append(' ').append(value.first).append("=\"").append(escape(value.second)).append('"')
        }
        out.append('>')
        val children = e.childNodes
        for (i in 0 until children.length) {
            val c = children.item(i)
            when (c.nodeType) {
                Node.ELEMENT_NODE -> {
                    val el = c as Element
                    if (el.namespaceURI == SVG && el.localName in ELEMENTS && el.localName != "svg") {
                        if (isUse(el)) {
                            // A use of a use (or of something holding one) is dropped; past the cap, the file is refused.
                            if (useTargets(el).any { it in limits.holdingUse }) continue
                            if (++limits.uses > MAX_USES) return false
                        }
                        if (!write(el, out, depth + 1, limits)) return false
                    }
                }
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> if (name in TEXT_ELEMENTS) out.append(escape(c.nodeValue))
                // Comments, processing instructions and anything else: left out.
            }
        }
        out.append("</").append(name).append('>')
        return true
    }

    /** The attribute as written out (its name and value), or null when it is dropped. */
    internal fun cleanAttribute(element: String, ns: String?, name: String, value: String): Pair<String, String>? {
        val href = (ns == XLINK && name == "href") || (ns == null && name == "href")
        if (href) return if (element in HREF_ELEMENTS && fragment.matches(value.trim())) "xlink:href" to value.trim() else null
        if (ns != null) return null
        if (name !in ATTRIBUTES || name.startsWith("on", ignoreCase = true)) return null
        if (name == "id") return if (idValue.matches(value)) name to value else null
        if (name == "style") return cleanStyle(value)?.let { name to it }
        if (value.length > (if (name == "d" || name == "points") MAX_BYTES else 1024)) return null
        return if (safeValue(value)) name to value else null
    }

    /** No reference but to a fragment in the same file, and nothing CSS could run or escape with. */
    private fun safeValue(value: String): Boolean = !forbidden.containsMatchIn(localUrl.replace(value, ""))

    /** Only drawing properties with safe values; null when none is left. */
    internal fun cleanStyle(style: String): String? {
        if (style.length > 2048) return null
        val kept = style.split(';').mapNotNull { decl ->
            val prop = decl.substringBefore(':', "").trim().lowercase()
            val value = decl.substringAfter(':', "").trim()
            if (prop in PRESENTATION && value.isNotEmpty() && safeValue(value) && '<' !in value && '{' !in value && '}' !in value) "$prop:$value" else null
        }
        return kept.joinToString(";").ifEmpty { null }
    }

    private fun escape(s: String): String {
        val b = StringBuilder(s.length)
        for (c in s) when (c) {
            '&' -> b.append("&amp;")
            '<' -> b.append("&lt;")
            '>' -> b.append("&gt;")
            '"' -> b.append("&quot;")
            '\'' -> b.append("&#39;")
            else -> if (c.code < 0x20 && c != '\n' && c != '\t' && c != '\r') Unit else b.append(c)
        }
        return b.toString()
    }
}
