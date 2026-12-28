package com.example.myapplication.agent.runtime

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** A durable row keeps its store cursor separate from the source log sequence. */
data class StoredHarnessEvent(
    val cursor: Long,
    val eventId: String,
    val event: HarnessEvent,
)

data class StoredHarnessEventPage(
    val events: List<StoredHarnessEvent>,
    val nextCursor: Long,
    val hasMore: Boolean,
    val oldestCursor: Long?,
)

/** Narrow store contract for sanitized, metadata-only Harness traces. */
interface HarnessEventStore {
    /** Same run/source sequence and same sanitized event is idempotent; conflicting content fails. */
    fun append(event: HarnessEvent): Result<StoredHarnessEvent>

    /** Read only one opaque run ID, using the store-wide durable cursor for resume. */
    fun readRun(runId: String, afterCursor: Long = 0L, limit: Int = DEFAULT_PAGE_SIZE):
        Result<StoredHarnessEventPage>

    /** Compatibility scope for older events which were emitted without a run ID. */
    fun readLegacyTask(taskId: String, afterCursor: Long = 0L, limit: Int = DEFAULT_PAGE_SIZE):
        Result<StoredHarnessEventPage>

    companion object {
        const val DEFAULT_PAGE_SIZE = 32
        const val MAX_PAGE_SIZE = 128
    }
}

/**
 * Small append ledger for Harness metadata. It stores no prompt, tool arguments,
 * result text, memory, or raw run/invocation identifiers. Unknown detail codes are
 * dropped; stable task IDs, run IDs, and invocation IDs are one-way hashed before persistence.
 *
 * `RuntimeDependencies` owns one instance for the process and the production
 * `AgentDispatcher` writes through [DurableHarnessEventRecorder]. The store keeps a narrow
 * contract so its persistence and recovery behavior can still be tested independently.
 */
