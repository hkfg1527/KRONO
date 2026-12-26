package com.example.myapplication.agent

import com.example.myapplication.agent.capability.ScopedToolCapability
import com.example.myapplication.agent.privilege.PrivilegeBackend
import com.example.myapplication.agent.runtime.AgentRunIdentity
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class AuditOperation { TOOL_CALL, SHELL_COMMAND }
enum class AuditOutcome { STARTED, SUCCEEDED, FAILED, DENIED }

/** Metadata-only entry. Command arguments, tool output, prompts, and credentials have no fields here. */
data class AuditRecord(
    val timestampMs: Long = System.currentTimeMillis(),
    val operation: AuditOperation,
    val toolName: String? = null,
    val backend: PrivilegeBackend? = null,
    val risk: ShellDanger? = null,
    val outcome: AuditOutcome,
    val exitCode: Int? = null,
)

/** Narrow write boundary so runtime behavior can be tested against storage failures. */
fun interface AuditLogSink {
    fun append(record: AuditRecord): Result<Unit>
}

/** Admission result for one logical tool invocation. Every non-CLAIMED result blocks execution. */
enum class ToolInvocationAdmission { CLAIMED, UNRESOLVED, ALREADY_RECORDED, CONFLICT }

/** The provider-reported outcome is deliberately distinct from verified task success. */
enum class ToolInvocationOutcome { REPORTED_OK, FAILED, UNKNOWN, NOT_RUN, DECLINED, NEEDS_USER_CONFIRMATION }

/** Privacy-minimal intent metadata. Raw arguments and tool output never enter the journal. */
data class ToolInvocationIntent(
    val runId: String,
    val requestId: String,
    val ownerEpoch: Long,
    val invocationId: String,
    val toolName: String,
    val argumentDigest: String,
    val approvalRef: String? = null,
)

data class ToolInvocationReceipt(
    val intent: ToolInvocationIntent,
    val outcome: ToolInvocationOutcome,
    val receiptDigest: String,
    /** Durable cursor allocated by the journal; null for legacy rows. */
    val receiptCursor: Long? = null,
)

data class ToolInvocationState(
    val intent: ToolInvocationIntent,
    val receipt: ToolInvocationReceipt?,
)

internal sealed interface ToolInvocationPreparation {
    data class Ready(val permit: PreparedToolInvocationPermit) : ToolInvocationPreparation
    data class PreviouslyRecorded(val state: ToolInvocationState) : ToolInvocationPreparation
    data object Unresolved : ToolInvocationPreparation
    data object Conflict : ToolInvocationPreparation
    data object JournalUnavailable : ToolInvocationPreparation
    data class Rejected(val errorType: String, val message: String) : ToolInvocationPreparation
}

/** Opaque one-shot capability issued only after a durable intent row is committed. */
internal data class PreparedToolInvocationPermit internal constructor(
    internal val intent: ToolInvocationIntent,
    internal val nonce: String,
    internal val capability: ScopedToolCapability,
)

/** Durable write contract for a tool intent followed by one bounded terminal receipt. */
interface ToolInvocationJournal {
    fun beginToolInvocation(intent: ToolInvocationIntent): Result<ToolInvocationAdmission>
    fun recordToolInvocationReceipt(receipt: ToolInvocationReceipt): Result<Boolean>
    /**
     * Cursor-bearing variant for recovery adapters. Existing implementations may retain the
     * boolean API; the default keeps source compatibility while the durable store overrides it.
     */
    fun recordToolInvocationReceiptWithCursor(receipt: ToolInvocationReceipt): Result<ToolInvocationReceipt> =
        recordToolInvocationReceipt(receipt).map { receipt }
    fun findToolInvocation(runId: String, invocationId: String): Result<ToolInvocationState?>
}

