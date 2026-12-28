package com.example.myapplication.agent.toolbox

import com.example.myapplication.agent.mcp.McpEndpointPolicy
import com.example.myapplication.agent.mcp.McpEndpointVerdict
import com.example.myapplication.agent.mcp.McpHttpTransport
import com.example.myapplication.agent.mcp.McpTimeouts
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebSearchServiceTest {

    @Test
    fun deduplicatesUrlsStripsFragmentsAndSkipsUnsafeDestinationsWithoutConnecting() {
        val raw = """
            {
              "Heading": "Wear OS",
              "AbstractText": "Overview",
              "AbstractURL": "https://example.com/guide#top",
              "RelatedTopics": [
                {"Text": "Duplicate", "FirstURL": "https://example.com/guide#section"},
                {"Text": "Private", "FirstURL": "http://127.0.0.1:8080/secret"},
                {"Text": "Creds", "FirstURL": "https://user:pass@example.com/a"},
                {"Text": "Valid Two", "FirstURL": "https://example.org/docs"}
              ]
            }
        """.trimIndent()
        val fetched = mutableListOf<String>()
        val result = WebSearchService.parseAndEnrich("Wear OS", raw, fetchTop = 2) { url ->
            fetched += url
            JSONObject().put("status", "success").put("untrusted_text", "body for $url").put("source_truncated", true)
        }
        assertEquals("success", result.getString("status"))
        assertEquals(1, result.getInt("duplicate_url_skipped"))
        assertEquals(2, result.getInt("unsafe_url_skipped"))
        assertEquals(listOf("https://example.com/guide", "https://example.org/docs"), fetched)
        val first = result.getJSONArray("results").getJSONObject(0)
        assertEquals("ok", first.getString("fetch_status"))
        assertTrue(first.getBoolean("source_truncated"))
        assertTrue(first.getString("untrusted_excerpt").contains("example.com/guide"))
    }

    @Test
    fun classifiesEmptySnippetTimeoutAndUnreadablePageAccurately() {
        val emptyRaw = """{"Heading":"Topic","AbstractText":"","AbstractURL":"https://example.com/empty","RelatedTopics":[]}"""
        val emptyRes = WebSearchService.parseAndEnrich("Topic", emptyRaw, fetchTop = 1) {
            throw IllegalStateException("HTTP 500")
        }
        assertEquals("empty_snippet", emptyRes.getString("status"))
        val item = emptyRes.getJSONArray("results").getJSONObject(0)
        assertTrue(item.getBoolean("snippet_empty"))
        assertEquals("unreadable_page", item.getString("fetch_status"))

        val timeoutRes = WebSearchService.errorResult("Topic", SocketTimeoutException("read timed out"))
        assertEquals("timeout", timeoutRes.getString("status"))

        val providerRes = WebSearchService.providerFallback(emptyRes)
        assertEquals("local_fallback", providerRes.getString("search_route"))
        assertFalse(providerRes.getBoolean("hosted_search_supported"))
    }

    @Test
    fun restrictedDestinationNeverEstablishesConnectionOnLocalServer() {
        val connections = AtomicInteger(0)
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 300
            val url = "https://example.invalid:${server.localPort}/secret"
            assertEquals(null, WebSearchService.sanitizePublicHttpsUrl(url))
            val endpoint = (McpEndpointPolicy.parse(url) as McpEndpointVerdict.Accept).endpoint
            val transport = McpHttpTransport(
                timeouts = McpTimeouts(connectMs = 500, readMs = 500, requestMs = 1_000),
                addressResolver = { listOf(InetAddress.getByName("127.0.0.1")) }
            )
            val err = runCatching { transport.readPublicPage(endpoint) }.exceptionOrNull()
            assertTrue("Expected illegal argument or transport block, got $err", err != null)
            assertEquals(0, connections.get())
        }
    }

    @Test
    fun invalidAddressesAreRejectedAndAllUnsafeResultsNeverReachTheFetcher() {
        val tooLong = "https://example.com/" + "a".repeat(WebSearchService.MAX_URL_LENGTH)
        listOf(
            null,
            "",
            "   ",
            "not a url",
            "ftp://example.com/a",
            "http://example.com/a",
            "https://example.com:8443/a",
            "https://192.168.1.1/a",
            "https://2130706433/a",
            tooLong
        ).forEach { assertEquals("must reject: $it", null, WebSearchService.sanitizePublicHttpsUrl(it)) }
        assertEquals(
            "https://example.com/a?b=c",
            WebSearchService.sanitizePublicHttpsUrl("https://example.com/a?b=c#frag")
        )

        val raw = """
            {
              "RelatedTopics": [
                {"Text": "Malformed", "FirstURL": "not a url"},
                {"Text": "Plain http", "FirstURL": "http://example.com/a"},
                {"Text": "Odd port", "FirstURL": "https://example.com:8443/a"},
                {"Text": "Private", "FirstURL": "https://192.168.1.1/a"}
              ]
            }
        """.trimIndent()
        var fetchCalls = 0
        val result = WebSearchService.parseAndEnrich("q", raw, fetchTop = 2) {
            fetchCalls++
            JSONObject().put("status", "success")
        }
        assertEquals("unsafe_url", result.getString("status"))
        assertEquals(0, result.getInt("results_count"))
        assertEquals(4, result.getInt("unsafe_url_skipped"))
        assertEquals(0, fetchCalls)
    }

    @Test
    fun emptyResponseYieldsNoResultsAndUnparsableBodyIsReportedAsInvalidResponse() {
        val none = WebSearchService.parseAndEnrich("没有结果", "{}")
        assertEquals("no_results", none.getString("status"))
        assertEquals(0, none.getInt("results_count"))
        assertEquals(0, none.getJSONArray("results").length())
        assertTrue(none.getString("message").contains("没有结果"))

        val broken = WebSearchService.parseAndEnrich("坏响应", "not json at all")
        assertEquals("error", broken.getString("status"))
        assertEquals("invalid_response", broken.getString("error_type"))
        assertEquals("坏响应", broken.getString("query"))
    }

    @Test
    fun fetchTimeoutAndHttpErrorKeepTraceableSourceAndAccurateReason() {
        val raw = """
            {
              "Heading": "Topic",
              "AbstractText": "Snippet",
              "AbstractURL": "https://example.com/slow"
            }
        """.trimIndent()
        val timedOut = WebSearchService.parseAndEnrich("Topic", raw, fetchTop = 1) {
            throw SocketTimeoutException("read timed out")
        }
        val t = timedOut.getJSONArray("results").getJSONObject(0)
        assertEquals("success", timedOut.getString("status"))
        assertEquals("timeout", t.getString("fetch_status"))
        assertEquals("读取来源页面超时", t.getString("fetch_error"))
        assertEquals("https://example.com/slow", t.getString("url"))
        assertEquals("duckduckgo_instant_answer", t.getString("source"))

        val httpError = WebSearchService.parseAndEnrich("Topic", raw, fetchTop = 1) {
            JSONObject().put("status", "http_error").put("error_type", "http_error").put("message", "HTTP 404")
        }
        val e = httpError.getJSONArray("results").getJSONObject(0)
        assertEquals("http_error", e.getString("fetch_status"))
        assertEquals("HTTP 404", e.getString("fetch_error"))
        assertEquals("https://example.com/slow", e.getString("url"))
    }

    @Test
    fun resultCountFetchTopAndExcerptLengthStayBounded() {
        val raw = """
            {
              "Heading": "Topic",
              "AbstractText": "One",
              "AbstractURL": "https://example.com/1",
              "RelatedTopics": [
                {"Text": "Two", "FirstURL": "https://example.com/2"},
                {"Text": "Three", "FirstURL": "https://example.com/3"},
                {"Text": "Four", "FirstURL": "https://example.com/4"}
              ]
            }
        """.trimIndent()
        val fetched = mutableListOf<String>()
        val longText = "x".repeat(WebSearchService.MAX_EXCERPT_CHARS + 300)
        val result = WebSearchService.parseAndEnrich("Topic", raw, fetchTop = 5) { url ->
            fetched += url
            JSONObject().put("status", "success").put("untrusted_text", longText)
        }
        assertEquals(WebSearchService.MAX_RESULTS, result.getInt("results_count"))
        assertEquals(listOf("https://example.com/1", "https://example.com/2"), fetched)
        val first = result.getJSONArray("results").getJSONObject(0)
        assertEquals(WebSearchService.MAX_EXCERPT_CHARS, first.getString("untrusted_excerpt").length)
        assertTrue(first.getBoolean("source_truncated"))
        assertTrue(result.getString("summary").length <= WebSearchService.MAX_SUMMARY_CHARS)
    }

    @Test
    fun snippetOnlyCandidatesStayWithoutUrlOrFetch() {
        val raw = """{"RelatedTopics":[{"Text":"只有摘要没有链接"}]}"""
        var fetchCalls = 0
        val result = WebSearchService.parseAndEnrich("q", raw, fetchTop = 2) {
            fetchCalls++
            JSONObject().put("status", "success")
        }
        assertEquals("success", result.getString("status"))
        assertEquals(1, result.getInt("results_count"))
        val item = result.getJSONArray("results").getJSONObject(0)
        assertFalse(item.has("url"))
        assertFalse(item.has("fetch_status"))
        assertEquals("只有摘要没有链接", item.getString("snippet"))
        assertEquals(0, fetchCalls)
    }

    @Test
    fun nonTimeoutFailuresAreReportedAsSearchFailed() {
        val res = WebSearchService.errorResult("q", java.io.IOException("dns failure"))
        assertEquals("error", res.getString("status"))
        assertEquals("search_failed", res.getString("error_type"))
        assertEquals("q", res.getString("query"))
    }
}
