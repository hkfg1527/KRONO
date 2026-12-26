package com.example.myapplication.agent.runtime

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

/**
 * Normalized failure catalog row.
 *
 * [remediationHint] is populated only after explicit user approval ([approvedByUser] == true).
 * Entries never automatically modify production prompts.
 */
data class FailureExperienceEntry(
    val signatureKey: String,
    val toolName: String,
    val errorCode: String,
    val occurrenceCount: Int,
    val firstSeenAtMs: Long,
    val lastSeenAtMs: Long,
    val sampleReason: String,
    val remediationHint: String? = null,
    val approvedByUser: Boolean = false,
) {
    /** Read-only guard marker: hints from this store are never injected automatically. */
    val autoAppliesToPrompt: Boolean = false

    init {
        require(signatureKey.isNotBlank() && signatureKey.length <= FailureExperienceStore.MAX_KEY_CHARS) {
            "signatureKey must be bounded"
        }
        require(toolName.isNotBlank() && toolName.length <= FailureExperienceStore.MAX_NAME_CHARS) {
            "toolName must be bounded"
        }
        require(errorCode.isNotBlank() && errorCode.length <= FailureExperienceStore.MAX_NAME_CHARS) {
            "errorCode must be bounded"
        }
        require(occurrenceCount > 0) { "occurrenceCount must be positive" }
        require(firstSeenAtMs >= 0L && lastSeenAtMs >= firstSeenAtMs) { "timestamps must be non-negative and ordered" }
        require(sampleReason.length <= FailureExperienceStore.MAX_SAMPLE_REASON_CHARS) {
            "sampleReason exceeds ${FailureExperienceStore.MAX_SAMPLE_REASON_CHARS} chars"
        }
        require(approvedByUser || remediationHint == null) {
            "remediationHint requires approvedByUser = true"
        }
        require(remediationHint == null || remediationHint.length <= FailureExperienceStore.MAX_HINT_CHARS) {
            "remediationHint exceeds ${FailureExperienceStore.MAX_HINT_CHARS} chars"
        }
    }
}

/**
 * Bounded, file-backed failure signature catalog (#69).
 *
 * Uses pure-Kotlin escaped JSON Lines (no Android `org.json` dependency) with exact `Long`
 * precision, file/process locking, and atomic temp-plus-rename persistence.
 */
