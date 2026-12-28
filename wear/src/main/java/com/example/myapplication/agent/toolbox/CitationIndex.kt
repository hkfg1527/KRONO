package com.example.myapplication.agent.toolbox

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/** Raw search result candidate fed into [CitationIndex]. */
data class SearchResultEntry(
    val url: String,
    val title: String = "",
    val snippet: String = "",
    val source: String = ""
)

/** Deduplicated search entry assigned a stable 1-based citation number. */
data class CitationEntry(
    val number: Int,
    val canonicalUrl: String,
    val title: String,
    val snippet: String,
    val mergedCount: Int,
    val sources: List<String>
)

/**
 * URL canonicalizer, search-result deduplicator, and stable `[1]`/`[2]` citation formatter.
 *
 * Pure JVM (zero Android dependency).
 */
class CitationIndex {
    private val lock = Any()
    private val entriesByUrl = LinkedHashMap<String, MutableEntry>()

    private class MutableEntry(
        val number: Int,
        val canonicalUrl: String,
        var title: String,
        var snippet: String,
        var mergedCount: Int,
        val sources: LinkedHashSet<String>
    ) {
        fun snapshot(): CitationEntry = CitationEntry(
            number = number,
            canonicalUrl = canonicalUrl,
            title = title,
            snippet = snippet,
            mergedCount = mergedCount,
            sources = sources.toList()
        )
    }

    val size: Int
        get() = synchronized(lock) { entriesByUrl.size }

    /**
     * Canonicalizes and indexes [entry], merging into an existing record when the canonical URL
     * already exists. Returns `null` if [SearchResultEntry.url] is invalid or non-http(s).
     */
    fun add(entry: SearchResultEntry): CitationEntry? {
        val canonical = canonicalizeUrl(entry.url) ?: return null
        val cleanTitle = entry.title.trim()
        val cleanSnippet = entry.snippet.trim()
        val cleanSource = entry.source.trim()

        return synchronized(lock) {
            val existing = entriesByUrl[canonical]
            if (existing != null) {
                existing.title = pickBetterText(existing.title, cleanTitle, canonical)
                existing.snippet = pickBetterSnippet(existing.snippet, cleanSnippet)
                existing.mergedCount += 1
                if (cleanSource.isNotEmpty()) existing.sources.add(cleanSource)
                existing.snapshot()
            } else {
                val sources = LinkedHashSet<String>()
                if (cleanSource.isNotEmpty()) sources.add(cleanSource)
                val created = MutableEntry(
                    number = entriesByUrl.size + 1,
                    canonicalUrl = canonical,
                    title = cleanTitle,
                    snippet = cleanSnippet,
                    mergedCount = 1,
                    sources = sources
                )
                entriesByUrl[canonical] = created
                created.snapshot()
            }
        }
    }

    fun addAll(entries: Iterable<SearchResultEntry>): List<CitationEntry> {
        val added = ArrayList<CitationEntry>()
        for (entry in entries) {
            add(entry)?.let(added::add)
        }
        return added
    }

    /** Returns all indexed citations ordered by stable 1-based citation number. */
    fun entries(): List<CitationEntry> = synchronized(lock) {
        entriesByUrl.values.map { it.snapshot() }
    }

    /** Resolves the stable 1-based citation number for any equivalent raw URL, or `null`. */
    fun numberFor(rawUrl: String?): Int? {
        val canonical = canonicalizeUrl(rawUrl) ?: return null
        return synchronized(lock) { entriesByUrl[canonical]?.number }
    }

    /** Formats a concise Markdown reference list using stable `[n]` labels. */
    fun formatMarkdown(includeSnippets: Boolean = false, maxSnippetChars: Int = DEFAULT_MAX_SNIPPET_CHARS): String {
        val snapshot = entries()
        if (snapshot.isEmpty()) return ""
        return snapshot.joinToString("\n") { entry ->
            val cleanTitle = collapseWhitespace(entry.title)
            val link = if (cleanTitle.isEmpty()) {
                entry.canonicalUrl
            } else {
                "[${escapeMarkdownLabel(cleanTitle)}](${entry.canonicalUrl})"
            }
            val base = "[${entry.number}] $link"
            if (includeSnippets && entry.snippet.isNotBlank() && maxSnippetChars > 0) {
                val compactSnippet = collapseWhitespace(entry.snippet)
                val truncated = if (compactSnippet.length > maxSnippetChars) {
                    compactSnippet.take(maxSnippetChars - 1).trimEnd() + "…"
                } else {
                    compactSnippet
                }
                "$base — $truncated"
            } else {
                base
            }
        }
    }

