package org.liberationdata.mail.pictures

import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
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

    @Test
    fun `references go one level only - no mask, clip path or gradient chain bomb`() {
        // Each level masks (or clips) ten shapes with the level before: 10^6 shapes drawn from a few hundred bytes.
        for ((el, attr) in listOf("mask" to "mask", "clipPath" to "clip-path")) {
            val levels = (1..6).joinToString("") { n -> "<$el id=\"l$n\">" + (1..10).joinToString("") { "<rect width=\"1\" $attr=\"url(#l${n - 1})\"/>" } + "</$el>" }
            val out = clean(open("""<defs><$el id="l0"><rect width="1"/></$el>$levels</defs><rect width="9" $attr="url(#l6)"/>"""))!!
            // The shape's own reference and the ten to the plain level are left; every other level is cut off.
            assertEquals(10, Regex("""url\(#l0\)""").findAll(out).count(), out)
            assertTrue("""$attr="url(#l6)"""" in out, out)
            assertFalse(Regex("""url\(#l[1-5]\)""").containsMatchIn(out), out)
            assertEquals(62, Regex("<rect ").findAll(out).count(), "the shapes stay, unmasked: $out")
        }
        // Inside a use's target or a mask, a mask that itself masks is dropped, by attribute, style or use; a plain one is kept.
        val target = clean(open(
            """<defs><mask id="m0"><rect width="1"/></mask><mask id="m1"><rect mask="url(#m0)" width="1"/></mask>""" +
                """<g id="t"><rect mask="url(#m1)" width="2"/><rect style="fill:red;mask:url(#m1)" width="3"/><rect mask="url(#m0)" width="4"/></g>""" +
                """<mask id="m2"><use xlink:href="#m1"/><use xlink:href="#m0"/></mask></defs><use xlink:href="#t"/><rect mask="url(#m2)" width="5"/>""",
        ))!!
        assertFalse("#m1" in target, target)
        assertTrue("""<rect style="fill:red" width="3">""" in target && """<rect mask="url(#m0)" width="4">""" in target, target)
        assertTrue("""<use xlink:href="#m0">""" in target && """<use xlink:href="#t">""" in target, target)
        // A gradient may take another's stops (href), but not one that itself takes another's.
        val gradients = clean(open(
            """<linearGradient id="g1"><stop offset="0"/></linearGradient><linearGradient id="g2" xlink:href="#g1"/>""" +
                """<linearGradient id="g3" xlink:href="#g2"/><linearGradient id="g4" href="#g3"/><rect width="1" fill="url(#g4)"/><rect width="1" fill="url(#g3)"/>""",
        ))!!
        assertTrue("""<linearGradient id="g2" xlink:href="#g1">""" in gradients, gradients)
        assertTrue("""<linearGradient id="g3">""" in gradients && """<linearGradient id="g4">""" in gradients, gradients)
        // Mixed, and a loop: a mask whose shape takes a gradient chain, a clip path clipped by a mask, a mask of itself.
        val mixed = clean(open(
            """<linearGradient id="g1"><stop offset="0"/></linearGradient><radialGradient id="g2" xlink:href="#g1"/>""" +
                """<mask id="m"><rect fill="url(#g2)" stroke="url(#g1)" width="1"/><rect mask="url(#m)" width="1"/></mask>""" +
                """<clipPath id="c"><rect clip-path="url(#c)" mask="url(#m)" width="1"/></clipPath><symbol id="s"><rect clip-path="url(#c)" fill="url(#g1)" width="1"/></symbol>""" +
                """<rect clip-path="url(#c)" mask="url(#m)" width="5"/><use xlink:href="#s"/>""",
        ))!!
        assertTrue("""<rect stroke="url(#g1)" width="1">""" in mixed && """<rect fill="url(#g1)" width="1">""" in mixed, mixed)
        assertTrue("""<radialGradient id="g2" xlink:href="#g1">""" in mixed && """<use xlink:href="#s">""" in mixed, mixed)
        assertEquals(1, Regex("""url\(#m\)""").findAll(mixed).count(), mixed)
        assertEquals(1, Regex("""url\(#c\)""").findAll(mixed).count(), mixed)
        assertTrue("""<rect clip-path="url(#c)" mask="url(#m)" width="5">""" in mixed, mixed)
        // Past the cap on references, the whole file is refused; at it, kept.
        val refs = { n: Int -> """<linearGradient id="g"/>""" + (1..n).joinToString("") { """<rect width="1" fill="url(#g)"/>""" } }
        assertNotNull(clean(open(refs(SvgSafety.MAX_REFS))))
        assertNull(clean(open(refs(SvgSafety.MAX_REFS + 1))))
    }

    @Test
    fun `a file within every other limit that would draw its shapes a thousand times over is refused`() {
        // [uses] of a group with [masks], each of them the whole of a drawing.
        fun nested(uses: Int, masks: Int, drawing: String) = clean(open(
            "<mask id=\"m\">$drawing</mask><symbol id=\"s\">" + "<rect width=\"1\" mask=\"url(#m)\"/>".repeat(masks) + "</symbol>" + "<use xlink:href=\"#s\"/>".repeat(uses),
        ))
        val shapes = "<path d=\"M0 0\"/>".repeat(1000)
        val path = "<path d=\"M0 0" + "L1 1".repeat(5000) + "\"/>"
        val words = "<text>${"word ".repeat(4000)}</text>"
        for (drawing in listOf(shapes, path, words)) {
            assertNull(nested(32, 32, drawing))
            assertNotNull(nested(5, 5, drawing))
        }
        // As a style, and by clip paths, no less.
        assertNull(clean(open("<clipPath id=\"m\">$path</clipPath><symbol id=\"s\">" + "<rect style=\"clip-path:url(#m)\"/>".repeat(32) + "</symbol>" + "<use xlink:href=\"#s\"/>".repeat(32))))
        // An id given twice: the costlier counts, whichever a browser takes.
        assertNull(nested(32, 32, "<path d=\"M0 0\"/></mask><mask id=\"m\">$path"))
    }

    @Test
    fun `a mask or clip path can't be inherited, so each is counted where it is drawn`() {
        val out = clean(open(
            """<mask id="inherit"><rect width="1"/></mask><g mask="url(#inherit)" clip-path="url(#c)"><rect mask="inherit" clip-path=" INHERIT"/>""" +
                """<rect style="mask:/**/inherit;clip-path:Inherit"/><rect id="inherit" style="mask:attr(id type(*))"/></g>""",
        ))!!
        assertTrue("""<g clip-path="url(#c)" mask="url(#inherit)"><rect></rect><rect></rect><rect id="inherit"></rect></g>""" in out, out)
    }

    @Test
    fun `text that grows when escaped is still read back`() {
        for (c in listOf("'", "\"", "&gt;", "&#13;", "\u0085", "\ud83d\ude00")) {
            assertNotNull(clean(open("<title>${c.repeat(30_000 / c.toByteArray().size)}</title>")), c)
        }
        assertNotNull(clean("<?xml version=\"1.1\"?>" + open("<title>&#1;&#x7f;&#x9f;&#x2028;</title>")), "XML 1.1")
    }

    @Test
    fun `real BIMI logos and the demo's keep every element`() {
        val elements = { svg: String -> Regex("<[A-Za-z]").findAll(svg).count() }
        val logos = listOf("cnn.com", "globalsign.com", "ssl.com").map { domain ->
            val certs = CertificateFactory.getInstance("X.509").generateCertificates(javaClass.getResourceAsStream("real-marks/$domain.pem")!!)
            certs.firstNotNullOf { MarkCertificates.logo(it as X509Certificate) }.toString(Charsets.UTF_8)
        } + listOf(
            """<path d="M14 44h36v6H14zM18 26h6v16h-6zM29 26h6v16h-6zM40 26h6v16h-6zM12 24l20-12 20 12z" fill="#fff"/>""",
            """<path d="M16 22h32l-6 10H30v6h8v6H22V32h-6z" fill="#f0f3f6"/>""",
            """<path d="M22 12h4v40h-4zM38 12h4v40h-4zM16 20h32v4H16zM16 30h32v4H16zM16 40h32v4H16z" fill="#e9f5ee"/>""",
            """<path d="M10 36l44-16-8 10 8 8-14-2-6 12-4-12z" fill="#fff"/>""",
        ).map { """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" fill="#1f6f4a"/>$it</svg>""" }
        assertEquals(listOf(4, 148, 7, 3, 3, 3, 3), logos.map(elements))
        for (svg in logos) assertEquals(elements(svg), elements(clean(svg)!!), svg)
    }
}
