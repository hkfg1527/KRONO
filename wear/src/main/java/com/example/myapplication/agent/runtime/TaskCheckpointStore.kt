package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.TaskStatus
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Durable states that are safe to restore after a process restart. */
enum class TaskCheckpointStatus {
    WAITING_APPROVAL,
    COMPLETED,
    FAILED,
    CANCELLED,
    INTERRUPTED,
    RECOVERY_REQUIRED,
}

/**
 * Narrow, metadata-only task checkpoint. Prompts, tool arguments, model output and
 * credentials are intentionally absent. [requestId] identifies the pending approval
 * while waiting, or the user turn for a terminal harness event. The legacy [cursor]
 * remains a local ordering hint and never authorizes continuation; [evidenceCursor]
 * and [receiptCursor] are explicit source cursors and stay null until that source
 * actually supplies a durable cursor.
 */
data class TaskCheckpoint(
    val taskId: String,
    val status: TaskCheckpointStatus,
    val cursor: Long = 0L,
    val requestId: String? = null,
    val toolName: String? = null,
    val detailCode: String? = null,
    val updatedAtMs: Long,
    val runId: String? = null,
    val ownerEpoch: Long = 0L,
    /** Stable identity of the one tool invocation this checkpoint describes, when known. */
    val invocationId: String? = null,
    /** Stable hash of a bounded unresolved-invocation manifest when more than one call is open. */
    val manifestRef: String? = null,
    /** Cursor in the durable Harness evidence stream, when a source cursor was observed. */
    val evidenceCursor: Long? = null,
    /** Cursor in the durable receipt journal, when a terminal receipt cursor was observed. */
    val receiptCursor: Long? = null,
)

internal class TaskCheckpointCapacityException : IllegalStateException("checkpoint capacity exceeded")
internal class TaskCheckpointOwnerConflictException : IllegalStateException("checkpoint owner changed")

/**
 * Small durable checkpoint index for restart recovery. Only approval, terminal and
 * recovery-required states are accepted, and every write replaces the whole bounded
 * index atomically under a process/file lock.
 */
