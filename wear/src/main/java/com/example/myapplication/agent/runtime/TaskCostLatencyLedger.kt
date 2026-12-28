package com.example.myapplication.agent.runtime

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.ceil

/**
 * Metadata-only execution cost and latency record for one completed task run.
 *
 * Intentionally excludes prompts, tool arguments, and model outputs.
 */
data class TaskRunMetric(
    val taskId: String,
    val modelId: String,
    val profileId: String,
    val inputTokensEst: Long,
    val outputTokensEst: Long,
    val modelCalls: Int,
    val retries: Int,
    val toolCalls: Int,
    val durationMs: Long,
    val stopReason: String,
    val completedAtMs: Long,
)

/**
 * Aggregated cost and latency metrics.
 *
 * Percentiles ([p50DurationMs], [p95DurationMs]) use the nearest-rank method over ascending
 * durations: `index = ceil(p / 100.0 * n) - 1`.
 */
data class CostLatencySummary(
    val runCount: Int,
    val totalInputTokensEst: Long,
    val totalOutputTokensEst: Long,
    val totalModelCalls: Int,
    val totalRetries: Int,
    val totalToolCalls: Int,
    val avgDurationMs: Double,
    val p50DurationMs: Long,
    val p95DurationMs: Long,
    val stopReasonCounts: Map<String, Int>,
)

/**
 * Thread-safe bounded ring ledger tracking per-task estimated token usage, retries, and latency.
 *
 * Supports optional atomic TSV file persistence without Android `org.json` dependencies.
 * Rejects negative counts/durations/timestamps via [IllegalArgumentException] and drops the
 * oldest entries once capacity ([maxRecords]) is exceeded.
 */