    companion object {
        const val MAX_URL_LENGTH = 2048
        const val DEFAULT_MAX_SNIPPET_CHARS = 160

        private val WHITESPACE_REGEX = Regex("\\s+")
        private val EXACT_TRACKING_PARAMS = setOf(
            "fbclid",
            "gclid",
            "yclid",
            "mc_cid",
            "mc_eid",
            "ref"
        )

        fun fromEntries(entries: Iterable<SearchResultEntry>): CitationIndex =
            CitationIndex().apply { addAll(entries) }

        /**
         * Canonicalizes an `http://` or `https://` URL:
         * - Lowercases scheme and host, strips a single trailing dot from host
         * - Strips default ports (`:80` for http, `:443` for https)
         * - Normalizes empty path to `/`
         * - Strips fragment `#...`
         * - Strips tracking query params (`utm_*`, `fbclid`, `gclid`, `yclid`, `mc_cid`, `mc_eid`, `ref`)
         * - Sorts remaining query params deterministically
         * Returns `null` for malformed, non-http(s), oversized, or userinfo-bearing URLs.
         */
        fun canonicalizeUrl(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
            if (trimmed.any { it.code <= 0x20 || it.code == 0x7F || it == '\\' }) return null

            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "http" && scheme != "https") return null
            if (uri.rawUserInfo != null) return null

            val rawAuthority = uri.rawAuthority ?: return null
            if (rawAuthority.isEmpty() || '@' in rawAuthority) return null
            val port = extractValidatedPort(rawAuthority) ?: return null

            val rawHost = uri.host ?: return null
            if (rawHost.isBlank()) return null
            val normalizedHost = normalizeHost(rawHost) ?: return null
            val isDefaultPort = port == -1 ||
                (scheme == "http" && port == 80) ||
                (scheme == "https" && port == 443)
            val authority = if (isDefaultPort) normalizedHost else "$normalizedHost:$port"

            val path = uri.rawPath.orEmpty().ifEmpty { "/" }
            val canonicalQuery = canonicalizeQuery(uri.rawQuery)

            return buildString {
                append(scheme)
                append("://")
                append(authority)
                append(path)
                if (canonicalQuery.isNotEmpty()) {
                    append('?')
                    append(canonicalQuery)
                }
            }
        }

        /** Returns `-1` when no port is specified, or `null` when port syntax/range is invalid. */
        private fun extractValidatedPort(rawAuthority: String): Int? {
            val remainder = if (rawAuthority.startsWith('[')) {
                val close = rawAuthority.indexOf(']')
                if (close <= 1) return null
                rawAuthority.substring(close + 1)
            } else {
                val colon = rawAuthority.indexOf(':')
                if (colon < 0) return -1
                if (rawAuthority.indexOf(':', colon + 1) >= 0) return null
                rawAuthority.substring(colon)
            }
            if (remainder.isEmpty()) return -1
            if (!remainder.startsWith(':')) return null
            val portStr = remainder.substring(1)
            if (portStr.isEmpty() || portStr.length > 5 || portStr.any { it !in '0'..'9' }) return null
            val port = portStr.toIntOrNull() ?: return null
            return if (port in 1..65535) port else null
        }

        private fun normalizeHost(rawHost: String): String? {
            val bare = rawHost.lowercase(Locale.ROOT)
            if (bare.startsWith('[')) {
                return if (bare.endsWith(']')) bare else null
            }
            if (':' in bare) return "[$bare]"
            if (bare.endsWith("..")) return null
            val stripped = bare.removeSuffix(".")
            return stripped.ifEmpty { null }
        }

        private data class QueryParam(
            val sortKey: String,
            val rawKey: String,
            val rawValue: String?
        )

        private fun canonicalizeQuery(rawQuery: String?): String {
            if (rawQuery.isNullOrEmpty()) return ""
            val kept = ArrayList<QueryParam>()
            for (part in rawQuery.split('&')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                val rawKey = if (eq >= 0) part.substring(0, eq) else part
                val rawValue = if (eq >= 0) part.substring(eq + 1) else null
                if (rawKey.isEmpty()) continue
                val decodedKeyLower = decodeKeyLower(rawKey)
                if (isTrackingParam(decodedKeyLower)) continue
                kept.add(QueryParam(decodedKeyLower, rawKey, rawValue))
            }
            if (kept.isEmpty()) return ""
            kept.sortWith(
                compareBy<QueryParam>({ it.sortKey }, { it.rawKey }, { it.rawValue.orEmpty() })
            )
            return kept.joinToString("&") { param ->
                if (param.rawValue != null) "${param.rawKey}=${param.rawValue}" else param.rawKey
            }
        }

        private fun decodeKeyLower(rawKey: String): String {
            val safe = rawKey.replace("+", "%2B")
            val decoded = runCatching { URLDecoder.decode(safe, "UTF-8") }.getOrDefault(rawKey)
            return decoded.lowercase(Locale.ROOT)
        }

        private fun isTrackingParam(lowerKey: String): Boolean =
            lowerKey.startsWith("utm_") || lowerKey in EXACT_TRACKING_PARAMS

        private fun pickBetterText(existing: String, candidate: String, canonicalUrl: String): String {
            if (candidate.isEmpty()) return existing
            if (existing.isEmpty()) return candidate
            val existingIsUrl = existing == canonicalUrl
            val candidateIsUrl = candidate == canonicalUrl
            if (existingIsUrl && !candidateIsUrl) return candidate
            if (!existingIsUrl && candidateIsUrl) return existing
            return if (candidate.length > existing.length) candidate else existing
        }

        private fun pickBetterSnippet(existing: String, candidate: String): String {
            if (candidate.isEmpty()) return existing
            if (existing.isEmpty()) return candidate
            return if (candidate.length > existing.length) candidate else existing
        }

        private fun collapseWhitespace(text: String): String =
            text.trim().replace(WHITESPACE_REGEX, " ")

        private fun escapeMarkdownLabel(text: String): String =
            text.replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")
    }
}
