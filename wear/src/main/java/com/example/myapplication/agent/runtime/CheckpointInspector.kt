package com.example.myapplication.agent.runtime

import java.nio.charset.StandardCharsets

/** Dry-run GC classification for one [TaskCheckpoint]. */
enum class CheckpointGcCategory {
    KEEP_ACTIVE,
    KEEP_UNRESOLVED,
    KEEP_RECENT,
    SAFE_TO_PRUNE,
}

/**
 * Read-only comparison between two [TaskCheckpoint] snapshots.
 *
 * [receiptCursorPresent] only reports cursor presence; [independentlyVerified] is always
 * `false` because inspecting checkpoint fields never verifies the underlying durable ledger.
 */
data class CheckpointDiff(
    val leftTaskId: String,
    val rightTaskId: String,
    val statusChanged: Boolean,
    val leftStatus: TaskCheckpointStatus,
    val rightStatus: TaskCheckpointStatus,
    val ownerEpochChanged: Boolean,
    val leftOwnerEpoch: Long,
    val rightOwnerEpoch: Long,
    val ownerEpochDelta: Long,
    val leftCursor: Long,
    val rightCursor: Long,
    val cursorDelta: Long,
    val leftEvidenceCursorPresent: Boolean,
    val rightEvidenceCursorPresent: Boolean,
    val leftReceiptCursorPresent: Boolean,
    val rightReceiptCursorPresent: Boolean,
    val receiptCursorPresent: Boolean,
    val unresolvedInvocationsAdded: List<String>,
    val unresolvedInvocationsResolved: List<String>,
    val timestampDeltaMs: Long,
    val independentlyVerified: Boolean = false,
)

/** One dry-run classification entry produced by [CheckpointInspector.planStaleGc]. */
data class CheckpointGcEntry(
    val taskId: String,
    val runId: String?,
    val ownerEpoch: Long,
    val status: TaskCheckpointStatus,
    val updatedAtMs: Long,
    val category: CheckpointGcCategory,
    val reason: String,
    val estimatedBytes: Long,
    val receiptCursorPresent: Boolean,
    val independentlyVerified: Boolean = false,
)

/** Immutable dry-run GC plan over a checkpoint snapshot. Never mutates live stores. */
data class CheckpointGcPlan(
    val evaluatedAtMs: Long,
    val maxAgeMs: Long,
    val entries: List<CheckpointGcEntry>,
    val countsByCategory: Map<CheckpointGcCategory, Int>,
    val reclaimableCount: Int,
    val reclaimableBytesEst: Long,
    val dryRun: Boolean = true,
)

/**
 * Pure, read-only inspector for [TaskCheckpoint] snapshots (#70).
 *
 * Holds no store handle and never writes, prunes, or claims independent receipt verification.
 */
object CheckpointInspector {
    private val SAFE_TERMINAL_STATUSES = setOf(
        TaskCheckpointStatus.COMPLETED,
        TaskCheckpointStatus.FAILED,
        TaskCheckpointStatus.CANCELLED,
    )

    private val UNRESOLVED_DETAIL_CODES = setOf(
        "execution_in_progress",
        "tool_result_unknown",
        "owner_review",
    )

    /**
     * Compare two [TaskCheckpoint] snapshots.
     *
     * Optional [leftUnresolvedIds] / [rightUnresolvedIds] allow callers to supply full
     * invocation sets from `UnresolvedInvocationManifestStore`; when omitted, an invocationId
     * is treated as unresolved only when the checkpoint status or detailCode indicates open work.
     */
    fun diffCheckpoints(
        left: TaskCheckpoint,
        right: TaskCheckpoint,
        leftUnresolvedIds: Set<String>? = null,
        rightUnresolvedIds: Set<String>? = null,
    ): CheckpointDiff {
        val leftOpen = leftUnresolvedIds ?: inferredUnresolvedIds(left)
        val rightOpen = rightUnresolvedIds ?: inferredUnresolvedIds(right)
        val leftReceiptPresent = left.receiptCursor != null
        val rightReceiptPresent = right.receiptCursor != null
        return CheckpointDiff(
            leftTaskId = left.taskId,
            rightTaskId = right.taskId,
            statusChanged = left.status != right.status,
            leftStatus = left.status,
            rightStatus = right.status,
            ownerEpochChanged = left.ownerEpoch != right.ownerEpoch,
            leftOwnerEpoch = left.ownerEpoch,
            rightOwnerEpoch = right.ownerEpoch,
            ownerEpochDelta = right.ownerEpoch - left.ownerEpoch,
            leftCursor = left.cursor,
            rightCursor = right.cursor,
            cursorDelta = right.cursor - left.cursor,
            leftEvidenceCursorPresent = left.evidenceCursor != null,
            rightEvidenceCursorPresent = right.evidenceCursor != null,
            leftReceiptCursorPresent = leftReceiptPresent,
            rightReceiptCursorPresent = rightReceiptPresent,
            receiptCursorPresent = leftReceiptPresent || rightReceiptPresent,
            unresolvedInvocationsAdded = (rightOpen - leftOpen).sorted(),
            unresolvedInvocationsResolved = (leftOpen - rightOpen).sorted(),
            timestampDeltaMs = right.updatedAtMs - left.updatedAtMs,
            independentlyVerified = false,
        )
    }

