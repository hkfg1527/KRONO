package com.example.myapplication.agent.toolbox

import com.example.myapplication.agent.remote.ConsoleJson
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/** Offline reading clipping stored by [ReadingClippingsStore]. */
data class ReadingClipping(
    val id: String,
    val canonicalUrl: String,
    val title: String,
    val excerpt: String,
    val tags: List<String>,
    val savedAtMs: Long,
    val lastOpenedAtMs: Long
)

/**
 * Bounded offline reading clippings store backed by a single checksummed file.
 *
 * - Scrubs obvious secrets (Bearer tokens, `sk-...`, `api_key=...`, etc.) before truncation and disk write.
 * - Deduplicates by canonical URL (via [CitationIndex.canonicalizeUrl]).
 * - Enforces [maxEntries] (default [MAX_ENTRIES]) and [maxTotalBytes] (default [MAX_TOTAL_BYTES])
 *   via LRU eviction based on `lastOpenedAtMs` and recency order.
 * - Writes atomically using temp file + fsync + move.
 * - Pure JVM format using [ConsoleJson] and SHA-256 integrity envelope (zero Android dependency).
 */
class ReadingClippingsStore(
    private val file: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxTotalBytes: Int = MAX_TOTAL_BYTES
) {
    private val lock = Any()

    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1" }
        require(maxTotalBytes >= 128) { "maxTotalBytes must be >= 128" }
    }

    /**
     * Saves a clipping, deduplicating by canonical URL.
     * Existing entries keep their `id` and `savedAtMs`, update `excerpt`/`tags`, keep the prior
     * `title` if the incoming title is blank, and refresh `lastOpenedAtMs`.
     */
    fun save(
        url: String,
        title: String,
        excerpt: String,
        tags: List<String> = emptyList()
    ): ReadingClipping {
        val canonicalRaw = CitationIndex.canonicalizeUrl(url)
            ?: throw IllegalArgumentException("Invalid or non-http(s) URL: $url")
        val canonicalUrl = scrubSecrets(canonicalRaw)
        require(canonicalUrl.length <= MAX_URL_CHARS) { "Canonical URL exceeds $MAX_URL_CHARS characters" }

        val cleanTitle = truncateCleanly(scrubSecrets(title.trim()), MAX_TITLE_CHARS)
        val cleanExcerpt = truncateCleanly(scrubSecrets(excerpt.trim()), MAX_EXCERPT_CHARS)
        val cleanTags = normalizeTags(tags)
        val now = clock()

        return synchronized(lock) {
            val entries = loadLocked().toMutableList()
            val existingIndex = entries.indexOfFirst { it.canonicalUrl == canonicalUrl }
            val record = if (existingIndex >= 0) {
                val existing = entries.removeAt(existingIndex)
                existing.copy(
                    title = cleanTitle.ifEmpty { existing.title },
                    excerpt = cleanExcerpt,
                    tags = cleanTags,
                    lastOpenedAtMs = now
                )
            } else {
                ReadingClipping(
                    id = idGenerator(),
                    canonicalUrl = canonicalUrl,
                    title = cleanTitle,
                    excerpt = cleanExcerpt,
                    tags = cleanTags,
                    savedAtMs = now,
                    lastOpenedAtMs = now
                )
            }
            entries.add(record)
            val encoded = evictToBudgetAndEncode(entries)
            writeAtomicLocked(encoded)
            record
        }
    }

    /**
     * Fetches a clipping by [id]. When found, refreshes `lastOpenedAtMs` and moves it to the MRU
     * position for LRU eviction.
     */
    fun get(id: String): ReadingClipping? = synchronized(lock) {
        val entries = loadLocked().toMutableList()
        val index = entries.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized null
        val existing = entries.removeAt(index)
        val now = clock()
        val updated = existing.copy(lastOpenedAtMs = maxOf(existing.lastOpenedAtMs, now))
        entries.add(updated)
        if (updated.lastOpenedAtMs != existing.lastOpenedAtMs || index != entries.lastIndex) {
            val encoded = evictToBudgetAndEncode(entries)
            writeAtomicLocked(encoded)
        }
        updated
    }

    /** Lists up to [limit] clippings ordered most-recently-opened first. */
    fun list(limit: Int = maxEntries): List<ReadingClipping> = synchronized(lock) {
        if (limit <= 0) return@synchronized emptyList()
        sortMostRecentFirst(loadLocked()).take(limit)
    }

    /** Filters clippings by case-insensitive [query] and/or exact normalized [tag]. */
    fun search(
        query: String? = null,
        tag: String? = null,
        limit: Int = maxEntries
    ): List<ReadingClipping> = synchronized(lock) {
        if (limit <= 0) return@synchronized emptyList()
        val needle = query?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val normalizedTag = tag?.trim()?.lowercase(Locale.ROOT).orEmpty()
        sortMostRecentFirst(loadLocked())
            .asSequence()
            .filter { entry ->
                val tagMatches = normalizedTag.isEmpty() || entry.tags.any {
                    it.lowercase(Locale.ROOT) == normalizedTag
                }
                val queryMatches = needle.isEmpty() ||
                    entry.title.lowercase(Locale.ROOT).contains(needle) ||
                    entry.excerpt.lowercase(Locale.ROOT).contains(needle) ||
                    entry.canonicalUrl.lowercase(Locale.ROOT).contains(needle) ||
                    entry.tags.any { it.lowercase(Locale.ROOT).contains(needle) }
                tagMatches && queryMatches
            }
            .take(limit)
            .toList()
    }

    /** Removes the clipping with [id]. Returns `true` if removed. */
    fun remove(id: String): Boolean = synchronized(lock) {
        val entries = loadLocked().toMutableList()
        val removed = entries.removeAll { it.id == id }
        if (removed) {
            writeAtomicLocked(encode(entries))
        }
        removed
    }

    /** Removes all clippings and writes an empty checksummed store. */
    fun clear() = synchronized(lock) {
        writeAtomicLocked(encode(emptyList()))
    }

    private fun sortMostRecentFirst(entries: List<ReadingClipping>): List<ReadingClipping> =
        entries.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<ReadingClipping>> { it.value.lastOpenedAtMs }
                    .thenByDescending { it.index }
            )
            .map { it.value }

    private fun evictToBudgetAndEncode(entries: MutableList<ReadingClipping>): ByteArray {
        while (entries.size > maxEntries) {
            evictOneLru(entries)
        }
        var encoded = encode(entries)
        while (encoded.size > maxTotalBytes && entries.size > 1) {
            evictOneLru(entries)
            encoded = encode(entries)
        }
        check(encoded.size <= maxTotalBytes) {
            "Single clipping exceeds store byte budget ($maxTotalBytes bytes)"
        }
        return encoded
    }

    private fun evictOneLru(entries: MutableList<ReadingClipping>) {
        var victimIndex = 0
        for (i in 1 until entries.size) {
            if (entries[i].lastOpenedAtMs < entries[victimIndex].lastOpenedAtMs) {
                victimIndex = i
            }
        }
        entries.removeAt(victimIndex)
    }

    private fun loadLocked(): List<ReadingClipping> {
        val target = file.absoluteFile
        if (!target.exists() || target.length() == 0L) return emptyList()
        if (target.length() > maxTotalBytes.toLong()) {
            throw IllegalStateException("Clippings store exceeds maximum allowed size")
        }
        val text = target.readText(Charsets.UTF_8)
        val newline = text.indexOf('\n')
        if (newline <= 0) {
            throw IllegalStateException("Clippings store header is missing or corrupted")
        }
        val header = text.substring(0, newline)
        val payload = text.substring(newline + 1)
        if (!header.startsWith(HEADER_PREFIX)) {
            throw IllegalStateException("Unsupported clippings store format")
        }
        val expectedHex = header.removePrefix(HEADER_PREFIX)
        val expectedDigest = decodeSha256Hex(expectedHex)
            ?: throw IllegalStateException("Clippings store checksum is invalid")
        val actualDigest = sha256Bytes(payload.toByteArray(Charsets.UTF_8))
        if (!MessageDigest.isEqual(expectedDigest, actualDigest)) {
            throw IllegalStateException("Clippings store checksum mismatch")
        }

        val root = ConsoleJson.parseObject(payload)
            ?: throw IllegalStateException("Clippings store JSON payload is corrupted")
        val items = root["items"] as? List<*>
            ?: throw IllegalStateException("Clippings store missing items array")
        val parsed = ArrayList<ReadingClipping>(items.size)
        for (raw in items) {
            val map = raw as? Map<*, *>
                ?: throw IllegalStateException("Clippings store entry is not an object")
            parsed.add(parseEntry(map))
        }
        return parsed
    }

    private fun parseEntry(map: Map<*, *>): ReadingClipping {
        val id = map["id"] as? String ?: throw IllegalStateException("Clipping missing id")
        val url = map["canonicalUrl"] as? String ?: throw IllegalStateException("Clipping missing canonicalUrl")
        val title = map["title"] as? String ?: ""
        val excerpt = map["excerpt"] as? String ?: ""
        val rawTags = map["tags"] as? List<*> ?: emptyList<Any?>()
        val tags = rawTags.map {
            it as? String ?: throw IllegalStateException("Clipping tag is not a string")
        }
        val savedAtMs = parseLongField(map["savedAtMs"], "savedAtMs")
        val lastOpenedAtMs = parseLongField(map["lastOpenedAtMs"], "lastOpenedAtMs")
        return ReadingClipping(
            id = id,
            canonicalUrl = url,
            title = title,
            excerpt = excerpt,
            tags = tags,
            savedAtMs = savedAtMs,
            lastOpenedAtMs = lastOpenedAtMs
        )
    }

    private fun encode(entries: List<ReadingClipping>): ByteArray {
        val items = entries.map { entry ->
            linkedMapOf(
                "id" to entry.id,
                "canonicalUrl" to entry.canonicalUrl,
                "title" to entry.title,
                "excerpt" to entry.excerpt,
                "tags" to entry.tags,
                "savedAtMs" to entry.savedAtMs.toString(),
                "lastOpenedAtMs" to entry.lastOpenedAtMs.toString()
            )
        }
        val payload = ConsoleJson.write(linkedMapOf("items" to items))
        val digestHex = sha256Hex(payload.toByteArray(Charsets.UTF_8))
        return "$HEADER_PREFIX$digestHex\n$payload".toByteArray(Charsets.UTF_8)
    }

    private fun writeAtomicLocked(bytes: ByteArray) {
        val target = file.absoluteFile
        val parent = target.parentFile ?: File(".")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("Cannot create clippings store directory: $parent")
        }
        val tmp = File.createTempFile(".clippings.", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        const val MAX_ENTRIES = 64
        const val MAX_TOTAL_BYTES = 128 * 1024
        const val MAX_TITLE_CHARS = 160
        const val MAX_EXCERPT_CHARS = 2400
        const val MAX_TAGS = 8
        const val MAX_TAG_CHARS = 32
        const val MAX_URL_CHARS = 2048

        private const val HEADER_PREFIX = "krono-clippings-v1:"
        private const val REDACTED = "[REDACTED]"
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        private val BEARER_REGEX = Regex("""(?i)(?<![A-Za-z0-9])(bearer\s+)([^\s"',;&)}\]]+)""")
        private val SK_TOKEN_REGEX = Regex("""(?<![A-Za-z0-9])sk-[A-Za-z0-9_-]{6,}(?![A-Za-z0-9_-])""")
        private val SECRET_KV_REGEX = Regex(
            """(?i)(?<![A-Za-z0-9])(api[_-]?key|access[_-]?token|secret[_-]?key|client[_-]?secret|password|passwd|pwd)(["']?\s*[:=]\s*)("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|\[REDACTED\]|[^\s"',;&)}\]]+)"""
        )

        /** Redacts obvious API keys, Bearer tokens, and `sk-...` credentials idempotently. */
        fun scrubSecrets(text: String): String {
            if (text.isEmpty()) return text
            var result = BEARER_REGEX.replace(text) { match ->
                if (match.groupValues[2] == REDACTED) match.value else "${match.groupValues[1]}$REDACTED"
            }
            result = SK_TOKEN_REGEX.replace(result, REDACTED)
            result = SECRET_KV_REGEX.replace(result) { match ->
                val value = match.groupValues[3]
                val quote = value.firstOrNull()?.takeIf { it == '\'' || it == '"' }
                    ?.takeIf { value.lastOrNull() == it }
                val unwrappedValue = if (quote == null) value else value.substring(1, value.length - 1)
                if (unwrappedValue == REDACTED) {
                    match.value
                } else {
                    val replacement = if (quote == null) REDACTED else "$quote$REDACTED$quote"
                    "${match.groupValues[1]}${match.groupValues[2]}$replacement"
                }
            }
            return result
        }

        internal fun truncateCleanly(text: String, maxChars: Int): String {
            if (maxChars <= 0) return ""
            if (text.length <= maxChars) return text
            val end = if (text[maxChars - 1].isHighSurrogate()) maxChars - 1 else maxChars
            return text.substring(0, end)
        }

        private fun normalizeTags(rawTags: List<String>): List<String> {
            val out = LinkedHashSet<String>()
            for (raw in rawTags) {
                if (out.size >= MAX_TAGS) break
                val lowered = raw.trim().lowercase(Locale.ROOT)
                if (lowered.isEmpty()) continue
                val scrubbed = scrubSecrets(lowered)
                val truncated = truncateCleanly(scrubbed, MAX_TAG_CHARS).trim()
                if (truncated.isNotEmpty()) out.add(truncated)
            }
            return out.toList()
        }

        private fun parseLongField(raw: Any?, field: String): Long = when (raw) {
            is String -> raw.toLongOrNull() ?: throw IllegalStateException("Invalid $field value")
            is Int -> raw.toLong()
            is Long -> raw
            is Double -> if (raw.isFinite()) raw.toLong() else throw IllegalStateException("Invalid $field value")
            else -> throw IllegalStateException("Missing $field value")
        }

        internal fun sha256Bytes(bytes: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(bytes)

        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = sha256Bytes(bytes)
            val chars = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                chars[i * 2] = HEX_CHARS[v ushr 4]
                chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(chars)
        }

        internal fun decodeSha256Hex(hex: String): ByteArray? {
            if (hex.length != 64) return null
            val out = ByteArray(32)
            for (i in 0 until 32) {
                val hi = hexDigit(hex[i * 2])
                val lo = hexDigit(hex[i * 2 + 1])
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        private fun hexDigit(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch - '0'
            in 'a'..'f' -> ch - 'a' + 10
            in 'A'..'F' -> ch - 'A' + 10
            else -> -1
        }
    }
}