class TaskCheckpointStore(
    private val file: File,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lockFile = File(file.parentFile ?: File("."), file.name + ".lock")
    private val tempFile = File(file.parentFile ?: File("."), file.name + ".tmp")

    fun save(checkpoint: TaskCheckpoint): Result<Unit> =
        saveInternal(checkpoint, emptyList()).map { Unit }

    /** Update a checkpoint only while the durable row is still owned by this run. */
    internal fun saveOwned(checkpoint: TaskCheckpoint): Result<Unit> = runCatching {
        validate(checkpoint)
        require(!checkpoint.runId.isNullOrBlank()) { "owned checkpoint requires runId" }
        locked {
            val rows = readRows().toMutableMap()
            val existing = rows[checkpointKey(checkpoint)]
            val latest = latestForTask(rows.values, checkpoint.taskId)
            if (existing == null || !sameOwner(existing, checkpoint) || latest?.let { sameOwner(it, checkpoint) } != true) {
                throw TaskCheckpointOwnerConflictException()
            }
            rows[checkpointKey(checkpoint)] = checkpoint.copy(
                updatedAtMs = monotonicTimestamp(checkpoint.updatedAtMs, latest.updatedAtMs),
            )
            if (rows.size > MAX_ENTRIES) throw TaskCheckpointCapacityException()
            atomicWrite(encode(rows.values))
        }
    }

    /** Reclaims only unchanged terminal rows whose durable session projection was verified. */
    internal fun saveWithSafeEviction(
        checkpoint: TaskCheckpoint,
        projectedTerminalRows: Collection<TaskCheckpoint>,
    ): Result<List<String>> = saveInternal(checkpoint, projectedTerminalRows)

    private fun saveInternal(
        checkpoint: TaskCheckpoint,
        projectedTerminalRows: Collection<TaskCheckpoint>,
    ): Result<List<String>> = runCatching {
        validate(checkpoint)
        locked {
            val rows = readRows().toMutableMap()
            val key = checkpointKey(checkpoint)
            val existing = rows[key]
            if (checkpoint.runId != null && existing != null && !sameOwner(existing, checkpoint)) {
                throw TaskCheckpointOwnerConflictException()
            }
            val latest = latestForTask(rows.values, checkpoint.taskId)
            rows[key] = checkpoint.copy(
                updatedAtMs = latest?.let { monotonicTimestamp(checkpoint.updatedAtMs, it.updatedAtMs) }
                    ?: checkpoint.updatedAtMs.coerceAtLeast(0L),
            )
            val removed = mutableListOf<String>()
            if (rows.size > MAX_ENTRIES) {
                projectedTerminalRows.asSequence()
                    .filter(::isSafeTerminalRow)
                    .sortedWith(compareBy<TaskCheckpoint> { it.updatedAtMs }.thenBy { it.taskId })
                    .forEach { candidate ->
                        val candidateKey = checkpointKey(candidate)
                        if (rows.size > MAX_ENTRIES && candidateKey != key &&
                            rows[candidateKey] == candidate
                        ) {
                            rows.remove(candidateKey)
                            removed += candidate.taskId
                        }
                    }
            }
            if (rows.size > MAX_ENTRIES) throw TaskCheckpointCapacityException()
            atomicWrite(encode(rows.values))
            removed
        }
    }

    fun save(
        taskId: String,
        status: TaskCheckpointStatus,
        cursor: Long = 0L,
        requestId: String? = null,
        toolName: String? = null,
        detailCode: String? = null,
        invocationId: String? = null,
        manifestRef: String? = null,
        evidenceCursor: Long? = null,
        receiptCursor: Long? = null,
    ): Result<Unit> = save(
        TaskCheckpoint(taskId, status, cursor, requestId, toolName, detailCode, clockMs(), invocationId = invocationId,
            manifestRef = manifestRef, evidenceCursor = evidenceCursor, receiptCursor = receiptCursor),
    )

    /** Persist only restart-safe states from the live runtime model. */
    fun save(
        taskId: String,
        status: TaskStatus,
        cursor: Long = 0L,
        requestId: String? = null,
        toolName: String? = null,
        detailCode: String? = null,
        invocationId: String? = null,
        manifestRef: String? = null,
        evidenceCursor: Long? = null,
        receiptCursor: Long? = null,
    ): Result<Unit> = when (status) {
        TaskStatus.WAITING_APPROVAL -> save(taskId, TaskCheckpointStatus.WAITING_APPROVAL, cursor, requestId, toolName, detailCode, invocationId, manifestRef, evidenceCursor, receiptCursor)
        TaskStatus.COMPLETED -> save(taskId, TaskCheckpointStatus.COMPLETED, cursor, requestId, toolName, detailCode, invocationId, manifestRef, evidenceCursor, receiptCursor)
        TaskStatus.FAILED -> save(taskId, TaskCheckpointStatus.FAILED, cursor, requestId, toolName, detailCode, invocationId, manifestRef, evidenceCursor, receiptCursor)
        TaskStatus.CANCELLED -> save(taskId, TaskCheckpointStatus.CANCELLED, cursor, requestId, toolName, detailCode, invocationId, manifestRef, evidenceCursor, receiptCursor)
        TaskStatus.INTERRUPTED -> save(taskId, TaskCheckpointStatus.INTERRUPTED, cursor, requestId, toolName, detailCode, invocationId, manifestRef, evidenceCursor, receiptCursor)
        TaskStatus.IDLE, TaskStatus.RUNNING -> Result.failure(IllegalArgumentException("live task state is not checkpointable"))
    }

    fun load(taskId: String): TaskCheckpoint? {
        require(ID.matches(taskId)) { "taskId must be a bounded identifier" }
        return locked { latestForTask(readRows().values, taskId) }
    }

    fun loadAll(): List<TaskCheckpoint> = locked { readRows().values.sortedBy { it.updatedAtMs } }

    fun remove(taskId: String): Result<Unit> = runCatching {
        require(ID.matches(taskId)) { "taskId must be a bounded identifier" }
        locked {
            val rows = readRows().toMutableMap()
            if (rows.entries.removeAll { it.value.taskId == taskId }) atomicWrite(encode(rows.values))
        }
    }

    private fun validate(checkpoint: TaskCheckpoint) {
        require(ID.matches(checkpoint.taskId)) { "taskId must be a bounded identifier" }
        require(checkpoint.cursor >= 0L) { "cursor must be non-negative" }
        require(checkpoint.updatedAtMs >= 0L) { "updatedAtMs must be non-negative" }
        require(checkpoint.requestId == null || ID.matches(checkpoint.requestId)) { "requestId must be bounded" }
        require(checkpoint.runId == null || ID.matches(checkpoint.runId)) { "runId must be bounded" }
        require(checkpoint.ownerEpoch >= 0L) { "ownerEpoch must be non-negative" }
        require(checkpoint.invocationId == null || ID.matches(checkpoint.invocationId)) { "invocationId must be bounded" }
        require(checkpoint.manifestRef == null || HASH.matches(checkpoint.manifestRef)) { "manifestRef must be a SHA-256 hash" }
        require(checkpoint.evidenceCursor == null || checkpoint.evidenceCursor >= 0L) { "evidenceCursor must be non-negative" }
        require(checkpoint.receiptCursor == null || checkpoint.receiptCursor >= 0L) { "receiptCursor must be non-negative" }
        require(checkpoint.toolName == null || CODE.matches(checkpoint.toolName)) { "toolName must be bounded" }
        require(checkpoint.detailCode == null || CODE.matches(checkpoint.detailCode)) { "detailCode must be bounded" }
    }

    private fun isSafeTerminalRow(checkpoint: TaskCheckpoint): Boolean =
        checkpoint.status in setOf(
            TaskCheckpointStatus.COMPLETED,
            TaskCheckpointStatus.FAILED,
            TaskCheckpointStatus.CANCELLED,
        ) && checkpoint.detailCode !in setOf("execution_in_progress", "tool_result_unknown", "owner_review")

    private fun sameOwner(first: TaskCheckpoint, second: TaskCheckpoint): Boolean =
        first.runId == second.runId && first.ownerEpoch == second.ownerEpoch

    private fun checkpointKey(checkpoint: TaskCheckpoint): String =
        checkpoint.taskId + "\u0000" + (checkpoint.runId ?: "legacy")

    private fun latestForTask(rows: Collection<TaskCheckpoint>, taskId: String): TaskCheckpoint? =
        rows.asSequence().filter { it.taskId == taskId }.maxWithOrNull(
            compareBy<TaskCheckpoint> { it.updatedAtMs }
                .thenBy { it.ownerEpoch }
                .thenBy { it.runId.orEmpty() },
        )

    private fun monotonicTimestamp(candidate: Long, previous: Long): Long =
        maxOf(candidate.coerceAtLeast(0L), if (previous == Long.MAX_VALUE) Long.MAX_VALUE else previous + 1L)

    private fun readRows(): Map<String, TaskCheckpoint> {
        if (!file.isFile) return emptyMap()
        if (file.length() > MAX_FILE_BYTES) throw IllegalStateException("checkpoint file too large")
        val bytes = Files.readAllBytes(file.toPath())
        if (bytes.size > MAX_FILE_BYTES) throw IllegalStateException("checkpoint file too large")
        val result = linkedMapOf<String, TaskCheckpoint>()
        val lines = String(bytes, StandardCharsets.UTF_8).lineSequence().filter { it.isNotEmpty() }.toList()
        val header = lines.firstOrNull()
        val version = when (header) {
            HEADER_V1 -> 1
            HEADER_V2 -> 2
            HEADER_V3 -> 3
            HEADER_V4 -> 4
            HEADER_V5 -> 5
            else -> throw IllegalStateException("unsupported checkpoint version")
        }
        if (lines.size - 1 > MAX_ENTRIES) throw TaskCheckpointCapacityException()
        for (line in lines.drop(1)) {
            val fields = line.split('\t')
            val fieldCount = when (version) {
                1 -> FIELD_COUNT_V1
                2, 3 -> FIELD_COUNT_V3
                4 -> FIELD_COUNT_V4
                else -> FIELD_COUNT_V5
            }
            if (fields.size != fieldCount)
                throw IllegalStateException("invalid checkpoint row")
            val taskId = fields[0]
            val status = TaskCheckpointStatus.entries.firstOrNull { it.name == fields[1] }
                ?: throw IllegalStateException("invalid checkpoint status")
            val checkpoint = TaskCheckpoint(
                taskId = taskId,
                status = status,
                cursor = fields[2].toLongOrNull() ?: throw IllegalStateException("invalid cursor"),
                requestId = fields[3].ifEmpty { null },
                toolName = fields[4].ifEmpty { null },
                detailCode = fields[5].ifEmpty { null },
                updatedAtMs = fields[6].toLongOrNull() ?: throw IllegalStateException("invalid timestamp"),
                runId = if (version == 1) null else fields[7].ifEmpty { null },
                ownerEpoch = if (version == 1) 0L else fields[8].toLongOrNull()
                    ?: throw IllegalStateException("invalid owner epoch"),
                invocationId = if (version < 4) null else fields[9].ifEmpty { null },
                manifestRef = if (version < 5) null else fields[10].ifEmpty { null },
                evidenceCursor = if (version < 5) null else fields[11].ifEmpty { null }?.toLongOrNull()
                    ?: if (version < 5 || fields[11].isEmpty()) null else throw IllegalStateException("invalid evidence cursor"),
                receiptCursor = if (version < 5) null else fields[12].ifEmpty { null }?.toLongOrNull()
                    ?: if (version < 5 || fields[12].isEmpty()) null else throw IllegalStateException("invalid receipt cursor"),
            )
            validate(checkpoint)
            if (result.put(checkpointKey(checkpoint), checkpoint) != null) throw IllegalStateException("duplicate checkpoint")
        }
        return result
    }

    private fun encode(rows: Collection<TaskCheckpoint>): ByteArray {
        val text = buildString {
            val extended = rows.any { it.manifestRef != null || it.evidenceCursor != null || it.receiptCursor != null }
            append(if (extended) HEADER_V5 else HEADER_V4).append('\n')
            rows.sortedWith(compareBy<TaskCheckpoint> { it.taskId }.thenBy { it.updatedAtMs }.thenBy { it.runId.orEmpty() }).forEach { checkpoint ->
                append(checkpoint.taskId).append('\t')
                    .append(checkpoint.status.name).append('\t')
                    .append(checkpoint.cursor).append('\t')
                    .append(checkpoint.requestId.orEmpty()).append('\t')
                    .append(checkpoint.toolName.orEmpty()).append('\t')
                    .append(checkpoint.detailCode.orEmpty()).append('\t')
                    .append(checkpoint.updatedAtMs).append('\t')
                    .append(checkpoint.runId.orEmpty()).append('\t')
                    .append(checkpoint.ownerEpoch).append('\t')
                    .append(checkpoint.invocationId.orEmpty())
                    if (extended) {
                        append('\t').append(checkpoint.manifestRef.orEmpty())
                            .append('\t').append(checkpoint.evidenceCursor?.toString().orEmpty())
                            .append('\t').append(checkpoint.receiptCursor?.toString().orEmpty())
                    }
                    append('\n')
            }
        }
        return text.toByteArray(StandardCharsets.UTF_8)
    }

    private fun atomicWrite(bytes: ByteArray) {
        val parent = file.absoluteFile.parentFile ?: throw IllegalStateException("checkpoint parent missing")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) throw IllegalStateException("checkpoint parent missing")
        FileOutputStream(tempFile).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(tempFile.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun <T> locked(action: () -> T): T = synchronized(processLock) {
        val parent = file.absoluteFile.parentFile ?: File(".")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) throw IllegalStateException("checkpoint parent missing")
        RandomAccessFile(lockFile, "rw").use { handle ->
            handle.channel.lock().use { action() }
        }
    }

    companion object {
        private const val HEADER_V1 = "task-checkpoint-v1"
        private const val HEADER_V2 = "task-checkpoint-v2"
        private const val HEADER_V3 = "task-checkpoint-v3"
        private const val HEADER_V4 = "task-checkpoint-v4"
        private const val HEADER_V5 = "task-checkpoint-v5"
        private const val FIELD_COUNT_V1 = 7
        private const val FIELD_COUNT_V3 = 9
        private const val FIELD_COUNT_V4 = 10
        private const val FIELD_COUNT_V5 = 13
        private const val MAX_ENTRIES = 256
        private const val MAX_FILE_BYTES = 256 * 1024
        private val ID = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        private val CODE = Regex("^[A-Za-z0-9_.:-]{1,64}$")
        private val HASH = Regex("^[0-9a-f]{64}$")
        private val processLock = Any()
    }
}
