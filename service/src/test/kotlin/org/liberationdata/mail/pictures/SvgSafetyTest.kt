package org.liberationdata.mail.pictures

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Hostile SVGs in, a drawing only out (or nothing). */
class SvgSafetyTest {
    private fun clean(svg: String): String? = SvgSafety.sanitise(svg.toByteArray())?.toString(Charsets.UTF_8)
    private fun open(inner: String, attrs: String = "") =
        """<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" version="1.2" baseProfile="tiny-ps" viewBox="0 0 100 100"$attrs>$inner</svg>"""

    private val logo = open(
        """<title>Example</title><defs><linearGradient id="g"><stop offset="0" stop-color="#fff"/><stop offset="1" stop-color="#000"/></linearGradient></defs>""" +
            """<circle cx="50" cy="50" r="50" fill="url(#g)"/><path d="M10 10 L90 90 Z" fill="#0a0" style="stroke:#000;stroke-width:2"/><use xlink:href="#g" x="1"/>""",
    )

    @Test
    fun `a plain logo keeps its drawing`() {
        val out = clean(logo)!!
        assertTrue(out.startsWith("""<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink""""), out)
        for (kept in listOf("""viewBox="0 0 100 100"""", "<title>Example</title>", """fill="url(#g)"""", """d="M10 10 L90 90 Z"""", """style="stroke:#000;stroke-width:2"""", """xlink:href="#g"""", """stop-color="#fff"""")) {
            assertTrue(kept in out, "$kept in $out")
        }
        // Made safe once is made safe: the same again.
        assertEquals(out, clean(out))
    }

    @Test
    fun `scripts, event handlers and foreign content are gone`() {
        val out = clean(open(
            """<script>alert(1)</script><script xlink:href="https://evil.example/x.js"/>""" +
                """<foreignObject width="100" height="100"><body xmlns="http://www.w3.org/1999/xhtml"><iframe src="https://evil.example"/><script>alert(2)</script></body></foreignObject>""" +
                """<rect width="10" height="10" onclick="alert(3)" onmouseover="alert(4)"/>""" +
                """<a xlink:href="javascript:alert(5)"><rect width="5" height="5"/></a>""" +
                """<set attributeName="onload" to="alert(6)"/><animate attributeName="href" to="javascript:alert(7)"/>""" +
                """<handler xmlns:ev="http://www.w3.org/2001/xml-events" ev:event="load">alert(8)</handler>""" +
                """<x:script xmlns:x="http://www.w3.org/2000/svg">alert(9)</x:script>""",
            attrs = """ onload="alert(0)"""",
        ))!!
        for (gone in listOf("alert", "script", "foreignObject", "iframe", "onclick", "onmouseover", "onload", "javascript", "<a", "<set", "<animate", "handler")) {
            assertFalse(gone in out, "$gone in $out")
        }
        assertTrue(Regex("""<rect (height="10" width="10"|width="10" height="10")>""").containsMatchIn(out), out)
    }

    @Test
    fun `references reach only the file itself`() {
        val out = clean(open(
            """<use xlink:href="http://evil.example/x.svg#a"/><use href="https://evil.example/y.svg#b"/><use xlink:href="data:image/svg+xml,x"/>""" +
                """<use xlink:href="&#106;avascript:alert(1)"/><use xlink:href="#ok"/>""" +
                """<image xlink:href="https://evil.example/track.png" width="1" height="1"/>""" +
                """<rect fill="url(https://evil.example/f.svg#p)" stroke="url( 'http://evil.example/s' )" width="1"/>""" +
                """<rect style="fill:url(https://evil.example/a);stroke:red;behavior:url(x.htc);background-image:url(x)" width="2"/>""" +
                """<rect style="fill:red;\@import 'x'" width="3"/><rect fill="u\rl(x)" width="4"/>""" +
                """<path d="M0 0" clip-path="url(#c)" mask="url(&quot;#m&quot;)"/>""" +
                """<linearGradient id="g2" xlink:href="#g"/>""",
        ))!!
        for (gone in listOf("evil", "data:", "javascript", "<image", "behavior", "background", "@import", "\\")) assertFalse(gone in out, "$gone in $out")
        assertTrue("""<use xlink:href="#ok">""" in out, out)
        assertTrue("""<rect style="stroke:red" width="2">""" in out, out)
        assertTrue("""clip-path="url(#c)"""" in out && """mask="url(&quot;#m&quot;)"""" in out, out)
        assertTrue("""<linearGradient id="g2" xlink:href="#g">""" in out, out)
        // A fragment from a use on a rect (where no href belongs) is dropped too.
        assertFalse("href" in clean(open("""<rect xlink:href="#ok" width="1"/>"""))!!)
    }

    @Test
    fun `namespace and case tricks, xml base and character references don't get past it`() {
        val out = clean(open(
            """<s:script xmlns:s="http://www.w3.org/2000/svg">alert(1)</s:script><SCRIPT>alert(2)</SCRIPT><Use xlink:href="#a"/>""" +
                """<x:circle xmlns:x="https://evil.example/ns" r="1"/><g xml:base="https://evil.example/"><use xlink:href="#a"/></g>""" +
                """<use xmlns:l="http://www.w3.org/1999/xlink" l:href="https://evil.example/#a" s:fill="red" xmlns:s="http://www.w3.org/2000/svg"/>""" +
                """<rect fill="&#117;&#x72;l(https://evil.example/p)" stroke="&#x5c;75rl(x)" width="1"/>""",
            attrs = """ xml:base="https://evil.example/" xmlns:ev="http://www.w3.org/2001/xml-events" ev:onload="alert(3)"""",
        ))!!
        for (gone in listOf("alert", "evil", "xml:base", "SCRIPT", "Use", "circle", "url", "\\", "s:fill", "onload")) assertFalse(gone in out, "$gone in $out")
        assertTrue("""<g><use xlink:href="#a"></use></g>""" in out, out)
    }

    @Test
    fun `style elements, classes and outside fonts are gone`() {
        val out = clean(open("""<style>@import url(https://evil.example/x.css); rect { fill: url(https://evil.example/p) }</style><rect class="a" width="1"/>"""))!!
        assertFalse("style" in out || "evil" in out || "class" in out, out)
    }

    @Test
    fun `a DOCTYPE is refused outright - no XXE, no billion laughs`() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE svg [<!ENTITY x SYSTEM "file:///etc/passwd">]>""" + open("<title>&x;</title>")
        assertNull(clean(xxe))
        val remote = """<!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://evil.example/svg11.dtd">""" + open("<rect width=\"1\"/>")
        assertNull(clean(remote))
        val param = """<!DOCTYPE svg [<!ENTITY % p SYSTEM "http://evil.example/p.dtd"> %p;]>""" + open("")
        assertNull(clean(param))
        val laughs = buildString {
            append("""<?xml version="1.0"?><!DOCTYPE svg [<!ENTITY lol "lol">""")
            append("""<!ENTITY lol1 "&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;">""")
            for (i in 2..9) append("""<!ENTITY lol$i "${(1..10).joinToString("") { "&lol${i - 1};" }}">""")
            append("]>")
            append(open("<title>&lol9;</title>"))
        }
        val start = System.nanoTime()
        assertNull(clean(laughs))
        assertTrue(System.nanoTime() - start < 2_000_000_000L, "refused at once")
        // XInclude is not followed either.
        val include = clean(open("""<xi:include xmlns:xi="http://www.w3.org/2001/XInclude" href="file:///etc/passwd" parse="text"/>"""))!!
        assertFalse("include" in include || "passwd" in include, include)
    }

    @Test
    fun `too large, too deep, too many, or not an SVG - nothing`() {
        assertNull(SvgSafety.sanitise(ByteArray(SvgSafety.MAX_BYTES + 1) { 'a'.code.toByte() }))
        assertNull(clean(open("""<path d="${"M0 0 ".repeat(SvgSafety.MAX_BYTES / 5)}"/>""")))
        assertNull(clean(open("<g>".repeat(SvgSafety.MAX_DEPTH + 1) + "</g>".repeat(SvgSafety.MAX_DEPTH + 1))))
        assertNotNull(clean(open("<g>".repeat(SvgSafety.MAX_DEPTH) + "</g>".repeat(SvgSafety.MAX_DEPTH))))
        assertNull(clean(open("<g/>".repeat(SvgSafety.MAX_ELEMENTS))))
        assertNull(clean("""<svg viewBox="0 0 1 1"><rect width="1"/></svg>"""), "no SVG namespace")
        assertNull(clean("""<html xmlns="http://www.w3.org/1999/xhtml"><script>alert(1)</script></html>"""))
        assertNull(clean("""<svg xmlns="http://www.w3.org/2000/svg"><rect>"""), "not well formed")
        assertNull(clean(""))
        assertNull(clean("GIF89a"))
    }

    @Test
    fun `text is escaped, and only where text belongs`() {
        val out = clean(open("""<title>A &amp; B &lt;script&gt;</title><g>stray text</g><![CDATA[<script>x</script>]]><!-- a comment --><?pi x?>"""))!!
        assertTrue("<title>A &amp; B &lt;script&gt;</title>" in out, out)
        assertFalse("stray" in out || "comment" in out || "<?pi" in out || "<script>" in out, out)
        assertTrue(Regex("""id="[^"]*"""").findAll(clean(open("""<g id="a&quot; onload=&quot;x"/>"""))!!).none(), "an id that isn't a name is dropped")
    }

    @Test
    fun `a use of a use is dropped, and too many uses refuse the file - no nested-use bomb`() {
        // Each level draws the one before ten times: 10^6 circles from a file of a few hundred bytes.
        val levels = (1..6).joinToString("") { n -> "<g id=\"l$n\">" + (1..10).joinToString("") { "<use xlink:href=\"#l${n - 1}\"/>" } + "</g>" }
        val out = clean(open("""<defs><circle id="l0" r="1"/>$levels</defs><use xlink:href="#l6"/>"""))!!
        // Only the uses of the circle are left: ten, drawing ten circles.
        assertEquals(10, Regex("<use ").findAll(out).count(), out)
        assertFalse(Regex("""href="#l[1-6]"""").containsMatchIn(out), out)
        // A use of its own group, of a use, or by href beside a safe xlink:href: dropped too.
        val loops = clean(open("""<g id="a"><use xlink:href="#a"/></g><use id="u" xlink:href="#c"/><use xlink:href="#u"/><use href="#a" xlink:href="#c"/><circle id="c" r="1"/>"""))!!
        assertEquals(1, Regex("<use ").findAll(loops).count(), loops)
        // Past the cap, the whole file is refused; at it, kept.
        val uses = { n: Int -> (1..n).joinToString("") { """<use xlink:href="#c"/>""" } }
        assertNotNull(clean(open("""<circle id="c" r="1"/>""" + uses(SvgSafety.MAX_USES))))
        assertNull(clean(open("""<circle id="c" r="1"/>""" + uses(SvgSafety.MAX_USES + 1))))
    }

    @Test
    fun `href and xlink href together are written once, so the file stays XML`() {
        val out = clean(open("""<circle id="c" r="1"/><use href="#c" xlink:href="#c"/>"""))!!
        assertEquals(1, Regex("xlink:href=").findAll(out).count(), out)
        assertEquals(out, clean(out))
    }
}
