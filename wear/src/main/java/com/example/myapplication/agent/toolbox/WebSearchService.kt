package com.example.myapplication.agent.toolbox

import com.example.myapplication.agent.mcp.McpEndpointPolicy
import com.example.myapplication.agent.mcp.McpEndpointVerdict
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.URI

/**
 * Pure, testable search response normalization, URL safety filtering,
 * deduplication, and bounded traceable page enrichment.
 */
internal object WebSearchService {
    const val MAX_RESULTS = 3
    const val MAX_FETCH_TOP = 2
    const val MAX_URL_LENGTH = 2048
    const val MAX_SNIPPET_CHARS = 600
    const val MAX_SUMMARY_CHARS = 400
    const val MAX_EXCERPT_CHARS = 1200

    fun sanitizePublicHttpsUrl(raw: String?): String? {
        val candidate = raw?.trim().orEmpty()
        if (candidate.isEmpty() || candidate.length > MAX_URL_LENGTH) return null
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null || uri.port == 0) return null
        val normalized = runCatching {
            URI(uri.scheme, null, uri.host, uri.port, uri.rawPath, uri.rawQuery, null).toASCIIString()
        }.getOrNull() ?: return null
        val endpoint = (McpEndpointPolicy.parse(normalized) as? McpEndpointVerdict.Accept)?.endpoint ?: return null
        if (endpoint.scheme != "https" || endpoint.port != 443 || endpoint.isLoopback) return null
        return normalized
    }

    fun parseAndEnrich(
        query: String,
        rawJson: String,
        fetchTop: Int = 0,
        pageFetcher: ((String) -> JSONObject)? = null
    ): JSONObject {
        val json = runCatching { JSONObject(rawJson) }.getOrNull()
            ?: return JSONObject().apply {
                put("status", "error")
                put("error_type", "invalid_response")
                put("query", query)
                put("message", "检索响应格式无法解析")
            }

        data class Candidate(val title: String, val snippet: String, val rawUrl: String)

        val candidates = mutableListOf<Candidate>()
        val heading = json.optString("Heading", "").trim()
        val abstractText = json.optString("AbstractText", "").trim()
        val abstractUrl = json.optString("AbstractURL", "").trim()
        if (abstractText.isNotEmpty() || abstractUrl.isNotEmpty()) {
            candidates += Candidate(
                title = heading.ifBlank { query },
                snippet = abstractText.take(MAX_SNIPPET_CHARS),
                rawUrl = abstractUrl
            )
        }

        val relatedTopics = json.optJSONArray("RelatedTopics")
        if (relatedTopics != null) {
            for (i in 0 until relatedTopics.length()) {
                val topic = relatedTopics.optJSONObject(i) ?: continue
                val text = topic.optString("Text", "").trim()
                val firstUrl = topic.optString("FirstURL", "").trim()
                if (text.isNotEmpty() || firstUrl.isNotEmpty()) {
                    candidates += Candidate(
                        title = heading.ifBlank { text.substringBefore(" - ").take(80).ifBlank { query } },
                        snippet = text.take(MAX_SNIPPET_CHARS),
                        rawUrl = firstUrl
                    )
                }
            }
        }

        if (candidates.isEmpty()) {
            return JSONObject().apply {
                put("status", "no_results")
                put("query", query)
                put("results_count", 0)
                put("results", JSONArray())
                put("message", "检索请求已成功发起，但未能检索到关键词 [$query] 的公开知识库条目或摘要。")
            }
        }

        val seenUrls = mutableSetOf<String>()
        val resultsArray = JSONArray()
        val nonEmptySnippets = mutableListOf<String>()
        var unsafeSkipped = 0
        var duplicateSkipped = 0
        var fetchedCount = 0
        val maxFetch = fetchTop.coerceIn(0, MAX_FETCH_TOP)

        for (candidate in candidates) {
            if (resultsArray.length() >= MAX_RESULTS) break
            val safeUrl = if (candidate.rawUrl.isNotEmpty()) {
                val validated = sanitizePublicHttpsUrl(candidate.rawUrl)
                if (validated == null) {
                    unsafeSkipped += 1
                    continue
                } else {
                    if (!seenUrls.add(validated)) {
                        duplicateSkipped += 1
                        continue
                    }
                    validated
                }
            } else {
                null
            }

            if (candidate.snippet.isEmpty() && safeUrl == null) continue

            val entry = JSONObject().apply {
                put("title", candidate.title)
                put("snippet", candidate.snippet)
                put("snippet_empty", candidate.snippet.isEmpty())
                put("source", "duckduckgo_instant_answer")
                if (safeUrl != null) put("url", safeUrl)
            }

            if (safeUrl != null && pageFetcher != null && fetchedCount < maxFetch) {
                fetchedCount += 1
                attachFetchedExcerpt(entry, safeUrl, pageFetcher)
            }

            if (candidate.snippet.isNotEmpty()) nonEmptySnippets += candidate.snippet
            resultsArray.put(entry)
        }

        if (resultsArray.length() == 0) {
            return JSONObject().apply {
                put("status", if (unsafeSkipped > 0) "unsafe_url" else "no_results")
                put("query", query)
                put("results_count", 0)
                put("results", resultsArray)
                put("unsafe_url_skipped", unsafeSkipped)
                put("duplicate_url_skipped", duplicateSkipped)
                put("message", if (unsafeSkipped > 0) "检索结果链接不符合公开 HTTPS 安全规则，未建立连接" else "未能检索到有效条目")
            }
        }

        val status = if (nonEmptySnippets.isEmpty()) "empty_snippet" else "success"
        return JSONObject().apply {
            put("status", status)
            put("query", query)
            put("results_count", resultsArray.length())
            put("results", resultsArray)
            put("duplicate_url_skipped", duplicateSkipped)
            put("unsafe_url_skipped", unsafeSkipped)
            if (nonEmptySnippets.isNotEmpty()) {
                put("summary", nonEmptySnippets.joinToString("\n\n").take(MAX_SUMMARY_CHARS))
            } else {
                put("message", "已找到来源链接，但摘要为空")
            }
        }
    }

    private fun attachFetchedExcerpt(
        entry: JSONObject,
        safeUrl: String,
        pageFetcher: (String) -> JSONObject
    ) {
        val fetched = try {
            pageFetcher(safeUrl)
        } catch (e: SocketTimeoutException) {
            entry.put("fetch_status", "timeout")
            entry.put("fetch_error", "读取来源页面超时")
            return
        } catch (e: Exception) {
            entry.put("fetch_status", "unreadable_page")
            entry.put("fetch_error", e.message?.take(120) ?: "页面不可读")
            return
        }

        when (fetched.optString("status")) {
            "success" -> {
                val excerpt = fetched.optString("untrusted_text").take(MAX_EXCERPT_CHARS)
                val truncated = fetched.optBoolean("source_truncated", false) ||
                    !fetched.isNull("next_offset") ||
                    fetched.optString("untrusted_text").length > MAX_EXCERPT_CHARS
                entry.put("fetch_status", "ok")
                entry.put("untrusted_excerpt", excerpt)
                entry.put("source_truncated", truncated)
            }
            else -> {
                val errType = fetched.optString("error_type", "unreadable_page")
                entry.put("fetch_status", errType.ifBlank { "unreadable_page" })
                entry.put("fetch_error", fetched.optString("message", "页面不可读").take(120))
            }
        }
    }

    fun providerFallback(localResult: JSONObject): JSONObject = localResult.apply {
        put("search_route", "local_fallback")
        put("hosted_search_supported", false)
        put("route_note", "当前供应商未配置托管搜索端点，已回退到本地检索")
    }

    fun errorResult(query: String, error: Throwable): JSONObject {
        val isTimeout = error is SocketTimeoutException ||
            error.cause is SocketTimeoutException ||
            error.message?.contains("timeout", ignoreCase = true) == true
        return JSONObject().apply {
            put("status", if (isTimeout) "timeout" else "error")
            put("error_type", if (isTimeout) "timeout" else "search_failed")
            put("query", query)
            put("message", if (isTimeout) "检索请求超时" else "网络检索失败: ${error.localizedMessage ?: "连接超时或网络未就绪"}")
        }
    }
}
