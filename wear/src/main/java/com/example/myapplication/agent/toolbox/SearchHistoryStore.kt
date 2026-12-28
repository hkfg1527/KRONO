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

/** Recorded search history item managed by [SearchHistoryStore]. */
data class SearchHistoryEntry(
    val id: String,
    val query: String,
    val normalizedQuery: String,
    val hitCount: Int,
    val createdAtMs: Long,
    val lastUsedAtMs: Long,
    val pinned: Boolean = false
)

/**
 * Bounded, privacy-aware, file-backed search history store.
 *
 * - When `optOut` is enabled, [record] is a strict no-op returning `null` without writing disk.
 * - Deduplicates normalized queries, increments `hitCount`, and updates `lastUsedAtMs`.
 * - Enforces [maxEntries] (default [MAX_ENTRIES]) via LRU eviction of unpinned entries; pinned
 *   entries are protected from eviction up to the cap.
 * - Writes atomically with temp file + fsync + move and verifies integrity via SHA-256 header.
 * - Pure JVM format using [ConsoleJson] (zero Android dependency).
 */
class SearchHistoryStore(
    private val file: File,
    private val initialOptOut: Boolean = false,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val maxEntries: Int = MAX_ENTRIES
) {
    private val lock = Any()

    private data class StoreState(
        val optOut: Boolean,
        val entries: MutableList<SearchHistoryEntry>
    )

    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1" }
    }

    /** Returns the persisted opt-out flag (or [initialOptOut] if no store file exists yet). */
    fun isOptedOut(): Boolean = synchronized(lock) { loadLocked().optOut }

    /** Updates and persists the opt-out flag. Existing entries are preserved until cleared. */
    fun setOptOut(optOut: Boolean) = synchronized(lock) {
        val state = loadLocked()
        if (state.optOut == optOut && file.absoluteFile.exists() && file.absoluteFile.length() > 0L) {
            return@synchronized
        }
        writeAtomicLocked(encode(StoreState(optOut = optOut, entries = state.entries)))
    }

    /**
     * Records [rawQuery] when not opted out. Returns `null` without touching disk if opted out,
     * if the query is blank, or if all [maxEntries] slots are pinned and [rawQuery] is new.
     */
    fun record(rawQuery: String): SearchHistoryEntry? = synchronized(lock) {
        val state = loadLocked()
        if (state.optOut) return@synchronized null

        val cleaned = ReadingClippingsStore.truncateCleanly(
            ReadingClippingsStore.scrubSecrets(rawQuery.trim().replace(WHITESPACE_REGEX, " ")),
            MAX_QUERY_CHARS
        )
        if (cleaned.isEmpty()) return@synchronized null
        val normalized = normalizeQuery(cleaned)
        val now = clock()

        val existingIndex = state.entries.indexOfFirst { it.normalizedQuery == normalized }
        val updated = if (existingIndex >= 0) {
            val existing = state.entries.removeAt(existingIndex)
            existing.copy(
                query = cleaned,
                hitCount = existing.hitCount + 1,
                lastUsedAtMs = now
            )
        } else {
            if (state.entries.size >= maxEntries) {
                val victimIndex = findOldestUnpinnedIndex(state.entries) ?: return@synchronized null
                state.entries.removeAt(victimIndex)
            }
            SearchHistoryEntry(
                id = idGenerator(),
                query = cleaned,
                normalizedQuery = normalized,
                hitCount = 1,
                createdAtMs = now,
                lastUsedAtMs = now,
                pinned = false
            )
        }
        state.entries.add(updated)
        while (state.entries.size > maxEntries) {
            val victimIndex = findOldestUnpinnedIndex(state.entries) ?: break
            state.entries.removeAt(victimIndex)
        }
        writeAtomicLocked(encode(state))
        updated
    }

    /** Pins or unpins an entry by [id]. Returns the updated entry, or `null` if not found. */
    fun pin(id: String, pinned: Boolean): SearchHistoryEntry? = synchronized(lock) {
        val state = loadLocked()
        val index = state.entries.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized null
        val updated = state.entries[index].copy(pinned = pinned)
        state.entries[index] = updated
        writeAtomicLocked(encode(state))
        updated
    }

    /**
     * Lists entries matching optional [queryFilter] (case-insensitive substring match).
     * Pinned entries appear first, each group ordered by `lastUsedAtMs` descending.
     */
    fun list(queryFilter: String? = null): List<SearchHistoryEntry> = synchronized(lock) {
        val needle = queryFilter?.trim()?.lowercase(Locale.ROOT).orEmpty()
        loadLocked().entries
            .withIndex()
            .filter { (_, entry) ->
                needle.isEmpty() ||
                    entry.normalizedQuery.contains(needle) ||
                    entry.query.lowercase(Locale.ROOT).contains(needle)
            }
            .sortedWith(
                compareByDescending<IndexedValue<SearchHistoryEntry>> { it.value.pinned }
                    .thenByDescending { it.value.lastUsedAtMs }
                    .thenByDescending { it.index }
            )
            .map { it.value }
    }

    /** Removes the entry with [id]. Returns `true` if removed. */
    fun remove(id: String): Boolean = synchronized(lock) {
        val state = loadLocked()
        val removed = state.entries.removeAll { it.id == id }
        if (removed) {
            writeAtomicLocked(encode(state))
        }
        removed
    }

    /** Clears history entries (preserving pinned entries when [keepPinned] is `true`) and retains `optOut`. */
    fun clear(keepPinned: Boolean = false) = synchronized(lock) {
        val state = loadLocked()
        val kept = if (keepPinned) {
            state.entries.filterTo(ArrayList()) { it.pinned }
        } else {
            ArrayList()
        }
        writeAtomicLocked(encode(StoreState(optOut = state.optOut, entries = kept)))
    }

    private fun findOldestUnpinnedIndex(entries: List<SearchHistoryEntry>): Int? {
        var victimIndex = -1
        for (i in entries.indices) {
            val candidate = entries[i]
            if (candidate.pinned) continue
            if (victimIndex < 0 || candidate.lastUsedAtMs < entries[victimIndex].lastUsedAtMs) {
                victimIndex = i
            }
        }
        return victimIndex.takeIf { it >= 0 }
    }

    private fun loadLocked(): StoreState {
        val target = file.absoluteFile
        if (!target.exists() || target.length() == 0L) {
            return StoreState(optOut = initialOptOut, entries = ArrayList())
        }
        if (target.length() > MAX_FILE_BYTES.toLong()) {
            throw IllegalStateException("Search history store exceeds maximum allowed size")
        }
        val text = target.readText(Charsets.UTF_8)
        val newline = text.indexOf('\n')
        if (newline <= 0) {
            throw IllegalStateException("Search history store header is missing or corrupted")
        }
        val header = text.substring(0, newline)
        val payload = text.substring(newline + 1)
        if (!header.startsWith(HEADER_PREFIX)) {
            throw IllegalStateException("Unsupported search history store format")
        }
        val expectedDigest = ReadingClippingsStore.decodeSha256Hex(header.removePrefix(HEADER_PREFIX))
            ?: throw IllegalStateException("Search history store checksum is invalid")
        val actualDigest = ReadingClippingsStore.sha256Bytes(payload.toByteArray(Charsets.UTF_8))
        if (!MessageDigest.isEqual(expectedDigest, actualDigest)) {
            throw IllegalStateException("Search history store checksum mismatch")
        }

        val root = ConsoleJson.parseObject(payload)
            ?: throw IllegalStateException("Search history store JSON payload is corrupted")
        val optOut = root["optOut"] as? Boolean ?: false
        val items = root["entries"] as? List<*>
            ?: throw IllegalStateException("Search history store missing entries array")
        val parsed = ArrayList<SearchHistoryEntry>(items.size)
        for (raw in items) {
            val map = raw as? Map<*, *>
                ?: throw IllegalStateException("Search history entry is not an object")
            parsed.add(parseEntry(map))
        }
        return StoreState(optOut = optOut, entries = parsed)
    }

    private fun parseEntry(map: Map<*, *>): SearchHistoryEntry {
        val id = map["id"] as? String ?: throw IllegalStateException("History entry missing id")
        val query = map["query"] as? String ?: throw IllegalStateException("History entry missing query")
        val normalizedQuery = map["normalizedQuery"] as? String ?: normalizeQuery(query)
        val hitCount = parseIntField(map["hitCount"], "hitCount")
        val createdAtMs = parseLongField(map["createdAtMs"], "createdAtMs")
        val lastUsedAtMs = parseLongField(map["lastUsedAtMs"], "lastUsedAtMs")
        val pinned = map["pinned"] as? Boolean ?: false
        return SearchHistoryEntry(
            id = id,
            query = query,
            normalizedQuery = normalizedQuery,
            hitCount = hitCount,
            createdAtMs = createdAtMs,
            lastUsedAtMs = lastUsedAtMs,
            pinned = pinned
        )
    }

    private fun encode(state: StoreState): ByteArray {
        val items = state.entries.map { entry ->
            linkedMapOf(
                "id" to entry.id,
                "query" to entry.query,
                "normalizedQuery" to entry.normalizedQuery,
                "hitCount" to entry.hitCount,
                "createdAtMs" to entry.createdAtMs.toString(),
                "lastUsedAtMs" to entry.lastUsedAtMs.toString(),
                "pinned" to entry.pinned
            )
        }
        val payload = ConsoleJson.write(
            linkedMapOf(
                "optOut" to state.optOut,
                "entries" to items
            )
        )
        val digestHex = ReadingClippingsStore.sha256Hex(payload.toByteArray(Charsets.UTF_8))
        return "$HEADER_PREFIX$digestHex\n$payload".toByteArray(Charsets.UTF_8)
    }

    private fun writeAtomicLocked(bytes: ByteArray) {
        val target = file.absoluteFile
        val parent = target.parentFile ?: File(".")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("Cannot create search history directory: $parent")
        }
        val tmp = File.createTempFile(".search-history.", ".tmp", parent)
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
        const val MAX_ENTRIES = 50
        const val MAX_QUERY_CHARS = 240
        private const val MAX_FILE_BYTES = 256 * 1024
        private const val HEADER_PREFIX = "krono-search-history-v1:"
        private val WHITESPACE_REGEX = Regex("\\s+")

        fun normalizeQuery(raw: String): String =
            raw.trim().replace(WHITESPACE_REGEX, " ").lowercase(Locale.ROOT)

        private fun parseIntField(raw: Any?, field: String): Int = when (raw) {
            is Int -> raw
            is Long -> raw.toInt()
            is Double -> if (raw.isFinite()) raw.toInt() else throw IllegalStateException("Invalid $field value")
            is String -> raw.toIntOrNull() ?: throw IllegalStateException("Invalid $field value")
            else -> throw IllegalStateException("Missing $field value")
        }

        private fun parseLongField(raw: Any?, field: String): Long = when (raw) {
            is String -> raw.toLongOrNull() ?: throw IllegalStateException("Invalid $field value")
            is Int -> raw.toLong()
            is Long -> raw
            is Double -> if (raw.isFinite()) raw.toLong() else throw IllegalStateException("Invalid $field value")
            else -> throw IllegalStateException("Missing $field value")
        }
    }
}
