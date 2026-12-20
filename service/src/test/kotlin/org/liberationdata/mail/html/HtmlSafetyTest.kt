package org.liberationdata.mail.html

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HtmlSafetyTest {
    private fun clean(html: String, cid: (String) -> String? = { null }) = HtmlSafety.sanitize(html, cid)

    @Test
    fun `scripts, frames, forms and their kind go`() {
        val s = clean(
            """<p>Hi</p><script>alert(1)</script><iframe src="https://x.example"></iframe><object data="x"></object>
               <embed src="x"><form action="https://x.example"><input name="p"></form><svg onload="alert(1)"><circle/></svg>
               <link rel="stylesheet" href="https://x.example/a.css"><meta http-equiv="refresh" content="0;url=https://x.example"><base href="https://x.example/">""",
        ).html
        assertTrue("<p>Hi</p>" in s)
        for (bad in listOf("script", "alert", "iframe", "object", "embed", "form", "input", "svg", "link", "meta", "base")) assertFalse(bad in s, "$bad in $s")
    }

    @Test
    fun `event handlers and javascript links go`() {
        val s = clean(
            """<a href="javascript:alert(1)">a</a><a href="https://ok.example/x" onclick="steal()">b</a><img src="data:image/png;base64,AAAA" onerror="x()">
               <div onmouseover="x()" style="color:red">c</div><a href="vbscript:x">d</a><a href="mailto:a@example.org">e</a>""",
        ).html
        assertFalse("javascript" in s)
        assertFalse("vbscript" in s)
        assertFalse("onclick" in s || "onerror" in s || "onmouseover" in s)
        assertTrue("""href="https://ok.example/x"""" in s)
        assertTrue("""href="mailto:a@example.org"""" in s)
        assertTrue("""style="color:red"""" in s)
        assertTrue("data:image/png;base64,AAAA" in s)
        // Links open outside the mail, telling the site nothing.
        assertTrue("""target="_blank"""" in s && """rel="noopener noreferrer"""" in s)
    }

    @Test
    fun `remote pictures are not loaded, and are said to be there`() {
        val safe = clean("""<p>News</p><img src="https://track.example/p.gif" width="1"><img src="//cdn.example/a.png"><img src="http://x.example/b.jpg">""")
        assertTrue(safe.remoteImages)
        assertFalse(Regex("""\ssrc=""").containsMatchIn(safe.html), safe.html)
        assertTrue("""data-remote-src="https://track.example/p.gif"""" in safe.html)
        assertTrue("""data-remote-src="https://cdn.example/a.png"""" in safe.html)
        assertTrue("""data-remote-src="http://x.example/b.jpg"""" in safe.html)

        assertTrue(clean("""<div style="background:url('https://x.example/bg.png')">x</div>""").remoteImages)
        assertTrue(clean("""<style>body { background: url(https://x.example/bg.png) }</style><p>x</p>""").remoteImages)
        assertFalse(clean("<p>Just words</p>").remoteImages)
        // A data-remote-src the sender wrote is only kept as a web address.
        assertFalse("javascript" in clean("""<img data-remote-src="javascript:alert(1)">""").html)
    }

    @Test
    fun `pictures in the message point at the service's copy, styles and layout stay`() {
        val safe = clean(
            """<html><head><style>.x { color: blue }</style></head><body bgcolor="#eeeeee"><table cellpadding="4"><tr><td class="x">Hi
               <img src="cid:logo@x"><img src="cid:missing"></td></tr></table><font color="red" face="Arial">f</font></body></html>""",
        ) { cid -> if (cid == "logo@x") "/api/attachments/a1/content" else null }
        assertTrue("""<style>.x { color: blue }</style>""" in safe.html, safe.html)
        assertTrue("""src="/api/attachments/a1/content"""" in safe.html)
        assertFalse("cid:" in safe.html)
        assertTrue("""bgcolor="#eeeeee"""" in safe.html)
        assertTrue("""cellpadding="4"""" in safe.html)
        assertTrue("""<font color="red" face="Arial">""" in safe.html)
        assertFalse(safe.remoteImages)
    }

    @Test
    fun `the words of an HTML body, without its styles`() {
        assertEquals("Hello\nWorld\n\nsecond", HtmlSafety.text("<style>p{}</style><p>Hello<br>World</p><p></p><div>second</div>"))
    }

    @Test
    fun `what is dropped that a draft made elsewhere would lose is marked, where it was`() {
        for (html in listOf(
            """<p>Call <a href="tel:555">555</a></p>""", """<p><a href="ftp://example.org/">Get</a></p>""", """<ol><li>a</li><li value="5">b</li></ol>""",
            """<div><ol reversed><li>a</li></ol></div>""", "<p hidden>x</p>", "<p>a<svg></svg></p>", """<a href="sms:555">Text</a>""",
        )) assertTrue(""" data-dropped=""""" in clean(html).html, html)
        for (html in listOf("""<p onclick="x()"><a href="https://example.org">a</a> <a href="MAILTO:a@example.org">b</a></p>""", """<div data-smartmail="gmail_signature">Al</div>""", "<ol><li>a</li></ol>",
            // An iPhone's and Outlook's own, which say nothing.
            """<body dir="auto">See you <a href="x-apple-data-detectors://0" x-apple-data-detectors="true">Saturday</a><br id="lineBreakAtBeginningOfSignature"><div dir="ltr">Sent from my iPhone</div></body>""",
            """<!--[if gte mso 9]><xml></xml><![endif]--><div class="WordSection1"><p class="MsoListParagraph"><![if !supportLists]><span style="mso-list:Ignore">1.</span><![endif]><a name="_MailAutoSig">Hi</a><o:p>&nbsp;</o:p></p></div>""",
        )) {
            assertFalse("data-dropped" in clean(html).html, html)
        }
    }

    @Test
    fun `a backslash before an n in the text stays as it was written`() {
        assertEquals("C:\\new\\notes.txt\nnext", HtmlSafety.text("<p>C:\\new\\notes.txt</p><p>next</p>"))
    }
}
