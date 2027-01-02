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

    @Test fun `text right after a link is never deleted`() {
        assertEquals(
            "see (https://www.amazon.com/dp/B0BDHWDR12), then call",
            PasteSanitizer.sanitize("see (https://www.amazon.com/dp/B0BDHWDR12/ref=sr_1_1?psc=1), then call")
        )
        // Marks used by the languages the app is translated to, plus common wrappers.
        for (mark in listOf(".", ",", ";", ":", "!", "?", "...", "\u2026", ").", "\u060C", "\u061B", "\u061F", "\u06D4",
            "\u201D", "\u2019", "\u00BB", "*", "`", "|", "\uD83D\uDE00", "\u00A0")
        ) {
            assertEquals(
                "go https://example.com/x$mark now",
                PasteSanitizer.sanitize("go https://example.com/x?utm_source=a$mark now")
            )
            assertEquals(
                "go https://www.amazon.com/dp/B0BDHWDR12$mark now",
                PasteSanitizer.sanitize("go https://www.amazon.com/dp/B0BDHWDR12?psc=1$mark now")
            )
        }
    }

    @Test fun `question mark after a plain link stays`() {
        val text = "have you seen https://example.com/page? yes"
        assertSame(text, PasteSanitizer.sanitize(text))
    }

    @Test fun `markdown links stay intact even without spaces between them`() {
        assertEquals(
            "[a](https://example.com/)[b](https://example.com/?id=2), done",
            PasteSanitizer.sanitize("[a](https://example.com/?utm_source=x)[b](https://example.com/?utm_source=y&id=2), done")
        )
    }

    @Test fun `brackets that belong to the link stay in it`() {
        assertEquals(
            "https://en.wikipedia.org/wiki/Mercury_(planet)#Orbit",
            PasteSanitizer.sanitize("https://en.wikipedia.org/wiki/Mercury_(planet)?utm_source=x#Orbit")
        )
    }

    // Without a separator the end of the value is unknown, so the param stays.
    @Test fun `text glued to a tracking value is kept with it`() {
        for (text in listOf(
            "https://example.com/?utm_source=x,2027-01-02,phone",
            "|https://example.com/?utm_source=x|cell|",
            "https://example.com/?utm_source=x\u060C\u062B\u0645",
            "https://example.com/?utm_source=x\u2014and then",
            "https://www.amazon.com/dp/B0CHX9QW1K,12.99,phone"
        )) {
            assertEquals(text, PasteSanitizer.sanitize(text))
        }
    }

    @Test fun `ref and source are kept because they can select content`() {
        for (url in listOf(
            "https://api.github.com/repos/a/b/contents/c?ref=dev",
            "https://example.com/search?source=archive&q=x"
        )) {
            assertEquals(url, PasteSanitizer.sanitize(url))
        }
    }

    @Test fun `amazon link is shortened in every form it is copied in`() {
        val expected = "https://www.amazon.com/dp/B0CHX9QW1K"
        for (url in listOf(
            "https://www.amazon.com/Some-Phone-Case-Black/dp/B0CHX9QW1K/ref=sr_1_1?keywords=phone%2Ccase&qid=17",
            "https://amazon.com/gp/aw/d/B0CHX9QW1K?psc=1",
            "https://www.amazon.com/dp/B0CHX9QW1K#customerReviews",
            "https://www.amazon.com/dp/B0CHX9QW1K/"
        )) {
            assertEquals(expected, PasteSanitizer.sanitize(url))
        }
        // The language in the path decides what the receiver reads.
        assertEquals(
            "https://www.amazon.sa/-/en/dp/B0CHX9QW1K",
            PasteSanitizer.sanitize("https://www.amazon.sa/-/en/Some-Phone-Case/dp/B0CHX9QW1K/ref=sr_1_1?th=1")
        )
    }
}