    /**
     * Produce a deterministic dry-run GC plan.
     *
     * Active sessions, waiting-approval, recovery-required, interrupted, manifest-bearing, and
     * unresolved-invocation checkpoints are never categorized as [CheckpointGcCategory.SAFE_TO_PRUNE].
     */
    fun planStaleGc(
        checkpoints: List<TaskCheckpoint>,
        nowMs: Long,
        maxAgeMs: Long,
        activeSessionIds: Set<String>,
        unresolvedInvocationIds: Set<String> = emptySet(),
    ): CheckpointGcPlan {
        require(nowMs >= 0L) { "nowMs must be non-negative" }
        require(maxAgeMs >= 0L) { "maxAgeMs must be non-negative" }

        val ordered = checkpoints.sortedWith(
            compareBy<TaskCheckpoint> { it.taskId }
                .thenBy { it.updatedAtMs }
                .thenBy { it.runId.orEmpty() }
                .thenBy { it.ownerEpoch },
        )

        val entries = ordered.map { cp ->
            val (category, reason) = classify(cp, nowMs, maxAgeMs, activeSessionIds, unresolvedInvocationIds)
            CheckpointGcEntry(
                taskId = cp.taskId,
                runId = cp.runId,
                ownerEpoch = cp.ownerEpoch,
                status = cp.status,
                updatedAtMs = cp.updatedAtMs,
                category = category,
                reason = reason,
                estimatedBytes = estimateRowBytes(cp),
                receiptCursorPresent = cp.receiptCursor != null,
                independentlyVerified = false,
            )
        }

        val counts = CheckpointGcCategory.entries.associateWith { category ->
            entries.count { it.category == category }
        }
        val reclaimable = entries.filter { it.category == CheckpointGcCategory.SAFE_TO_PRUNE }

        return CheckpointGcPlan(
            evaluatedAtMs = nowMs,
            maxAgeMs = maxAgeMs,
            entries = entries,
            countsByCategory = counts,
            reclaimableCount = reclaimable.size,
            reclaimableBytesEst = reclaimable.sumOf { it.estimatedBytes },
            dryRun = true,
        )
    }

    /** Deterministic UTF-8 byte estimate matching `TaskCheckpointStore` TSV row layout. */
    fun estimateRowBytes(checkpoint: TaskCheckpoint): Long {
        val base = buildString {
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
            if (checkpoint.manifestRef != null ||
                checkpoint.evidenceCursor != null ||
                checkpoint.receiptCursor != null
            ) {
                append('\t').append(checkpoint.manifestRef.orEmpty())
                    .append('\t').append(checkpoint.evidenceCursor?.toString().orEmpty())
                    .append('\t').append(checkpoint.receiptCursor?.toString().orEmpty())
            }
            append('\n')
        }
        return base.toByteArray(StandardCharsets.UTF_8).size.toLong()
    }

    private fun classify(
        cp: TaskCheckpoint,
        nowMs: Long,
        maxAgeMs: Long,
        activeSessionIds: Set<String>,
        unresolvedInvocationIds: Set<String>,
    ): Pair<CheckpointGcCategory, String> {
        if (cp.taskId in activeSessionIds || (cp.runId != null && cp.runId in activeSessionIds)) {
            return CheckpointGcCategory.KEEP_ACTIVE to "session_active"
        }
        if (cp.status == TaskCheckpointStatus.WAITING_APPROVAL) {
            return CheckpointGcCategory.KEEP_UNRESOLVED to "waiting_approval"
        }
        if (cp.status == TaskCheckpointStatus.RECOVERY_REQUIRED) {
            return CheckpointGcCategory.KEEP_UNRESOLVED to "recovery_required"
        }
        if (cp.status == TaskCheckpointStatus.INTERRUPTED) {
            return CheckpointGcCategory.KEEP_UNRESOLVED to "interrupted_state"
        }
        if (cp.status !in SAFE_TERMINAL_STATUSES) {
            return CheckpointGcCategory.KEEP_UNRESOLVED to "non_terminal_state"
        }
        if (cp.detailCode in UNRESOLVED_DETAIL_CODES) {
            return CheckpointGcCategory.KEEP_UNRESOLVED to "unresolved_detail_code"
        }
        if (cp.manifestRef != null) {
            return CheckpointGcCategory.KEEP_UNRESOLVED to "unresolved_manifest_attached"
        }
        if (cp.invocationId != null && cp.invocationId in unresolvedInvocationIds) {
            return CheckpointGcCategory.KEEP_UNRESOLVED to "unresolved_invocation_id"
        }
        if (cp.updatedAtMs > nowMs || (nowMs - cp.updatedAtMs) < maxAgeMs) {
            return CheckpointGcCategory.KEEP_RECENT to "within_retention_window"
        }
        return CheckpointGcCategory.SAFE_TO_PRUNE to "stale_terminal_unreferenced"
    }

    private fun inferredUnresolvedIds(cp: TaskCheckpoint): Set<String> {
        val isOpen = cp.status !in SAFE_TERMINAL_STATUSES ||
            cp.detailCode in UNRESOLVED_DETAIL_CODES ||
            cp.manifestRef != null
        return if (isOpen && !cp.invocationId.isNullOrBlank()) setOf(cp.invocationId) else emptySet()
    }
}
