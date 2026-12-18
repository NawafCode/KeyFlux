package com.keyflux

import com.keyflux.util.PasteSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PasteSanitizerTests {

    @Test fun `empty input is returned as is`() {
        assertSame("", PasteSanitizer.sanitize(""))
    }

    @Test fun `plain text without urls or runs is returned as is`() {
        val text = "hello world"
        assertSame(text, PasteSanitizer.sanitize(text))
    }

    @Test fun `utm params are stripped from a url`() {
        val url = "https://example.com/page?utm_source=fb&utm_medium=cpc&id=7"
        assertEquals("https://example.com/page?id=7", PasteSanitizer.sanitize(url))
    }

    @Test fun `all tracked params gone leaves the bare url`() {
        assertEquals("https://example.com/page", PasteSanitizer.sanitize("https://example.com/page?fbclid=abc"))
    }

    @Test fun `non tracking params survive`() {
        val url = "https://example.com/page?q=search&page=2"
        assertEquals(url, PasteSanitizer.sanitize(url))
    }

    @Test fun `fragment is preserved after stripping`() {
        assertEquals("https://example.com/page?id=7#sec", PasteSanitizer.sanitize("https://example.com/page?utm_source=x&id=7#sec"))
    }

    @Test fun `amazon product link is shortened`() {
        val url = "https://www.amazon.com/dp/B0CHX9QW1K/ref=sr_1_1?crid=xyz&keywords=phone"
        assertEquals("https://www.amazon.com/dp/B0CHX9QW1K", PasteSanitizer.sanitize(url))
    }

    @Test fun `amazon gp product link is shortened`() {
        val url = "https://www.amazon.co.uk/gp/product/B0CHX9QW1K/ref=asc_df"
        assertEquals("https://www.amazon.co.uk/dp/B0CHX9QW1K", PasteSanitizer.sanitize(url))
    }

    @Test fun `url inside a sentence is cleaned in place`() {
        val text = "look at this https://example.com/x?utm_source=a then see"
        assertEquals("look at this https://example.com/x then see", PasteSanitizer.sanitize(text))
    }

    @Test fun `multiple spaces collapse to one`() {
        assertEquals("a b", PasteSanitizer.sanitize("a   b"))
    }

    @Test fun `tabs collapse to a space`() {
        assertEquals("a b", PasteSanitizer.sanitize("a\t\tb"))
    }

    @Test fun `runs of blank lines collapse to one`() {
        assertEquals("a\n\nb", PasteSanitizer.sanitize("a\n\n\n\nb"))
    }

    @Test fun `stripParams keeps the fragment when query is dropped`() {
        assertEquals("https://example.com/#top", PasteSanitizer.stripParams("https://example.com/?utm_source=x#top"))
    }

    @Test fun `uppercase scheme url is still sanitized`() {
        val url = "HTTPS://example.com/p?utm_source=mail&id=2"
        assertEquals("HTTPS://example.com/p?id=2", PasteSanitizer.sanitize(url))
    }

    @Test fun `multiline code indentation survives while inline runs collapse`() {
        val code = "fun f() {\n    val x = 1   + 2\n\treturn x\n}"
        val expected = "fun f() {\n    val x = 1 + 2\n\treturn x\n}"
        assertEquals(expected, PasteSanitizer.sanitize(code))
    }
}