class PersistentHarnessEventStore(
    private val file: File,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) : HarnessEventStore {
    private val lockFile = File(file.parentFile ?: File("."), file.name + ".lock")
    private val tempFile = File(file.parentFile ?: File("."), file.name + ".tmp")

    init {
        require(maxEntries in 1..MAX_ENTRIES) { "maxEntries must be between 1 and $MAX_ENTRIES" }
    }

    override fun append(event: HarnessEvent): Result<StoredHarnessEvent> = runCatching {
        validateSource(event)
        locked {
            val safeEvent = sanitize(event)
            val eventId = "${safeEvent.runId ?: legacyScopeKey(safeEvent.taskId)}:${event.sequence}"
            val rows = readRows().toMutableList()
            val existing = rows.firstOrNull { it.eventId == eventId }
            if (existing != null) {
                if (existing.event != safeEvent) throw IllegalStateException("conflicting harness event identity")
                return@locked existing
            }
            val nextCursor = Math.addExact(rows.lastOrNull()?.cursor ?: 0L, 1L)
            val candidateRows = if (rows.size >= maxEntries) {
                compactTerminalRuns(rows, incomingScopeKey = eventId.substringBefore(':'))
                    ?: throw IllegalStateException("harness event store capacity exceeded")
            } else {
                rows
            }
            val stored = StoredHarnessEvent(nextCursor, eventId, safeEvent)
            atomicWrite(encode(candidateRows + stored))
            stored
        }
    }

    /**
     * Evicts whole oldest-completed terminal runs when at capacity so completed history
     * cannot permanently block new tasks, while keeping active runs untouched.
     */
    private fun compactTerminalRuns(
        rows: List<StoredHarnessEvent>,
        incomingScopeKey: String,
    ): List<StoredHarnessEvent>? {
        val countByScope = HashMap<String, Int>()
        val latestKindByScope = HashMap<String, HarnessEventKind>()
        val latestCursorByScope = HashMap<String, Long>()
        for (row in rows) {
            val scope = row.eventId.substringBefore(':')
            countByScope[scope] = (countByScope[scope] ?: 0) + 1
            latestKindByScope[scope] = row.event.kind
            latestCursorByScope[scope] = row.cursor
        }
        val evictableScopes = latestKindByScope.entries
            .asSequence()
            .filter { (scope, kind) ->
                scope != incomingScopeKey &&
                    (kind == HarnessEventKind.TASK_STOPPED || kind == HarnessEventKind.TASK_FAILED)
            }
            .map { it.key }
            .sortedBy { latestCursorByScope.getValue(it) }
            .toList()
        if (evictableScopes.isEmpty()) return null

        val evicted = HashSet<String>()
        var remaining = rows.size
        for (scope in evictableScopes) {
            evicted += scope
            remaining -= countByScope.getValue(scope)
            if (remaining < maxEntries) break
        }
        if (remaining >= maxEntries) return null
        return rows.filterNot { it.eventId.substringBefore(':') in evicted }
    }

    override fun readRun(runId: String, afterCursor: Long, limit: Int): Result<StoredHarnessEventPage> = runCatching {
        require(TASK_ID.matches(runId)) { "runId must be a bounded identifier" }
        require(afterCursor >= 0L) { "afterCursor must be non-negative" }
        require(limit in 1..HarnessEventStore.MAX_PAGE_SIZE) {
            "limit must be between 1 and ${HarnessEventStore.MAX_PAGE_SIZE}"
        }
        locked {
            val rows = readRows()
            pageFor(rows, afterCursor, limit) { it.event.runId == runScopeKey(runId) && it.cursor > afterCursor }
        }
    }

    override fun readLegacyTask(taskId: String, afterCursor: Long, limit: Int): Result<StoredHarnessEventPage> = runCatching {
        require(TASK_ID.matches(taskId)) { "taskId must be a bounded identifier" }
        require(afterCursor >= 0L) { "afterCursor must be non-negative" }
        require(limit in 1..HarnessEventStore.MAX_PAGE_SIZE) {
            "limit must be between 1 and ${HarnessEventStore.MAX_PAGE_SIZE}"
        }
        locked {
            val taskKey = digest(taskId)
            val rows = readRows()
            pageFor(rows, afterCursor, limit) { it.event.runId == null && it.event.taskId == taskKey && it.cursor > afterCursor }
        }
    }

    private fun pageFor(
        rows: List<StoredHarnessEvent>,
        afterCursor: Long,
        limit: Int,
        matches: (StoredHarnessEvent) -> Boolean,
    ): StoredHarnessEventPage {
        val matching = rows.filter(matches)
        val page = matching.take(limit)
        return StoredHarnessEventPage(
            events = page,
            nextCursor = page.lastOrNull()?.cursor ?: afterCursor,
            hasMore = matching.size > page.size,
            oldestCursor = rows.firstOrNull()?.cursor,
        )
    }

    private fun validateSource(event: HarnessEvent) {
        require(TASK_ID.matches(event.taskId)) { "taskId must be a bounded identifier" }
        require(event.sequence > 0L) { "source sequence must be positive" }
        require(event.timestampMs >= 0L) { "timestamp must be non-negative" }
        require(event.runId == null || TASK_ID.matches(event.runId)) { "runId must be a bounded identifier" }
        require(event.ownerEpoch == null || event.ownerEpoch >= 0L) { "ownerEpoch must be non-negative" }
        require(event.delegationId == null || INVOCATION_ID.matches(event.delegationId)) {
            "delegationId must be a bounded identifier"
        }
        require(event.parentInvocationId == null || INVOCATION_ID.matches(event.parentInvocationId)) {
            "parentInvocationId must be a bounded identifier"
        }
        require((event.delegationId == null) == (event.parentInvocationId == null)) {
            "delegation identity must include both edge fields"
        }
        require(event.detailCode == null || DETAIL_CODE.matches(event.detailCode)) {
            "detailCode must be a bounded identifier"
        }
        require(event.invocationId == null || INVOCATION_ID.matches(event.invocationId)) {
            "invocationId must be a bounded identifier"
        }
        require(event.toolOutcome == null || event.kind == HarnessEventKind.TOOL_RESULT_RECORDED) {
            "tool outcome is only valid for tool result events"
        }
    }

    private fun sanitize(event: HarnessEvent): HarnessEvent = event.copy(
        taskId = digest(event.taskId),
        detailCode = event.detailCode?.takeIf { it in SAFE_DETAIL_CODES },
        invocationId = event.invocationId?.let(::digest),
        runId = event.runId?.let(::runScopeKey),
        delegationId = event.delegationId?.let(::digest),
        parentInvocationId = event.parentInvocationId?.let(::digest),
    )

    private fun readRows(): List<StoredHarnessEvent> {
        if (!file.isFile) return emptyList()
        if (file.length() > MAX_FILE_BYTES) throw IllegalStateException("harness event store too large")
        val bytes = Files.readAllBytes(file.toPath())
        if (bytes.size > MAX_FILE_BYTES) throw IllegalStateException("harness event store too large")
        val lines = String(bytes, StandardCharsets.UTF_8).split('\n').toMutableList()
        if (lines.lastOrNull() == "") lines.removeAt(lines.lastIndex)
        val header = lines.firstOrNull()?.split('\t')
            ?: throw IllegalStateException("missing harness event store header")
        if (header.size != 3 || header[0] !in SUPPORTED_HEADERS) {
            throw IllegalStateException("unsupported harness event store version")
        }
        val legacyFormat = header[0] == LEGACY_HEADER
        val declaredRows = header[1].toIntOrNull()
            ?: throw IllegalStateException("invalid harness event count")
        val rowLines = lines.drop(1)
        if (declaredRows != rowLines.size || rowLines.any { it.isEmpty() }) {
            throw IllegalStateException("harness event count mismatch")
        }
        if (declaredRows > maxEntries) throw IllegalStateException("harness event store capacity exceeded")
        if (digest(rowLines.joinToString("\n")) != header[2]) {
            throw IllegalStateException("harness event store checksum mismatch")
        }

        val rows = ArrayList<StoredHarnessEvent>(lines.size - 1)
        val seenEventIds = mutableSetOf<String>()
        var previousCursor = 0L
        for (line in lines.drop(1)) {
            val columns = line.split('\t')
            val expectedColumns = if (legacyFormat) LEGACY_COLUMN_COUNT else COLUMN_COUNT
            if (columns.size != expectedColumns) throw IllegalStateException("invalid harness event row")
            val payload = columns.dropLast(1).joinToString("\t")
            if (digest(payload) != columns.last()) throw IllegalStateException("harness event checksum mismatch")
            val cursor = columns[0].toLongOrNull() ?: throw IllegalStateException("invalid harness cursor")
            val eventId = columns[1]
            val taskKey = columns[2]
            val sourceSequence = columns[3].toLongOrNull() ?: throw IllegalStateException("invalid source sequence")
            val kind = HarnessEventKind.entries.firstOrNull { it.name == columns[4] }
                ?: throw IllegalStateException("invalid harness event kind")
            val timestamp = columns[5].toLongOrNull() ?: throw IllegalStateException("invalid harness timestamp")
            val stopReason = columns[6].takeIf { it.isNotEmpty() }?.let { value ->
                HarnessStopReason.entries.firstOrNull { it.name == value }
                    ?: throw IllegalStateException("invalid harness stop reason")
            }
            val detailCode = columns[7].takeIf { it.isNotEmpty() }
            val outcome = columns[8].takeIf { it.isNotEmpty() }?.let { value ->
                HarnessToolOutcome.entries.firstOrNull { it.name == value }
                    ?: throw IllegalStateException("invalid harness tool outcome")
            }
            val invocationKey = columns[9].takeIf { it.isNotEmpty() }
            val runKey = columns[10].takeIf { it.isNotEmpty() }
            val ownerEpoch = columns[11].takeIf { it.isNotEmpty() }?.toLongOrNull()
                ?: if (columns[11].isEmpty()) null else throw IllegalStateException("invalid owner epoch")
            val delegationKey = if (legacyFormat) null else columns[12].takeIf { it.isNotEmpty() }
            val parentInvocationKey = if (legacyFormat) null else columns[13].takeIf { it.isNotEmpty() }

            if (cursor <= previousCursor || cursor <= 0L) throw IllegalStateException("non-monotonic harness cursor")
            val expectedScopeKey = runKey ?: legacyScopeKey(taskKey)
            if (!HASH.matches(taskKey) || (runKey != null && !HASH.matches(runKey)) ||
                !HASH.matches(eventId.substringBefore(':')) || eventId != "$expectedScopeKey:$sourceSequence" ||
                sourceSequence <= 0L || timestamp < 0L || (ownerEpoch != null && ownerEpoch < 0L) ||
                (detailCode != null && detailCode !in SAFE_DETAIL_CODES) ||
                (invocationKey != null && !HASH.matches(invocationKey)) ||
                (delegationKey != null && !HASH.matches(delegationKey)) ||
                (parentInvocationKey != null && !HASH.matches(parentInvocationKey)) ||
                ((delegationKey == null) != (parentInvocationKey == null)) ||
                (outcome != null && kind != HarnessEventKind.TOOL_RESULT_RECORDED)
            ) throw IllegalStateException("invalid sanitized harness event")
            if (!seenEventIds.add(eventId)) throw IllegalStateException("duplicate harness event identity")

            val event = HarnessEvent(sequence = sourceSequence, taskId = taskKey, kind = kind,
                timestampMs = timestamp, stopReason = stopReason, detailCode = detailCode,
                toolOutcome = outcome, invocationId = invocationKey, runId = runKey, ownerEpoch = ownerEpoch,
                delegationId = delegationKey, parentInvocationId = parentInvocationKey)
            rows += StoredHarnessEvent(cursor, eventId, event)
            previousCursor = cursor
        }
        return rows
    }

    private fun encode(rows: List<StoredHarnessEvent>): ByteArray = buildString {
        val rowLines = rows.map { row ->
            val payload = listOf(
                row.cursor.toString(), row.eventId, row.event.taskId, row.event.sequence.toString(),
                row.event.kind.name, row.event.timestampMs.toString(), row.event.stopReason?.name.orEmpty(),
                row.event.detailCode.orEmpty(), row.event.toolOutcome?.name.orEmpty(),
                row.event.invocationId.orEmpty(), row.event.runId.orEmpty(), row.event.ownerEpoch?.toString().orEmpty(),
                row.event.delegationId.orEmpty(), row.event.parentInvocationId.orEmpty(),
            ).joinToString("\t")
            payload + "\t" + digest(payload)
        }
        append(HEADER).append('\t').append(rowLines.size).append('\t')
            .append(digest(rowLines.joinToString("\n"))).append('\n')
        rowLines.forEach { append(it).append('\n') }
    }.toByteArray(StandardCharsets.UTF_8)

    private fun atomicWrite(bytes: ByteArray) {
        val parent = file.absoluteFile.parentFile ?: throw IllegalStateException("harness event parent missing")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("harness event parent missing")
        }
        FileOutputStream(tempFile).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(tempFile.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun <T> locked(action: () -> T): T = synchronized(processLock) {
        val parent = file.absoluteFile.parentFile ?: File(".")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("harness event parent missing")
        }
        RandomAccessFile(lockFile, "rw").use { handle -> handle.channel.lock().use { action() } }
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun runScopeKey(runId: String): String = digest("run:$runId")

    private fun legacyScopeKey(hashedTaskId: String): String = digest("legacy-task:$hashedTaskId")

    companion object {
        const val DEFAULT_MAX_ENTRIES = 1024
        const val MAX_ENTRIES = 4096
        private const val HEADER = "krono-harness-events-v3"
        private const val LEGACY_HEADER = "krono-harness-events-v2"
        private val SUPPORTED_HEADERS = setOf(HEADER, LEGACY_HEADER)
        private const val COLUMN_COUNT = 15
        private const val LEGACY_COLUMN_COUNT = 13
        private const val MAX_FILE_BYTES = 2 * 1024 * 1024
        private val TASK_ID = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        private val DETAIL_CODE = Regex("^[A-Za-z0-9_.:-]{1,64}$")
        // Keep parity with HarnessEventLog and the full stable invocation ID.
        private val INVOCATION_ID = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        private val HASH = Regex("^[a-f0-9]{64}$")
        private val SAFE_DETAIL_CODES = setOf(
            "duplicate_call", "tool_result_unknown", "completed", "failed", "cancelled",
            "execution_in_progress", "invalid_image_attachment", "missing_api_key",
            "model_request_failed", "model_cancelled", "tool_cancelled", "approval_cancelled",
            "budget_exhausted", "error",
        )
        private val processLock = Any()
    }
}
