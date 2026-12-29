package org.liberationdata.mail.html

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Snippets from made-up messages in the shapes that let markup into the list (#27). */
class SnippetsTest {

    @Test
    fun `plain text keeps its words on one line, quotes left out`() {
        assertEquals("Lunch at one? See you there.", Snippets.ofBody("Lunch at one?\n\nSee you there.\n\n> On Monday you wrote:\n> old words", null))
        // Angle brackets that aren't markup stay: an address, a comparison, an arrow.
        val plain = "Write to Ada <ada@example.org> if a < b -> yes, see <https://example.org/x>"
        assertFalse(Snippets.hasMarkup(plain))
        assertEquals(plain, Snippets.ofBody(plain, null))
    }

    @Test
    fun `a text-plain part that is really HTML gives its words`() {
        val text = """<div class="x-fragment is-locked" data-id="7"><p>Your order&nbsp;has shipped &amp; is on its way</p></div>"""
        assertTrue(Snippets.hasMarkup(text))
        assertEquals("Your order has shipped & is on its way", Snippets.ofBody(text, null))
        // With an HTML part too, that is what the reader shows.
        assertEquals("From the HTML part", Snippets.ofBody(text, "<p>From the HTML part</p>"))
    }

    @Test
    fun `HTML keeps its hidden preheader, its padding dropped, and drops the head, styles, scripts and other hidden text`() {
        val html = """
            <!DOCTYPE html><html><head><title>Newsletter</title><style>p { color: red }</style></head>
            <body><div style="display: none; max-height: 0; mso-hide: all">Hidden preheader text&zwnj;&nbsp;&#847;&zwnj;&nbsp;&#8203;&nbsp;</div>
            <!--[if mso]><p>mso</p><![endif]--><script>var x = 1;</script><h1>Winter&#39;s sale</h1>
            <span style="visibility:hidden">also hidden</span><div hidden>gone</div><p>Everything   must go.</p></body></html>
        """.trimIndent()
        assertEquals("Hidden preheader text Winter's sale Everything must go.", Snippets.ofBody(null, html))
        // Hidden text after the first visible words isn't a preheader: tracking, alternative content.
        assertEquals("Hello there", Snippets.ofHtml("""<p>Hello</p><div style="display:none">open-pixel 123</div><p>there</p>"""))
        // Only padding hidden at the start: nothing of it shows.
        assertEquals("Hello", Snippets.ofHtml("""<div style="display:none">&zwnj;&nbsp;&#847; &zwnj;</div><p>Hello</p>"""))
    }

    @Test
    fun `angle brackets in plain text are text, even around an element's name`() {
        val plain = "Use <b> for bold and <br> for a break, e.g. <p>; see <table> in the docs"
        assertFalse(Snippets.isHtml(plain))
        assertFalse(Snippets.hasMarkup(plain))
        assertEquals(plain, Snippets.ofBody(plain, null))
        assertEquals("Use <b> for bold", Snippets.ofProvider("Use &lt;b&gt; for bold"))
        // Markup a part starts with is HTML, leading spaces or padding before it or not.
        assertTrue(Snippets.isHtml("\n  \u200B<div>x</div>"))
        assertTrue(Snippets.isHtml("\u2007\u202F\u200C<table class=x>"))
        assertTrue(Snippets.isHtml("<!DOCTYPE html><p>x"))
    }

    @Test
    fun `invisible padding goes and the length is capped without a broken character`() {
        assertEquals("Hi there", Snippets.ofHtml("<p>Hi\u200B\u200C\u034F&nbsp;&nbsp;there\uFEFF</p>"))
        val long = "a".repeat(Snippets.LENGTH - 1) + "\uD83D\uDE00" + "more"
        val s = Snippets.ofPlain(long)!!
        assertEquals(Snippets.LENGTH - 1, s.length)
        assertFalse(s.last().isHighSurrogate())
        assertNull(Snippets.ofPlain("  \n> only a quote"))
        assertNull(Snippets.ofBody(null, null))
    }

    @Test
    fun `a Gmail snippet is unescaped, and markup in it, even cut off mid-tag, is taken out`() {
        assertEquals("It's Tom & Jerry", Snippets.ofProvider("It&#39;s Tom &amp; Jerry"))
        // Escaped markup that ends in the middle of a tag, as Gmail's 200 characters do.
        assertEquals(
            "Your receipt",
            Snippets.ofProvider("&lt;p&gt;Your receipt&lt;/p&gt; &lt;div class=&quot;x-fragment is-locked&quot; data"),
        )
        // All markup: nothing visible, so none (the body gives one later).
        assertNull(Snippets.ofProvider("&lt;div class=&quot;x-fragment is-locked&quot; data-a=&quot;1&quot;&gt;&lt;/div&gt;&lt;table"))
        // Escaped angle brackets that aren't markup stay as they are.
        assertEquals("Ada <ada@example.org> said 1 < 2", Snippets.ofProvider("Ada &lt;ada@example.org&gt; said 1 &lt; 2"))
    }

    @Test
    fun `joiners inside words and emoji stay, so normal mail's snippets look as they did`() {
        // A family emoji is one picture only with its zero-width joiners; Persian writes a word's parts with a non-joiner.
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 at the park"
        assertEquals(family, Snippets.ofProvider(family))
        val persian = "\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645 \u0628\u0631\u0648\u0645"
        assertEquals(persian, Snippets.ofProvider(persian))
        assertEquals(persian, Snippets.ofPlain(persian))
        // Padding joiners, between spaces, still go.
        assertEquals("Hi there", Snippets.ofPlain("Hi \u200C\u00A0\u200D there"))
        assertEquals("Hi there", Snippets.ofPlain("Hi \u034F\u200C\u034F there"))
    }

    @Test
    fun `padding joiners go at a word's edge, after a preheader and alone, and emoji with skin tones and flags keep theirs`() {
        assertEquals("Big sale today Shop now", Snippets.ofPlain("\u200DBig sale today\u200C\u00A0\u200C\u00A0\u200C\u200C Shop now\u200D"))
        assertEquals("Sale", Snippets.ofPlain("Sale\u034F\u200C\u00AD\u200C"))
        assertNull(Snippets.ofPlain("\u200D \u200C"))
        // A runner with a skin tone and a sign, a rainbow flag (variation selector before the joiner), a pirate flag.
        for (emoji in listOf("\uD83C\uDFC3\uD83C\uDFFD\u200D\u2642\uFE0F", "\uD83C\uDFF3\uFE0F\u200D\uD83C\uDF08", "\uD83C\uDFF4\u200D\u2620\uFE0F")) {
            assertEquals("Go $emoji now", Snippets.ofPlain("Go $emoji now"))
        }
        // A body of nothing but padding, as long as is read: no slow matching.
        val padding = "\u200C\u00A0\u034F\u200D".repeat(Snippets.MAX_INPUT / 4 - 2) + "Words"
        val started = System.nanoTime()
        assertEquals("Words", Snippets.ofPlain(padding))
        assertTrue(System.nanoTime() - started < 2_000_000_000L)
    }

    @Test
    fun `markup is told from text`() {
        assertTrue(Snippets.hasMarkup("<br>"))
        assertTrue(Snippets.hasMarkup("text <!-- a comment -->"))
        assertTrue(Snippets.hasMarkup("<!doctype html>"))
        assertTrue(Snippets.hasMarkup("ends inside <table"))
        assertTrue(Snippets.hasMarkup("words then <div class=\"x\">more"))
        assertFalse(Snippets.hasMarkup("press <Enter2> or <foo>"))
        assertFalse(Snippets.hasMarkup("x<y and y>z"))
    }

    @Test
    fun `entities`() {
        assertEquals("<a> \"b\" 'c' & é", Snippets.unescape("&lt;a&gt; &quot;b&quot; &#39;c&#39; &amp; &#xe9;"))
        assertEquals("&bogus;", Snippets.unescape("&bogus;"))
        // Any of HTML's named ones, a hex code in capitals; not a number past Unicode, nor NUL, nor a word with & and ;.
        assertEquals("\u200C \u2007 \u2014 \u00E9", Snippets.unescape("&zwnj; &numsp; &mdash; &#XE9;"))
        assertEquals("&#1114112; &#0; R&D; next", Snippets.unescape("&#1114112; &#0; R&D; next"))
        // Not half a surrogate pair.
        assertEquals("&#xD800; &#56320;", Snippets.unescape("&#xD800; &#56320;"))
    }

    @Test
    fun `a preview's padding written as codes shows as nothing, however it came (#644)`() {
        // In a text/plain part, as some newsletters send it.
        assertEquals("20% off gift cards Shop now", Snippets.ofPlain("20% off gift cards &zwnj; &#8199;&zwnj; &#8199;&zwnj; Shop now"))
        // Gmail's snippet of that: escaped once more.
        assertEquals("20% off gift cards Shop now", Snippets.ofProvider("20% off gift cards &amp;zwnj; &amp;#8199;&amp;zwnj; Shop now"))
        // HTML whose text holds the codes escaped (the reader shows them; the preview doesn't).
        assertEquals("20% off Shop now", Snippets.ofHtml("<p>20% off &amp;zwnj;&amp;#8199; Shop now</p>"))
        // Stored snippets made before: as the repair makes them again.
        assertEquals("Hi there", Snippets.ofProvider("Hi &zwnj;&#847; there", escaped = false))
        // Ordinary text with & and ; is left as it is.
        assertEquals("Tom & Jerry; R&D; 1 & 2", Snippets.ofPlain("Tom & Jerry; R&D; 1 & 2"))
        // Other codes in the text are what was written, as a developer writes them: decoded no further, and no markup made.
        assertEquals("Write &amp; or &lt;div&gt; &mdash; ok", Snippets.ofPlain("Write &amp; or &lt;div&gt; &mdash; ok"))
        assertEquals("Write &amp; or &lt;div class=x&gt;", Snippets.ofProvider("Write &amp;amp; or &amp;lt;div class=x&amp;gt;"))
        assertEquals("Write &lt;p&gt;", Snippets.ofHtml("<p>Write &amp;lt;p&amp;gt;</p>"))
        // Markup after padding codes is still markup.
        assertEquals("Hi there", Snippets.ofProvider("&amp;zwnj;&amp;#8199; <p>Hi</p><p>there</p>"))
        // A decoded joiner inside a Persian word stays (it writes the word); &nbsp; between words is a space.
        assertEquals("\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645 a b", Snippets.ofPlain("\u0645\u06CC&zwnj;\u062E\u0648\u0627\u0647\u0645 a&nbsp;b"))
        assertTrue(Snippets.hasPaddingCode("Hi &amp;zwnj; &#8199;"))
        assertFalse(Snippets.hasPaddingCode("Write &amp; or &lt;div&gt; &mdash; R&D;"))
        // A body of nothing but ampersands and codes, as long as is read: no slow matching.
        val codes = "&amp;&zwnj;&#8199;&bogus;&".repeat(Snippets.MAX_INPUT / 25) + "Words"
        val started = System.nanoTime()
        assertEquals("&amp; &bogus;&".repeat(Snippets.MAX_INPUT / 25).take(Snippets.LENGTH).trimEnd(), Snippets.ofPlain(codes))
        assertTrue(System.nanoTime() - started < 2_000_000_000L)
    }
}