class FailureExperienceStore(
    private val file: File,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lockFile = File(file.parentFile ?: File("."), file.name + ".lock")
    private val tempFile = File(file.parentFile ?: File("."), file.name + ".tmp")

    /** Record or increment a normalized failure signature with scrubbed, bounded reason text. */
    fun recordFailure(
        toolName: String,
        errorCode: String,
        reason: String = "",
        timestampMs: Long = clockMs(),
    ): Result<FailureExperienceEntry> = runCatching {
        val normTool = normalizeIdentifier(toolName, "toolName")
        val normError = normalizeIdentifier(errorCode, "errorCode")
        val safeTime = timestampMs.coerceAtLeast(0L)
        val scrubbedReason = TraceReplayDiff.redactSecrets(reason, MAX_SAMPLE_REASON_CHARS).text
        val signatureKey = computeSignatureKey(normTool, normError, scrubbedReason)

        locked {
            val rows = readRows().toMutableMap()
            val existing = rows[signatureKey]
            val updated = if (existing != null) {
                val nextCount = if (existing.occurrenceCount == Int.MAX_VALUE) {
                    Int.MAX_VALUE
                } else {
                    existing.occurrenceCount + 1
                }
                existing.copy(
                    occurrenceCount = nextCount,
                    firstSeenAtMs = minOf(existing.firstSeenAtMs, safeTime),
                    lastSeenAtMs = maxOf(existing.lastSeenAtMs, safeTime),
                    sampleReason = if (scrubbedReason.isNotEmpty()) scrubbedReason else existing.sampleReason,
                )
            } else {
                if (rows.size >= MAX_ENTRIES) {
                    val evictCandidate = rows.values
                        .asSequence()
                        .filter { !it.approvedByUser }
                        .minWithOrNull(
                            compareBy<FailureExperienceEntry> { it.lastSeenAtMs }
                                .thenBy { it.occurrenceCount }
                                .thenBy { it.signatureKey },
                        )
                        ?: throw IllegalStateException("failure experience catalog capacity reached with approved entries")
                    rows.remove(evictCandidate.signatureKey)
                }
                FailureExperienceEntry(
                    signatureKey = signatureKey,
                    toolName = normTool,
                    errorCode = normError,
                    occurrenceCount = 1,
                    firstSeenAtMs = safeTime,
                    lastSeenAtMs = safeTime,
                    sampleReason = scrubbedReason,
                    remediationHint = null,
                    approvedByUser = false,
                )
            }
            rows[signatureKey] = updated
            atomicWrite(encode(rows.values))
            updated
        }
    }

    /** Attach a user-approved remediation hint to an existing signature. */
    fun approveHint(signatureKey: String, hint: String): Result<FailureExperienceEntry> = runCatching {
        require(signatureKey.isNotBlank() && signatureKey.length <= MAX_KEY_CHARS) {
            "signatureKey must be bounded"
        }
        val cleanHint = TraceReplayDiff.redactSecrets(hint, MAX_HINT_CHARS).text.trim()
        require(cleanHint.isNotEmpty()) { "approved hint must not be blank" }
        locked {
            val rows = readRows().toMutableMap()
            val existing = rows[signatureKey]
                ?: throw NoSuchElementException("unknown failure signature: $signatureKey")
            val updated = existing.copy(
                remediationHint = cleanHint,
                approvedByUser = true,
            )
            rows[signatureKey] = updated
            atomicWrite(encode(rows.values))
            updated
        }
    }

    /** Clear a remediation hint and mark [FailureExperienceEntry.approvedByUser] back to false. */
    fun revokeHint(signatureKey: String): Result<Boolean> = runCatching {
        require(signatureKey.isNotBlank() && signatureKey.length <= MAX_KEY_CHARS) {
            "signatureKey must be bounded"
        }
        locked {
            val rows = readRows().toMutableMap()
            val existing = rows[signatureKey] ?: return@locked false
            rows[signatureKey] = existing.copy(remediationHint = null, approvedByUser = false)
            atomicWrite(encode(rows.values))
            true
        }
    }

    /** Return all entries matching normalized [toolName] and [errorCode], ordered by frequency. */
    fun lookup(toolName: String, errorCode: String): List<FailureExperienceEntry> {
        val normTool = normalizeIdentifier(toolName, "toolName")
        val normError = normalizeIdentifier(errorCode, "errorCode")
        return locked {
            readRows().values
                .filter { it.toolName == normTool && it.errorCode == normError }
                .sortedWith(FREQUENCY_ORDER)
        }
    }

    /** Return a single entry by exact [signatureKey], or null when absent. */
    fun findByKey(signatureKey: String): FailureExperienceEntry? {
        require(signatureKey.isNotBlank() && signatureKey.length <= MAX_KEY_CHARS) {
            "signatureKey must be bounded"
        }
        return locked { readRows()[signatureKey] }
    }

    /** Return up to [limit] most frequent entries (breaking ties by most recent, then key). */
    fun topFailures(limit: Int): List<FailureExperienceEntry> {
        require(limit >= 0) { "limit must be non-negative" }
        if (limit == 0) return emptyList()
        return locked {
            readRows().values.sortedWith(FREQUENCY_ORDER).take(limit)
        }
    }

    /** Return only explicitly user-approved hints for [toolName]. Read-only; never auto-applied. */
    fun approvedHintsFor(toolName: String): List<FailureExperienceEntry> {
        val normTool = normalizeIdentifier(toolName, "toolName")
        return locked {
            readRows().values
                .filter { it.toolName == normTool && it.approvedByUser && it.remediationHint != null }
                .sortedWith(FREQUENCY_ORDER)
        }
    }

    /** Remove one signature entry by key; returns true if removed. */
    fun remove(signatureKey: String): Result<Boolean> = runCatching {
        require(signatureKey.isNotBlank() && signatureKey.length <= MAX_KEY_CHARS) {
            "signatureKey must be bounded"
        }
        locked {
            val rows = readRows().toMutableMap()
            val removed = rows.remove(signatureKey) != null
            if (removed) atomicWrite(encode(rows.values))
            removed
        }
    }

    /** Remove all catalog entries atomically. */
    fun clear(): Result<Unit> = runCatching {
        locked {
            atomicWrite(encode(emptyList()))
        }
    }

    fun size(): Int = locked { readRows().size }

    private fun readRows(): Map<String, FailureExperienceEntry> {
        if (!file.isFile) return emptyMap()
        if (file.length() > MAX_FILE_BYTES) {
            throw IllegalStateException("failure experience catalog too large")
        }
        val text = String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)
        if (text.isEmpty()) return emptyMap()
        if (!text.endsWith('\n')) {
            throw IllegalStateException("failure experience catalog has an uncommitted tail")
        }
        val lines = text.split('\n').dropLast(1)
        if (lines.isEmpty()) throw IllegalStateException("missing failure experience header")
        val header = parseFlatJsonObject(lines.first())
        val format = header["format"] as? String
        if (format != FORMAT_VERSION) {
            throw IllegalStateException("unsupported failure experience format")
        }
        val declaredCount = (header["count"] as? Long)?.toInt()
            ?: throw IllegalStateException("invalid failure experience count")
        val bodyLines = lines.drop(1)
        if (declaredCount !in 0..MAX_ENTRIES || declaredCount != bodyLines.size) {
            throw IllegalStateException("failure experience count mismatch")
        }
        val result = LinkedHashMap<String, FailureExperienceEntry>(declaredCount)
        for (line in bodyLines) {
            val obj = parseFlatJsonObject(line)
            val entry = FailureExperienceEntry(
                signatureKey = obj.requireString("signatureKey"),
                toolName = obj.requireString("toolName"),
                errorCode = obj.requireString("errorCode"),
                occurrenceCount = obj.requireLong("occurrenceCount").toIntExact("occurrenceCount"),
                firstSeenAtMs = obj.requireLong("firstSeenAtMs"),
                lastSeenAtMs = obj.requireLong("lastSeenAtMs"),
                sampleReason = obj.requireString("sampleReason"),
                remediationHint = obj.optString("remediationHint"),
                approvedByUser = obj.requireBoolean("approvedByUser"),
            )
            if (result.put(entry.signatureKey, entry) != null) {
                throw IllegalStateException("duplicate failure signature in catalog")
            }
        }
        return result
    }

    private fun encode(entries: Collection<FailureExperienceEntry>): ByteArray = buildString {
        val ordered = entries.sortedBy { it.signatureKey }
        append("{\"format\":").append(quoteJson(FORMAT_VERSION))
            .append(",\"count\":").append(ordered.size).append("}\n")
        for (entry in ordered) {
            append("{\"signatureKey\":").append(quoteJson(entry.signatureKey))
                .append(",\"toolName\":").append(quoteJson(entry.toolName))
                .append(",\"errorCode\":").append(quoteJson(entry.errorCode))
                .append(",\"occurrenceCount\":").append(entry.occurrenceCount)
                .append(",\"firstSeenAtMs\":").append(entry.firstSeenAtMs)
                .append(",\"lastSeenAtMs\":").append(entry.lastSeenAtMs)
                .append(",\"sampleReason\":").append(quoteJson(entry.sampleReason))
                .append(",\"remediationHint\":").append(entry.remediationHint?.let(::quoteJson) ?: "null")
                .append(",\"approvedByUser\":").append(entry.approvedByUser)
                .append("}\n")
        }
    }.toByteArray(StandardCharsets.UTF_8)

    private fun atomicWrite(bytes: ByteArray) {
        val parent = file.absoluteFile.parentFile ?: throw IllegalStateException("catalog parent missing")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("catalog parent missing")
        }
        FileOutputStream(tempFile).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(
            tempFile.toPath(),
            file.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    }

    private fun <T> locked(action: () -> T): T = synchronized(processLock) {
        val parent = file.absoluteFile.parentFile ?: File(".")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("catalog parent missing")
        }
        RandomAccessFile(lockFile, "rw").use { handle ->
            handle.channel.lock().use { action() }
        }
    }

    private fun Map<String, Any?>.requireString(key: String): String =
        this[key] as? String ?: throw IllegalStateException("missing or invalid string field: $key")

    private fun Map<String, Any?>.optString(key: String): String? {
        if (!containsKey(key) || this[key] == null) return null
        return this[key] as? String ?: throw IllegalStateException("invalid optional string field: $key")
    }

    private fun Map<String, Any?>.requireLong(key: String): Long =
        this[key] as? Long ?: throw IllegalStateException("missing or invalid integer field: $key")

    private fun Map<String, Any?>.requireBoolean(key: String): Boolean =
        this[key] as? Boolean ?: throw IllegalStateException("missing or invalid boolean field: $key")

    private fun Long.toIntExact(field: String): Int {
        if (this < Int.MIN_VALUE.toLong() || this > Int.MAX_VALUE.toLong()) {
            throw IllegalStateException("integer overflow for $field")
        }
        return toInt()
    }

    companion object {
        const val MAX_ENTRIES = 80
        const val MAX_SAMPLE_REASON_CHARS = 160
        const val MAX_HINT_CHARS = 240
        const val MAX_NAME_CHARS = 64
        const val MAX_KEY_CHARS = 96

        private const val FORMAT_VERSION = "krono-failure-experience-v1"
        private const val MAX_FILE_BYTES = 256 * 1024
        private val IDENTIFIER_CHARS = Regex("[^a-z0-9_.:-]+")
        private val HEX_NOISE = Regex("\\b[0-9a-f]{8,}\\b")
        private val NUMBER_NOISE = Regex("\\d+")
        private val WHITESPACE = Regex("\\s+")
        private val FREQUENCY_ORDER = compareByDescending<FailureExperienceEntry> { it.occurrenceCount }
            .thenByDescending { it.lastSeenAtMs }
            .thenBy { it.signatureKey }
        private val processLock = Any()

        /** Compute the deterministic normalized signature key for a failure tuple. */
        fun computeSignatureKey(toolName: String, errorCode: String, reason: String = ""): String {
            val normTool = normalizeIdentifier(toolName, "toolName")
            val normError = normalizeIdentifier(errorCode, "errorCode")
            val normPattern = normalizePattern(reason)
            val hash = sha256Hex("$normTool|$normError|$normPattern").take(12)
            return "${normTool.take(32)}:${normError.take(32)}:$hash"
        }

        private fun normalizeIdentifier(raw: String, field: String): String {
            val cleaned = raw.trim().lowercase(Locale.ROOT).replace(IDENTIFIER_CHARS, "_").trim('_')
            require(cleaned.isNotEmpty() && cleaned.length <= MAX_NAME_CHARS) {
                "$field must be a bounded non-blank identifier"
            }
            return cleaned
        }

        private fun normalizePattern(rawReason: String): String {
            val scrubbed = TraceReplayDiff.redactSecrets(rawReason, MAX_SAMPLE_REASON_CHARS).text
            return scrubbed.lowercase(Locale.ROOT)
                .replace(HEX_NOISE, "<hex>")
                .replace(NUMBER_NOISE, "#")
                .replace(WHITESPACE, " ")
                .trim()
        }

        private fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(Locale.ROOT, byte.toInt() and 0xff) }

        internal fun quoteJson(raw: String): String = buildString(raw.length + 2) {
            append('"')
            for (ch in raw) {
                when {
                    ch == '"' -> append("\\\"")
                    ch == '\\' -> append("\\\\")
                    ch == '\b' -> append("\\b")
                    ch == '\u000C' -> append("\\f")
                    ch == '\n' -> append("\\n")
                    ch == '\r' -> append("\\r")
                    ch == '\t' -> append("\\t")
                    ch < ' ' || ch == '\u007F' -> append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    else -> append(ch)
                }
            }
            append('"')
        }

        /** Strict pure-Kotlin flat JSON object parser supporting String, Long, Boolean, and null. */
        internal fun parseFlatJsonObject(line: String): Map<String, Any?> {
            var pos = 0
            fun skipWs() {
                while (pos < line.length && line[pos] in " \t") pos++
            }
            fun readString(): String {
                if (pos >= line.length || line[pos] != '"') {
                    throw IllegalStateException("expected JSON string")
                }
                pos++
                val sb = StringBuilder()
                while (pos < line.length) {
                    val ch = line[pos++]
                    if (ch == '"') return sb.toString()
                    if (ch == '\\') {
                        if (pos >= line.length) throw IllegalStateException("unterminated escape")
                        when (val esc = line[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > line.length) throw IllegalStateException("invalid unicode escape")
                                val hex = line.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw IllegalStateException("invalid unicode escape")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalStateException("unsupported JSON escape: \\$esc")
                        }
                    } else if (ch < ' ') {
                        throw IllegalStateException("unescaped control character in JSON string")
                    } else {
                        sb.append(ch)
                    }
                }
                throw IllegalStateException("unterminated JSON string")
            }
            fun readLong(): Long {
                val start = pos
                if (pos < line.length && line[pos] == '-') pos++
                while (pos < line.length && line[pos] in '0'..'9') pos++
                if (pos == start || (pos == start + 1 && line[start] == '-')) {
                    throw IllegalStateException("invalid JSON integer")
                }
                return line.substring(start, pos).toLongOrNull()
                    ?: throw IllegalStateException("JSON integer out of Long range")
            }

            skipWs()
            if (pos >= line.length || line[pos] != '{') {
                throw IllegalStateException("expected JSON object")
            }
            pos++
            skipWs()
            val map = LinkedHashMap<String, Any?>()
            if (pos < line.length && line[pos] == '}') {
                pos++
                skipWs()
                if (pos != line.length) throw IllegalStateException("trailing JSON content")
                return map
            }
            while (true) {
                skipWs()
                val key = readString()
                skipWs()
                if (pos >= line.length || line[pos] != ':') throw IllegalStateException("expected ':'")
                pos++
                skipWs()
                if (pos >= line.length) throw IllegalStateException("expected JSON value")
                val value: Any? = when {
                    line[pos] == '"' -> readString()
                    line.startsWith("true", pos) -> {
                        pos += 4
                        true
                    }
                    line.startsWith("false", pos) -> {
                        pos += 5
                        false
                    }
                    line.startsWith("null", pos) -> {
                        pos += 4
                        null
                    }
                    line[pos] == '-' || line[pos] in '0'..'9' -> readLong()
                    else -> throw IllegalStateException("unsupported JSON value")
                }
                if (map.containsKey(key)) throw IllegalStateException("duplicate JSON key: $key")
                map[key] = value
                skipWs()
                if (pos >= line.length) throw IllegalStateException("unterminated JSON object")
                when (line[pos++]) {
                    ',' -> continue
                    '}' -> {
                        skipWs()
                        if (pos != line.length) throw IllegalStateException("trailing JSON content")
                        return map
                    }
                    else -> throw IllegalStateException("expected ',' or '}'")
                }
            }
        }
    }
}