/** Append-only JSONL ledger shared by the application runtime and privileged execution paths. */
class AuditLogStore internal constructor(
    private val file: File,
    private val maxJournalBytes: Long,
) : AuditLogSink, ToolInvocationJournal {
    constructor(file: File) : this(file, MAX_JOURNAL_BYTES)

    init {
        require(maxJournalBytes > 0L) { "maxJournalBytes must be positive" }
    }

    internal val journalDiskReadCount = AtomicInteger(0)

    private val executionJournalFile: File
        get() = file.parentFile?.let { File(it, "tool-execution-ledger.jsonl") }
            ?: File(file.absolutePath + ".executions")

    override fun append(record: AuditRecord): Result<Unit> = runCatching {
        require(record.timestampMs >= 0L)
        require(record.toolName == null || TOOL_NAME.matches(record.toolName))
        synchronized(processLock(file)) {
            file.parentFile?.let { parent ->
                if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                    throw java.io.IOException("无法创建审计目录")
                }
            }
            RandomAccessFile(file, "rw").use { output ->
                output.channel.lock().use {
                    output.seek(output.length())
                    output.write((encode(record).toString() + "\n").toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
            }
        }
    }

    fun readAll(): Result<List<AuditRecord>> = runCatching {
        synchronized(processLock(file)) {
            if (!file.isFile) return@synchronized emptyList()
            // A detached runtime may append in another process. Readers must not
            // decode an intermediate JSONL line while that writer is committing.
            RandomAccessFile(file, "r").use { input ->
                input.channel.lock(0L, Long.MAX_VALUE, true).use {
                    file.readLines(Charsets.UTF_8).filter(String::isNotBlank).map(::decode)
                }
            }
        }
    }

    /**
     * Atomically records one intent before a side effect can be dispatched. A repeated key is
     * never an invitation to replay: a missing receipt is unresolved; a receipt is returned only
     * as a terminal metadata status. Cross-process writers serialize on the journal file lock.
     */
    override fun beginToolInvocation(intent: ToolInvocationIntent): Result<ToolInvocationAdmission> = runCatching {
        validateIntent(intent)
        withExecutionJournal { journalFile ->
            val rows = readJournal(journalFile)
            val existing = stateFor(rows, intent.runId, intent.invocationId)
            if (existing == null) {
                appendJournalRow(journalFile, rows, intentRow(intent))
                ToolInvocationAdmission.CLAIMED
            } else if (existing.intent != intent) {
                ToolInvocationAdmission.CONFLICT
            } else if (existing.receipt == null) {
                ToolInvocationAdmission.UNRESOLVED
            } else {
                ToolInvocationAdmission.ALREADY_RECORDED
            }
        }
    }

    /**
     * Writes the terminal metadata before the caller can project a tool result into session state.
     * The same receipt is idempotent; a second or conflicting terminal outcome fails closed.
     */
    override fun recordToolInvocationReceipt(receipt: ToolInvocationReceipt): Result<Boolean> = runCatching {
        commitToolInvocationReceipt(receipt).first
    }

    override fun recordToolInvocationReceiptWithCursor(receipt: ToolInvocationReceipt): Result<ToolInvocationReceipt> = runCatching {
        commitToolInvocationReceipt(receipt).second
    }

    private fun commitToolInvocationReceipt(receipt: ToolInvocationReceipt): Pair<Boolean, ToolInvocationReceipt> {
        validateIntent(receipt.intent)
        require(DIGEST.matches(receipt.receiptDigest)) { "receiptDigest must be SHA-256 hex" }
        return withExecutionJournal { journalFile ->
            val rows = readJournal(journalFile)
            val state = stateFor(rows, receipt.intent.runId, receipt.intent.invocationId)
                ?: throw IllegalStateException("工具回执没有对应的持久 intent")
            require(state.intent == receipt.intent) { "工具回执身份与 intent 不一致" }
            val previous = state.receipt
            if (previous != null) {
                require(previous.outcome == receipt.outcome && previous.receiptDigest == receipt.receiptDigest) {
                    "工具调用已有不同的终态回执"
                }
                false to previous
            } else {
                val nextCursor = rows.asSequence()
                    .mapNotNull { it.receipt?.receiptCursor }
                    .maxOrNull()
                    ?.let { current -> Math.addExact(current, 1L) }
                    ?: 1L
                val persisted = receipt.copy(receiptCursor = nextCursor)
                appendJournalRow(journalFile, rows, receiptRow(persisted))
                true to persisted
            }
        }
    }

    override fun findToolInvocation(runId: String, invocationId: String): Result<ToolInvocationState?> = runCatching {
        require(IDENTIFIER.matches(runId) && IDENTIFIER.matches(invocationId)) { "调用身份无效" }
        withExecutionJournal { journalFile -> stateFor(readJournal(journalFile), runId, invocationId) }
    }

    internal data class RunReport(val toolName: String, val outcome: ToolInvocationOutcome?)

    /** Read one snapshot without creating a missing journal or returning IDs and digests. */
    internal fun runReports(identity: AgentRunIdentity): List<RunReport> {
        val source = executionJournalFile
        if (!source.isFile) return emptyList()
        val lockFile = executionJournalLockFile(source)
        val rows = synchronized(processLock(source)) {
            RandomAccessFile(lockFile, "rw").use { handle ->
                handle.channel.lock(0L, Long.MAX_VALUE, true).use { readJournal(source) }
            }
        }
        return rows.asSequence()
            .filter { it.intent.runId == identity.runId }
            .groupBy { it.intent.invocationId }
            .mapNotNull { (invocation, group) ->
                val state = stateFor(group, identity.runId, invocation) ?: return@mapNotNull null
                if (state.intent.requestId != identity.requestId || state.intent.ownerEpoch != identity.ownerEpoch) {
                    return@mapNotNull null
                }
                RunReport(state.intent.toolName, state.receipt?.outcome)
            }.asReversed()
    }

    private inline fun <T> withExecutionJournal(block: (File) -> T): T {
        val journalFile = executionJournalFile
        journalFile.parentFile?.let { parent ->
            if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("无法创建执行账本目录")
            }
        }
        val lockFile = executionJournalLockFile(journalFile)
        return synchronized(processLock(journalFile)) {
            RandomAccessFile(lockFile, "rw").use { handle ->
                handle.channel.lock().use { block(journalFile) }
            }
        }
    }

    private fun executionJournalLockFile(journalFile: File): File =
        File(journalFile.parentFile ?: File("."), journalFile.name + ".lock")

    private fun canonicalKey(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absoluteFile.path }

    private fun invalidateSnapshotCache(canonicalPath: String) {
        synchronized(snapshotCacheLock) {
            snapshotCache.remove(canonicalPath)
        }
    }

    private fun readJournal(journalFile: File): List<JournalRow> {
        val key = canonicalKey(journalFile)
        if (!journalFile.isFile) {
            invalidateSnapshotCache(key)
            return emptyList()
        }
        val size = journalFile.length()
        if (size == 0L) {
            invalidateSnapshotCache(key)
            return emptyList()
        }
        if (size > maxJournalBytes) throw IOException("工具执行账本超过安全读取上限")
        val lastModified = journalFile.lastModified()
        synchronized(snapshotCacheLock) {
            snapshotCache[key]?.takeIf {
                it.fileLength == size && it.lastModified == lastModified
            }?.let { return it.rows }
        }
        journalDiskReadCount.incrementAndGet()
        val bytes = RandomAccessFile(journalFile, "r").use { journal ->
            val actualSize = journal.length()
            if (actualSize == 0L) {
                invalidateSnapshotCache(key)
                return emptyList()
            }
            if (actualSize > maxJournalBytes) throw IOException("工具执行账本超过安全读取上限")
            ByteArray(actualSize.toInt()).also { buffer ->
                journal.seek(0L)
                journal.readFully(buffer)
            }
        }
        val text = String(bytes, Charsets.UTF_8)
        if (!text.endsWith("\n")) throw IOException("工具执行账本存在未提交的尾记录")
        val rows = text.lineSequence().filter(String::isNotBlank).map(::decodeJournalRow).toList()
        val postLength = journalFile.length()
        val postModified = journalFile.lastModified()
        if (postLength == bytes.size.toLong()) {
            synchronized(snapshotCacheLock) {
                snapshotCache[key] = JournalSnapshot(postLength, postModified, rows)
            }
        }
        return rows
    }

    private fun stateFor(rows: List<JournalRow>, runId: String, invocationId: String): ToolInvocationState? {
        val matches = rows.filter { it.intent.runId == runId && it.intent.invocationId == invocationId }
        if (matches.isEmpty()) return null
        val intents = matches.filter { it.receipt == null }
        val receipts = matches.mapNotNull { it.receipt }
        if (intents.size != 1 || receipts.size > 1) throw IOException("工具执行账本中的调用记录重复或不完整")
        val intent = intents.single().intent
        val receipt = receipts.singleOrNull()
        if (receipt != null && receipt.intent != intent) throw IOException("工具执行账本的终态身份不匹配")
        return ToolInvocationState(intent, receipt)
    }

    private fun validateIntent(intent: ToolInvocationIntent) {
        require(IDENTIFIER.matches(intent.runId) && IDENTIFIER.matches(intent.requestId) &&
            IDENTIFIER.matches(intent.invocationId) && intent.runId != intent.requestId) {
            "工具调用身份字段无效"
        }
        require(intent.ownerEpoch >= 0L) { "ownerEpoch must be non-negative" }
        require(TOOL_NAME.matches(intent.toolName)) { "toolName is invalid" }
        require(DIGEST.matches(intent.argumentDigest)) { "argumentDigest must be SHA-256 hex" }
        require(intent.approvalRef == null || IDENTIFIER.matches(intent.approvalRef)) { "approvalRef is invalid" }
    }

    private fun intentRow(intent: ToolInvocationIntent) = JournalRow(
        intent = intent,
        receipt = null,
        timestampMs = System.currentTimeMillis(),
    )

    private fun receiptRow(receipt: ToolInvocationReceipt) = JournalRow(
        intent = receipt.intent,
        receipt = receipt,
        timestampMs = System.currentTimeMillis(),
    )

    private fun appendJournalRow(journalFile: File, existingRows: List<JournalRow>, row: JournalRow) {
        val raw = encodeJournalRow(row) + "\n"
        val newRowBytes = raw.toByteArray(Charsets.UTF_8)
        val key = canonicalKey(journalFile)
        val currentSize = if (journalFile.isFile) journalFile.length() else 0L
        if (currentSize + newRowBytes.size <= maxJournalBytes) {
            invalidateSnapshotCache(key)
            RandomAccessFile(journalFile, "rw").use { journal ->
                journal.seek(journal.length())
                journal.write(newRowBytes)
                journal.fd.sync()
            }
            return
        }
        val compactedBytes = buildCompactedJournalBytes(existingRows, row, newRowBytes)
            ?: throw IOException("工具执行账本空间不足")
        val parent = journalFile.absoluteFile.parentFile ?: throw IOException("无法创建执行账本目录")
        val tempFile = File(parent, journalFile.name + ".tmp")
        invalidateSnapshotCache(key)
        FileOutputStream(tempFile).use { output ->
            output.write(compactedBytes)
            output.fd.sync()
        }
        Files.move(
            tempFile.toPath(),
            journalFile.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    }

    /**
     * Rewrites the journal without the oldest resolved invocations while preserving every
     * unresolved intent, every UNKNOWN receipt, and the intent being settled right now.
     */
    private fun buildCompactedJournalBytes(
        existingRows: List<JournalRow>,
        incomingRow: JournalRow,
        incomingBytes: ByteArray,
    ): ByteArray? {
        if (incomingBytes.size.toLong() > maxJournalBytes) return null
        val encodedByIndex = existingRows.map { (encodeJournalRow(it) + "\n").toByteArray(Charsets.UTF_8) }
        val indicesByKey = LinkedHashMap<Pair<String, String>, MutableList<Int>>()
        existingRows.forEachIndexed { index, row ->
            val key = row.intent.runId to row.intent.invocationId
            indicesByKey.getOrPut(key) { mutableListOf() }.add(index)
        }
        val incomingKey = incomingRow.intent.runId to incomingRow.intent.invocationId
        data class Evictable(
            val key: Pair<String, String>,
            val receiptCursor: Long,
            val receiptIndex: Int,
            val byteCount: Long,
        )
        val evictables = ArrayList<Evictable>()
        for ((key, indices) in indicesByKey) {
            val intents = indices.filter { existingRows[it].receipt == null }
            val receipts = indices.filter { existingRows[it].receipt != null }
            if (intents.size != 1 || receipts.size > 1) {
                throw IOException("工具执行账本中的调用记录重复或不完整")
            }
            val intent = existingRows[intents.single()].intent
            val receiptIdx = receipts.singleOrNull() ?: continue
            val receipt = existingRows[receiptIdx].receipt ?: continue
            if (receipt.intent != intent) {
                throw IOException("工具执行账本的终态身份不匹配")
            }
            if (key == incomingKey || receipt.outcome == ToolInvocationOutcome.UNKNOWN) continue
            val byteCount = indices.sumOf { encodedByIndex[it].size.toLong() }
            evictables += Evictable(
                key = key,
                receiptCursor = receipt.receiptCursor ?: Long.MIN_VALUE,
                receiptIndex = receiptIdx,
                byteCount = byteCount,
            )
        }
        evictables.sortWith(compareBy<Evictable> { it.receiptCursor }.thenBy { it.receiptIndex })
        var totalBytes = encodedByIndex.sumOf { it.size.toLong() } + incomingBytes.size.toLong()
        val targetBytes = (maxJournalBytes * 3L) / 4L
        val evictedKeys = HashSet<Pair<String, String>>()
        for ((idx, candidate) in evictables.withIndex()) {
            val remainingEvictable = evictables.size - idx
            // Once within maxJournalBytes, keep the newest resolved receipt so receiptCursor stays monotonic.
            if (totalBytes <= maxJournalBytes && (totalBytes <= targetBytes || remainingEvictable <= 1)) break
            evictedKeys += candidate.key
            totalBytes -= candidate.byteCount
        }
        if (totalBytes > maxJournalBytes) return null
        val output = ByteArrayOutputStream(totalBytes.toInt())
        existingRows.forEachIndexed { index, row ->
            val key = row.intent.runId to row.intent.invocationId
            if (key !in evictedKeys) {
                output.write(encodedByIndex[index])
            }
        }
        output.write(incomingBytes)
        return output.toByteArray()
    }

    private fun encodeJournalRow(row: JournalRow): String {
        fun quote(value: String): String = buildString(value.length + 2) {
            append('"')
            value.forEach { ch ->
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
                }
            }
            append('"')
        }
        val fields = linkedMapOf(
            "phase" to quote(if (row.receipt == null) "INTENT" else "RECEIPT"),
            "timestampMs" to row.timestampMs.toString(),
            "runId" to quote(row.intent.runId),
            "requestId" to quote(row.intent.requestId),
            "ownerEpoch" to row.intent.ownerEpoch.toString(),
            "invocationId" to quote(row.intent.invocationId),
            "toolName" to quote(row.intent.toolName),
            "argumentDigest" to quote(row.intent.argumentDigest),
            "approvalRef" to (row.intent.approvalRef?.let(::quote) ?: "null"),
            "outcome" to (row.receipt?.outcome?.name?.let(::quote) ?: "null"),
            "receiptDigest" to (row.receipt?.receiptDigest?.let(::quote) ?: "null"),
            "receiptCursor" to (row.receipt?.receiptCursor?.toString() ?: "null"),
        )
        return fields.entries.joinToString(prefix = "{", postfix = "}") { (key, value) ->
            quote(key) + ":" + value
        }
    }

    private fun decodeJournalRow(raw: String): JournalRow {
        fun field(key: String): String? {
            val marker = "\"$key\""
            var index = raw.indexOf(marker)
            if (index < 0) throw IllegalArgumentException("执行账本缺少字段: $key")
            index += marker.length
            while (index < raw.length && raw[index].isWhitespace()) index++
            if (index >= raw.length || raw[index] != ':') throw IllegalArgumentException("执行账本字段无效: $key")
            index++
            while (index < raw.length && raw[index].isWhitespace()) index++
            if (raw.startsWith("null", index)) return null
            if (index >= raw.length) throw IllegalArgumentException("执行账本字段无效: $key")
            if (raw[index] != '\"') {
                val start = index
                while (index < raw.length && raw[index] != ',' && raw[index] != '}') index++
                return raw.substring(start, index).trim().takeIf { it.isNotBlank() }
            }
            index++
            val value = StringBuilder()
            while (index < raw.length) {
                when (val ch = raw[index++]) {
                    '\"' -> return value.toString()
                    '\\' -> {
                        if (index >= raw.length) throw IllegalArgumentException("执行账本字符串转义无效: $key")
                        when (val escaped = raw[index++]) {
                            '\"', '\\', '/' -> value.append(escaped)
                            'b' -> value.append('\b')
                            'f' -> value.append('\u000C')
                            'n' -> value.append('\n')
                            'r' -> value.append('\r')
                            't' -> value.append('\t')
                            'u' -> {
                                if (index + 4 > raw.length) throw IllegalArgumentException("执行账本 Unicode 转义无效: $key")
                                val code = raw.substring(index, index + 4).toIntOrNull(16)
                                    ?: throw IllegalArgumentException("执行账本 Unicode 转义无效: $key")
                                value.append(code.toChar())
                                index += 4
                            }
                            else -> throw IllegalArgumentException("执行账本字符串转义无效: $key")
                        }
                    }
                    else -> value.append(ch)
                }
            }
            throw IllegalArgumentException("执行账本字符串未闭合: $key")
        }
        fun optionalField(key: String): String? =
            if (raw.contains("\"$key\"")) field(key) else null
        fun required(key: String): String = field(key)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("执行账本缺少字段: $key")
        fun number(key: String): Long = field(key)?.toLongOrNull()
            ?: throw IllegalArgumentException("执行账本数字字段无效: $key")
        val intent = ToolInvocationIntent(
            runId = required("runId"),
            requestId = required("requestId"),
            ownerEpoch = number("ownerEpoch"),
            invocationId = required("invocationId"),
            toolName = required("toolName"),
            argumentDigest = required("argumentDigest"),
            approvalRef = optionalField("approvalRef"),
        )
        validateIntent(intent)
        val receipt = when (required("phase")) {
            "INTENT" -> {
                require(field("outcome") == null && field("receiptDigest") == null) {
                    "intent 不得包含终态回执字段"
                }
                null
            }
            "RECEIPT" -> {
                val cursorRaw = optionalField("receiptCursor")
                val cursor = cursorRaw?.toLongOrNull()
                    ?: if (cursorRaw == null) null else throw IllegalArgumentException("receiptCursor 字段无效")
                ToolInvocationReceipt(
                    intent = intent,
                    outcome = ToolInvocationOutcome.valueOf(required("outcome")),
                    receiptDigest = field("receiptDigest")
                        ?: throw IllegalArgumentException("终态回执缺少 receiptDigest"),
                    receiptCursor = cursor,
                ).also {
                    require(it.receiptCursor == null || it.receiptCursor >= 0L) { "receiptCursor must be non-negative" }
                    require(DIGEST.matches(it.receiptDigest)) { "receiptDigest must be SHA-256 hex" }
                }
            }
            else -> throw IllegalArgumentException("工具执行账本阶段无效")
        }
        return JournalRow(intent, receipt, number("timestampMs").also { require(it >= 0L) })
    }

    private data class JournalRow(
        val intent: ToolInvocationIntent,
        val receipt: ToolInvocationReceipt?,
        val timestampMs: Long,
    )

    private fun encode(record: AuditRecord) = JSONObject().apply {
        put("timestampMs", record.timestampMs)
        put("operation", record.operation.name)
        put("toolName", record.toolName ?: JSONObject.NULL)
        put("backend", record.backend?.name ?: JSONObject.NULL)
        put("risk", record.risk?.name ?: JSONObject.NULL)
        put("outcome", record.outcome.name)
        put("exitCode", record.exitCode ?: JSONObject.NULL)
    }

    private fun decode(raw: String): AuditRecord {
        val json = JSONObject(raw)
        fun <T : Enum<T>> enumValue(type: Class<T>, key: String): T? =
            if (json.opt(key) == JSONObject.NULL) null else java.lang.Enum.valueOf(type, json.getString(key))
        return AuditRecord(
            timestampMs = json.getLong("timestampMs"),
            operation = enumValue(AuditOperation::class.java, "operation")
                ?: throw IllegalArgumentException("审计操作缺失"),
            toolName = if (json.opt("toolName") == JSONObject.NULL) null else json.getString("toolName"),
            backend = enumValue(PrivilegeBackend::class.java, "backend"),
            risk = enumValue(ShellDanger::class.java, "risk"),
            outcome = enumValue(AuditOutcome::class.java, "outcome")
                ?: throw IllegalArgumentException("审计结果缺失"),
            exitCode = if (json.opt("exitCode") == JSONObject.NULL) null else json.getInt("exitCode"),
        )
    }

    private fun processLock(file: File): Any =
        processLocks.computeIfAbsent(file.absoluteFile.path) { Any() }

    companion object {
        private const val MAX_SNAPSHOT_CACHE_ENTRIES = 16
        private data class JournalSnapshot(
            val fileLength: Long,
            val lastModified: Long,
            val rows: List<JournalRow>,
        )
        private val snapshotCacheLock = Any()
        private val snapshotCache = object : LinkedHashMap<String, JournalSnapshot>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JournalSnapshot>?): Boolean =
                size > MAX_SNAPSHOT_CACHE_ENTRIES
        }
        private val processLocks = ConcurrentHashMap<String, Any>()
        private val TOOL_NAME = Regex("^[A-Za-z][A-Za-z0-9_.:-]{0,127}$")
        private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        private val DIGEST = Regex("^[a-f0-9]{64}$")
        internal const val MAX_JOURNAL_BYTES = 4L * 1024L * 1024L

        internal fun digestArguments(raw: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
        }
    }
}
