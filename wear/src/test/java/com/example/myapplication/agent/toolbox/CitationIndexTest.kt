package com.example.myapplication.agent.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CitationIndexTest {

    @Test
    fun canonicalizesSchemeHostDefaultPortFragmentTrackingParamsAndParamOrder() {
        val first = CitationIndex.canonicalizeUrl(
            "HTTPS://EXAMPLE.COM.:443/docs/Guide?utm_source=news&utm_medium=email&fbclid=fb1&gclid=g1&yclid=y1&mc_cid=m1&mc_eid=m2&ref=home&Ref=top&b=2&a=1&a=0#section"
        )
        assertEquals("https://example.com/docs/Guide?a=0&a=1&b=2", first)

        assertEquals(
            "http://example.com/page",
            CitationIndex.canonicalizeUrl("http://EXAMPLE.COM:80/page?utm_campaign=x#frag")
        )
        assertEquals(
            "https://example.com:8443/page",
            CitationIndex.canonicalizeUrl("https://example.com:8443/page?utm_term=y")
        )
        assertEquals(
            "https://example.com:80/page",
            CitationIndex.canonicalizeUrl("https://example.com:80/page")
        )
        assertEquals(
            "http://example.com:443/page",
            CitationIndex.canonicalizeUrl("http://example.com:443/page")
        )
        assertEquals(
            "https://example.com/",
            CitationIndex.canonicalizeUrl("https://EXAMPLE.COM:443#top")
        )
        assertEquals(
            "https://example.com/search?a=1&flag",
            CitationIndex.canonicalizeUrl("https://example.com/search?flag&%75tm_source=encoded&a=1")
        )
    }

    @Test
    fun rejectsMalformedNonHttpAndUserinfoUrls() {
        val invalid = listOf(
            null,
            "",
            "   ",
            "not a url",
            "ftp://example.com/file",
            "javascript:alert(1)",
            "https://user:pass@example.com/a",
            "https://example.com:0/a",
            "https://example.com:99999/a",
            "https://example.com:/a",
            "https://example.com/a" + "x".repeat(CitationIndex.MAX_URL_LENGTH)
        )
        for (raw in invalid) {
            assertNull("Expected null for $raw", CitationIndex.canonicalizeUrl(raw))
        }
    }

    @Test
    fun deduplicatesKeepingBestTitleSnippetMergedCountAndStableNumbers() {
        val index = CitationIndex()

        val e1 = index.add(
            SearchResultEntry(
                url = "https://example.com/guide?utm_source=feed&b=2&a=1#one",
                title = "",
                snippet = "Short",
                source = "source_a"
            )
        )
        val e2 = index.add(
            SearchResultEntry(
                url = "https://other.org/",
                title = "Other Site",
                snippet = "Second result",
                source = "source_b"
            )
        )
        val e1Merged = index.add(
            SearchResultEntry(
                url = "https://EXAMPLE.COM:443/guide?a=1&b=2&fbclid=123#two",
                title = "Complete Guide",
                snippet = "A much longer and more informative snippet",
                source = "source_c"
            )
        )
        val e1DuplicateSource = index.add(
            SearchResultEntry(
                url = "https://example.com/guide?a=1&b=2&ref=nav",
                title = "Short",
                snippet = "Tiny",
                source = "source_a"
            )
        )
        assertNull(index.add(SearchResultEntry(url = "ftp://invalid.example/", title = "Ignored")))

        assertEquals(1, e1!!.number)
        assertEquals(2, e2!!.number)
        assertEquals(1, e1Merged!!.number)
        assertEquals(1, e1DuplicateSource!!.number)
        assertEquals(2, index.size)

        val entries = index.entries()
        assertEquals(2, entries.size)
        val first = entries[0]
        assertEquals(1, first.number)
        assertEquals("https://example.com/guide?a=1&b=2", first.canonicalUrl)
        assertEquals("Complete Guide", first.title)
        assertEquals("A much longer and more informative snippet", first.snippet)
        assertEquals(3, first.mergedCount)
        assertEquals(listOf("source_a", "source_c"), first.sources)

        assertEquals(1, index.numberFor("https://example.com/guide?a=1&b=2&gclid=9"))
        assertEquals(2, index.numberFor("https://OTHER.ORG:443"))
        assertNull(index.numberFor("https://missing.example/"))
    }

    @Test
    fun formatsConciseMarkdownReferenceListAndEscapesBrackets() {
        val index = CitationIndex.fromEntries(
            listOf(
                SearchResultEntry(
                    url = "https://example.com/a",
                    title = "[Draft] Wear Guide\nLine 2"
                ),
                SearchResultEntry(
                    url = "https://example.com/b",
                    title = "",
                    snippet = "Summary text for item B"
                )
            )
        )

        assertEquals(
            "[1] [\\[Draft\\] Wear Guide Line 2](https://example.com/a)\n[2] https://example.com/b",
            index.formatMarkdown()
        )
        assertEquals(
            "[1] [\\[Draft\\] Wear Guide Line 2](https://example.com/a)\n[2] https://example.com/b — Summary text for item B",
            index.formatMarkdown(includeSnippets = true)
        )
        assertTrue(CitationIndex().formatMarkdown().isEmpty())
    }
}