class TaskCostLatencyLedger(
    private val storageFile: File? = null,
    val maxRecords: Int = MAX_RECORDS,
) {
    init {
        require(maxRecords in 1..MAX_RECORDS) {
            "maxRecords must be in 1..$MAX_RECORDS, got $maxRecords"
        }
    }

    private val lock = Any()
    private val entries = ArrayDeque<TaskRunMetric>(maxRecords)

    init {
        if (storageFile != null) {
            loadFromDisk(storageFile)
        }
    }

    /** Validates and records [metric], evicting the oldest entry if already at [maxRecords]. */
    fun record(metric: TaskRunMetric) {
        val normalized = validateAndNormalize(metric)
        synchronized(lock) {
            while (entries.size >= maxRecords) {
                entries.removeFirst()
            }
            entries.addLast(normalized)
            storageFile?.let { persistLocked(it) }
        }
    }

    /** Returns all retained metrics in chronological (oldest-to-newest) order. */
    fun records(): List<TaskRunMetric> = synchronized(lock) {
        entries.toList()
    }

    /** Computes an aggregate summary across all retained task runs. */
    fun summary(): CostLatencySummary = synchronized(lock) {
        summarize(entries)
    }

    /** Computes per-model aggregate summaries sorted by `modelId`. */
    fun summaryByModel(): Map<String, CostLatencySummary> = synchronized(lock) {
        entries.groupBy { it.modelId }
            .toSortedMap()
            .mapValues { (_, group) -> summarize(group) }
    }

    /** Computes per-profile aggregate summaries sorted by `profileId`. */
    fun summaryByProfile(): Map<String, CostLatencySummary> = synchronized(lock) {
        entries.groupBy { it.profileId }
            .toSortedMap()
            .mapValues { (_, group) -> summarize(group) }
    }

    /** Clears all retained records and persists the empty ledger when backed by a file. */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            storageFile?.let { persistLocked(it) }
        }
    }

    private fun validateAndNormalize(metric: TaskRunMetric): TaskRunMetric {
        require(metric.taskId.isNotBlank()) { "taskId must not be blank" }
        require(metric.inputTokensEst >= 0L) { "inputTokensEst must be non-negative" }
        require(metric.outputTokensEst >= 0L) { "outputTokensEst must be non-negative" }
        require(metric.modelCalls >= 0) { "modelCalls must be non-negative" }
        require(metric.retries >= 0) { "retries must be non-negative" }
        require(metric.toolCalls >= 0) { "toolCalls must be non-negative" }
        require(metric.durationMs >= 0L) { "durationMs must be non-negative" }
        require(metric.completedAtMs >= 0L) { "completedAtMs must be non-negative" }
        return metric.copy(
            taskId = metric.taskId.trim().take(MAX_LABEL_LENGTH),
            modelId = metric.modelId.trim().ifEmpty { UNKNOWN_LABEL }.take(MAX_LABEL_LENGTH),
            profileId = metric.profileId.trim().ifEmpty { UNKNOWN_LABEL }.take(MAX_LABEL_LENGTH),
            stopReason = metric.stopReason.trim().ifEmpty { UNKNOWN_LABEL }.take(MAX_LABEL_LENGTH),
        )
    }

    private fun summarize(items: Collection<TaskRunMetric>): CostLatencySummary {
        if (items.isEmpty()) return EMPTY_SUMMARY
        var inputTokens = 0L
        var outputTokens = 0L
        var modelCalls = 0
        var retries = 0
        var toolCalls = 0
        var durationSum = 0.0
        val durations = LongArray(items.size)
        val stopCounts = LinkedHashMap<String, Int>()
        var idx = 0

        for (item in items) {
            inputTokens = safeAdd(inputTokens, item.inputTokensEst)
            outputTokens = safeAdd(outputTokens, item.outputTokensEst)
            modelCalls = safeAddInt(modelCalls, item.modelCalls)
            retries = safeAddInt(retries, item.retries)
            toolCalls = safeAddInt(toolCalls, item.toolCalls)
            durationSum += item.durationMs.toDouble()
            durations[idx++] = item.durationMs
            stopCounts[item.stopReason] = (stopCounts[item.stopReason] ?: 0) + 1
        }
        durations.sort()

        return CostLatencySummary(
            runCount = items.size,
            totalInputTokensEst = inputTokens,
            totalOutputTokensEst = outputTokens,
            totalModelCalls = modelCalls,
            totalRetries = retries,
            totalToolCalls = toolCalls,
            avgDurationMs = durationSum / items.size,
            p50DurationMs = nearestRank(durations, 50.0),
            p95DurationMs = nearestRank(durations, 95.0),
            stopReasonCounts = stopCounts.toSortedMap(),
        )
    }

    private fun nearestRank(sorted: LongArray, percentile: Double): Long {
        if (sorted.isEmpty()) return 0L
        val rank = ceil((percentile / 100.0) * sorted.size).toInt()
        val index = (rank - 1).coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }

    private fun safeAdd(a: Long, b: Long): Long =
        if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b

    private fun safeAddInt(a: Int, b: Int): Int =
        if (Int.MAX_VALUE - a < b) Int.MAX_VALUE else a + b

    private fun loadFromDisk(file: File) {
        if (!file.isFile) return
        if (file.length() > MAX_FILE_BYTES) return
        val lines = try {
            file.readLines(StandardCharsets.UTF_8)
        } catch (_: IOException) {
            return
        }
        if (lines.isEmpty() || lines[0] != HEADER_V1) return

        val parsed = ArrayList<TaskRunMetric>(minOf(lines.size - 1, maxRecords))
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue
            decodeLine(line)?.let { parsed.add(it) }
        }
        val start = (parsed.size - maxRecords).coerceAtLeast(0)
        synchronized(lock) {
            entries.clear()
            for (i in start until parsed.size) {
                entries.addLast(parsed[i])
            }
        }
    }

    private fun persistLocked(file: File) {
        val parent = file.absoluteFile.parentFile ?: throw IOException("Ledger parent directory missing")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Unable to create ledger directory: $parent")
        }
        val tempFile = File(parent, "${file.name}.tmp")
        val payload = buildString {
            append(HEADER_V1).append('\n')
            for (entry in entries) {
                append(escape(entry.taskId)).append('\t')
                    .append(escape(entry.modelId)).append('\t')
                    .append(escape(entry.profileId)).append('\t')
                    .append(entry.inputTokensEst).append('\t')
                    .append(entry.outputTokensEst).append('\t')
                    .append(entry.modelCalls).append('\t')
                    .append(entry.retries).append('\t')
                    .append(entry.toolCalls).append('\t')
                    .append(entry.durationMs).append('\t')
                    .append(escape(entry.stopReason)).append('\t')
                    .append(entry.completedAtMs).append('\n')
            }
        }.toByteArray(StandardCharsets.UTF_8)

        FileOutputStream(tempFile).use { output ->
            output.write(payload)
            output.fd.sync()
        }
        try {
            Files.move(
                tempFile.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tempFile.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun decodeLine(line: String): TaskRunMetric? {
        val fields = line.split('\t')
        if (fields.size != FIELD_COUNT_V1) return null
        val taskId = unescape(fields[0]) ?: return null
        val modelId = unescape(fields[1]) ?: return null
        val profileId = unescape(fields[2]) ?: return null
        val inputTokens = fields[3].toLongOrNull() ?: return null
        val outputTokens = fields[4].toLongOrNull() ?: return null
        val modelCalls = fields[5].toIntOrNull() ?: return null
        val retries = fields[6].toIntOrNull() ?: return null
        val toolCalls = fields[7].toIntOrNull() ?: return null
        val durationMs = fields[8].toLongOrNull() ?: return null
        val stopReason = unescape(fields[9]) ?: return null
        val completedAtMs = fields[10].toLongOrNull() ?: return null

        return try {
            validateAndNormalize(
                TaskRunMetric(
                    taskId = taskId,
                    modelId = modelId,
                    profileId = profileId,
                    inputTokensEst = inputTokens,
                    outputTokensEst = outputTokens,
                    modelCalls = modelCalls,
                    retries = retries,
                    toolCalls = toolCalls,
                    durationMs = durationMs,
                    stopReason = stopReason,
                    completedAtMs = completedAtMs,
                ),
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun escape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> if (ch.code < 0x20) append(' ') else append(ch)
            }
        }
    }

    private fun unescape(value: String): String? = buildString(value.length) {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\') {
                if (i + 1 >= value.length) return null
                when (value[i + 1]) {
                    '\\' -> append('\\')
                    't' -> append('\t')
                    'n' -> append('\n')
                    'r' -> append('\r')
                    else -> return null
                }
                i += 2
            } else {
                append(ch)
                i++
            }
        }
    }

    companion object {
        const val MAX_RECORDS = 200
        private const val HEADER_V1 = "task-cost-latency-v1"
        private const val FIELD_COUNT_V1 = 11
        private const val MAX_FILE_BYTES = 512 * 1024
        private const val MAX_LABEL_LENGTH = 128
        private const val UNKNOWN_LABEL = "unknown"

        private val EMPTY_SUMMARY = CostLatencySummary(
            runCount = 0,
            totalInputTokensEst = 0L,
            totalOutputTokensEst = 0L,
            totalModelCalls = 0,
            totalRetries = 0,
            totalToolCalls = 0,
            avgDurationMs = 0.0,
            p50DurationMs = 0L,
            p95DurationMs = 0L,
            stopReasonCounts = emptyMap(),
        )
    }
}
