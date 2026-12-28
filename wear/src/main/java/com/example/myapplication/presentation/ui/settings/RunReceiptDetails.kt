package com.example.myapplication.presentation.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import com.example.myapplication.R
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.AuditLogStore
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ToolInvocationOutcome
import com.example.myapplication.agent.ToolResult
import com.example.myapplication.agent.runtime.AgentRunIdentity
import com.example.myapplication.agent.runtime.TaskCheckpoint
import com.example.myapplication.agent.runtime.TaskCheckpointStatus
import com.example.myapplication.agent.runtime.ToolOutcomeAssessment
import com.example.myapplication.agent.runtime.ToolOutcomeStage
import com.example.myapplication.agent.runtime.ToolOutcomeVerifier
import com.example.myapplication.presentation.ui.ToolVisualMeta
import java.util.Locale

internal const val MAX_INVOCATION_EVIDENCE_ROWS = 20
internal const val INVOCATION_EVIDENCE_SUMMARY_TAG = "invocation_evidence_summary"
internal const val INVOCATION_EVIDENCE_ROW_TAG_PREFIX = "invocation_evidence_row_"

internal enum class InvocationEvidenceSource {
    LIVE_RESULT,
    HISTORY,
    SAVED_RECEIPT,
}

internal data class InvocationEvidenceRow(
    val toolName: String,
    val labelRes: Int?,
    val stage: ToolOutcomeStage,
    val verified: Boolean,
    val reason: String,
    val source: InvocationEvidenceSource,
    val isError: Boolean = false,
)

internal data class InvocationEvidenceSummary(
    val requested: Int = 0,
    val opened: Int = 0,
    val accepted: Int = 0,
    val succeeded: Int = 0,
    val failed: Int = 0,
    val unsupported: Int = 0,
    val unknown: Int = 0,
    val totalCount: Int = 0,
    val verifiedCount: Int = 0,
    val unverifiedCount: Int = 0,
)

internal data class SavedReceipt(
    val labelRes: Int,
    val outcome: ToolInvocationOutcome?,
    val toolName: String = "",
    val outcomeStage: ToolOutcomeStage = savedReceiptOutcomeStage(outcome),
    val verified: Boolean = false,
    val reason: String = savedReceiptReason(outcome),
)

internal data class SavedRunReceipts(
    val rows: List<SavedReceipt> = emptyList(),
    val checkpointTime: Long? = null,
    val failed: Boolean = false,
)

internal fun savedReceiptOutcomeStage(outcome: ToolInvocationOutcome?): ToolOutcomeStage = when (outcome) {
    null, ToolInvocationOutcome.UNKNOWN -> ToolOutcomeStage.UNKNOWN
    ToolInvocationOutcome.FAILED,
    ToolInvocationOutcome.DECLINED,
    ToolInvocationOutcome.NOT_RUN -> ToolOutcomeStage.FAILED
    ToolInvocationOutcome.NEEDS_USER_CONFIRMATION -> ToolOutcomeStage.REQUESTED
    // Durable REPORTED_OK without independent verification must stay ACCEPTED.
    ToolInvocationOutcome.REPORTED_OK -> ToolOutcomeStage.ACCEPTED
}

internal fun savedReceiptReason(outcome: ToolInvocationOutcome?): String = when (outcome) {
    null -> "missing_receipt"
    ToolInvocationOutcome.UNKNOWN -> "tool_result_unknown"
    ToolInvocationOutcome.FAILED -> "receipt_failed"
    ToolInvocationOutcome.DECLINED -> "receipt_declined"
    ToolInvocationOutcome.NOT_RUN -> "receipt_not_run"
    ToolInvocationOutcome.NEEDS_USER_CONFIRMATION -> "needs_user_confirmation"
    ToolInvocationOutcome.REPORTED_OK -> "receipt_reported_ok_unverified"
}

internal fun safeEvidenceToolName(raw: String): String = raw.trim()
    .filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' || it == ':' }
    .take(64)
    .ifEmpty { "unknown_tool" }

internal fun safeEvidenceReason(raw: String): String = raw.trim()
    .lowercase(Locale.ROOT)
    .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
    .take(48)
    .ifEmpty { "unknown_outcome" }

internal fun savedRunReceipts(
    sessionId: String,
    checkpoint: TaskCheckpoint?,
    audit: AuditLogStore,
): SavedRunReceipts {
    // Approval checkpoints use the approval ID, not the model turn request ID.
    if (checkpoint == null || checkpoint.taskId != sessionId ||
        checkpoint.status == TaskCheckpointStatus.WAITING_APPROVAL) return SavedRunReceipts()
    val run = checkpoint.runId ?: return SavedRunReceipts()
    val request = checkpoint.requestId ?: return SavedRunReceipts()
    val reports = audit.runReports(AgentRunIdentity(run, request, checkpoint.ownerEpoch))
    return SavedRunReceipts(
        rows = reports.map {
            val safeToolName = safeEvidenceToolName(it.toolName)
            SavedReceipt(
                labelRes = ToolVisualMeta.resolve(safeToolName).displayNameRes ?: R.string.run_receipt_other,
                outcome = it.outcome,
                toolName = safeToolName,
                outcomeStage = savedReceiptOutcomeStage(it.outcome),
                verified = false,
                reason = savedReceiptReason(it.outcome),
            )
        },
        checkpointTime = checkpoint.updatedAtMs,
    )
}

internal fun buildInvocationEvidenceRows(
    history: List<ChatMessage>,
    completedToolResults: List<ToolResult>,
    savedReceipts: List<SavedReceipt> = emptyList(),
): List<InvocationEvidenceRow> {
    val rows = ArrayList<InvocationEvidenceRow>(MAX_INVOCATION_EVIDENCE_ROWS)
    val seenCallIds = HashSet<String>()

    for (result in completedToolResults.asReversed()) {
        if (rows.size >= MAX_INVOCATION_EVIDENCE_ROWS) break
        if (result.toolCallId.isNotBlank() && !seenCallIds.add(result.toolCallId)) continue
        val toolName = safeEvidenceToolName(result.toolName)
        val assessment = ToolOutcomeVerifier.assess(toolName, result.output)
        rows += InvocationEvidenceRow(
            toolName = toolName,
            labelRes = ToolVisualMeta.resolve(toolName).displayNameRes,
            stage = assessment.stage,
            verified = assessment.verified,
            reason = safeEvidenceReason(assessment.reason),
            source = InvocationEvidenceSource.LIVE_RESULT,
            isError = result.isError,
        )
    }

    for (message in history.asReversed()) {
        if (rows.size >= MAX_INVOCATION_EVIDENCE_ROWS) break
        if (message.role != AgentRole.TOOL) continue
        val callId = message.toolCallId.orEmpty()
        if (callId.isNotBlank() && !seenCallIds.add(callId)) continue
        val toolName = safeEvidenceToolName(message.name.orEmpty())
        val assessment = ToolOutcomeVerifier.assess(toolName, message.content.orEmpty())
        rows += InvocationEvidenceRow(
            toolName = toolName,
            labelRes = ToolVisualMeta.resolve(toolName).displayNameRes,
            stage = assessment.stage,
            verified = assessment.verified,
            reason = safeEvidenceReason(assessment.reason),
            source = InvocationEvidenceSource.HISTORY,
            isError = message.toolError,
        )
    }

    for (receipt in savedReceipts) {
        if (rows.size >= MAX_INVOCATION_EVIDENCE_ROWS) break
        val toolName = safeEvidenceToolName(receipt.toolName)
        val labelRes = if (receipt.toolName.isNotBlank()) {
            ToolVisualMeta.resolve(toolName).displayNameRes ?: receipt.labelRes
        } else {
            receipt.labelRes
        }
        rows += InvocationEvidenceRow(
            toolName = toolName,
            labelRes = labelRes,
            stage = savedReceiptOutcomeStage(receipt.outcome),
            verified = false,
            reason = safeEvidenceReason(receipt.reason.ifBlank { savedReceiptReason(receipt.outcome) }),
            source = InvocationEvidenceSource.SAVED_RECEIPT,
            isError = receipt.outcome == ToolInvocationOutcome.FAILED ||
                receipt.outcome == ToolInvocationOutcome.DECLINED ||
                receipt.outcome == ToolInvocationOutcome.NOT_RUN,
        )
    }

    return rows
}

internal fun summarizeInvocationEvidence(rows: List<InvocationEvidenceRow>): InvocationEvidenceSummary {
    val summary = ToolOutcomeVerifier.summarize(
        rows.map { ToolOutcomeAssessment(it.toolName, it.stage, it.verified, it.reason) },
    )
    return InvocationEvidenceSummary(
        requested = summary.optInt(ToolOutcomeStage.REQUESTED.wire, 0),
        opened = summary.optInt(ToolOutcomeStage.OPENED.wire, 0),
        accepted = summary.optInt(ToolOutcomeStage.ACCEPTED.wire, 0),
        succeeded = summary.optInt(ToolOutcomeStage.SUCCEEDED.wire, 0),
        failed = summary.optInt(ToolOutcomeStage.FAILED.wire, 0),
        unsupported = summary.optInt(ToolOutcomeStage.UNSUPPORTED.wire, 0),
        unknown = summary.optInt(ToolOutcomeStage.UNKNOWN.wire, 0),
        totalCount = summary.optInt("total_count", rows.size),
        verifiedCount = summary.optInt("verified_count", 0),
        unverifiedCount = summary.optInt("unverified_count", 0),
    )
}

internal fun isChineseLocale(context: Context): Boolean {
    val configuration = context.resources.configuration
    val locale = if (!configuration.locales.isEmpty) configuration.locales[0] else Locale.getDefault()
    return locale.language.equals("zh", ignoreCase = true)
}

internal fun compactInvocationStageLabel(stage: ToolOutcomeStage, isZh: Boolean): String = when (stage) {
    ToolOutcomeStage.REQUESTED -> if (isZh) "已请求" else "Requested"
    ToolOutcomeStage.OPENED -> if (isZh) "已打开" else "Opened"
    ToolOutcomeStage.ACCEPTED -> if (isZh) "已受理" else "Accepted"
    ToolOutcomeStage.SUCCEEDED -> if (isZh) "已完成" else "Succeeded"
    ToolOutcomeStage.FAILED -> if (isZh) "失败" else "Failed"
    ToolOutcomeStage.UNSUPPORTED -> if (isZh) "不支持" else "Unsupported"
    ToolOutcomeStage.UNKNOWN -> if (isZh) "未知" else "Unknown"
}

internal fun invocationStageLabel(stage: ToolOutcomeStage, isZh: Boolean): String = when (stage) {
    ToolOutcomeStage.REQUESTED -> if (isZh) "已请求 (requested)" else "Requested (requested)"
    ToolOutcomeStage.OPENED -> if (isZh) "已打开 (opened)" else "Opened (opened)"
    ToolOutcomeStage.ACCEPTED -> if (isZh) "已受理 (accepted)" else "Accepted (accepted)"
    ToolOutcomeStage.SUCCEEDED -> if (isZh) "已完成 (succeeded)" else "Succeeded (succeeded)"
    ToolOutcomeStage.FAILED -> if (isZh) "失败 (failed)" else "Failed (failed)"
    ToolOutcomeStage.UNSUPPORTED -> if (isZh) "不支持 (unsupported)" else "Unsupported (unsupported)"
    ToolOutcomeStage.UNKNOWN -> if (isZh) "未知 (unknown)" else "Unknown (unknown)"
}

internal fun invocationVerifiedLabel(verified: Boolean, isZh: Boolean): String =
    if (verified) {
        if (isZh) "已核验" else "Verified"
    } else {
        if (isZh) "未核验" else "Unverified"
    }

internal fun safeNextStepHint(stage: ToolOutcomeStage, verified: Boolean, isZh: Boolean): String = when (stage) {
    ToolOutcomeStage.UNKNOWN -> if (isZh) {
        "不要盲目重放；重试前先检查目标状态。"
    } else {
        "Do not replay blindly; inspect target state before retrying."
    }
    ToolOutcomeStage.OPENED,
    ToolOutcomeStage.REQUESTED -> if (isZh) {
        "请在系统应用中确认最终结果。"
    } else {
        "Confirm in system app."
    }
    ToolOutcomeStage.ACCEPTED -> if (isZh) {
        "请求已受理但未独立核验；请先查看目标状态再决定是否重试。"
    } else {
        "Accepted without independent verification; inspect target state before retrying."
    }
    ToolOutcomeStage.FAILED -> if (isZh) {
        "请检查权限、网络或相关设置后再决定是否重试。"
    } else {
        "Check permissions/settings before retrying."
    }
    ToolOutcomeStage.UNSUPPORTED -> if (isZh) {
        "当前设备或权限不支持此能力；请检查权限或设置。"
    } else {
        "Check permissions/settings; this capability is unavailable here."
    }
    ToolOutcomeStage.SUCCEEDED -> if (verified) {
        if (isZh) {
            "已按结构化回执记录完成；如需确认外部影响请查看目标应用。"
        } else {
            "Structured receipt recorded completion; check the target app for external effects."
        }
    } else {
        if (isZh) {
            "结果尚未独立核验；请核对目标应用状态。"
        } else {
            "Result is not independently verified; check the target app."
        }
    }
}

@Composable
internal fun InvocationEvidenceSummaryCard(
    summary: InvocationEvidenceSummary,
    receiptCursorPresent: Boolean? = null,
    modifier: Modifier = Modifier,
) {
    val isZh = isChineseLocale(LocalContext.current)
    val cursorNote = when {
        receiptCursorPresent == true && isZh ->
            "已记录持久游标，但游标存在不等于独立核验；仅展示脱敏证据，不提供重放。"
        receiptCursorPresent == true ->
            "Durable cursor recorded, but cursor existence != independent verification. Redacted evidence only; no replay."
        isZh ->
            "游标存在不等于独立核验；仅展示脱敏证据，不提供重放。"
        else ->
            "Cursor existence != independent verification. Redacted evidence only; no replay."
    }
    Card(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = SettingsLayout.RowMinHeight)
            .testTag(INVOCATION_EVIDENCE_SUMMARY_TAG),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CardHeaderRow(
                iconRes = R.drawable.ic_m3_shield_24,
                title = if (isZh) "调用证据摘要" else "Invocation evidence summary",
                iconTint = MaterialTheme.colorScheme.primary,
                titleColor = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                iconSize = 18.dp,
            )
            if (summary.totalCount > 0) {
                val activeCount = summary.requested + summary.opened + summary.accepted
                val failedCount = summary.failed + summary.unsupported
                ProportionalBreakdownBar(
                    segments = listOf(
                        BarSegment(summary.verifiedCount, MaterialTheme.colorScheme.primary),
                        BarSegment(activeCount, MaterialTheme.colorScheme.tertiary),
                        BarSegment(failedCount, MaterialTheme.colorScheme.error),
                        BarSegment(summary.unknown, MaterialTheme.colorScheme.outlineVariant),
                    ),
                )
            }
            Text(
                text = if (isZh) {
                    "总计 ${summary.totalCount} · 已核验 ${summary.verifiedCount} · 未核验 ${summary.unverifiedCount}"
                } else {
                    "Total ${summary.totalCount} · Verified ${summary.verifiedCount} · Unverified ${summary.unverifiedCount}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "${ToolOutcomeStage.REQUESTED.wire} ${summary.requested} · " +
                    "${ToolOutcomeStage.OPENED.wire} ${summary.opened} · " +
                    "${ToolOutcomeStage.ACCEPTED.wire} ${summary.accepted} · " +
                    "${ToolOutcomeStage.SUCCEEDED.wire} ${summary.succeeded} · " +
                    "${ToolOutcomeStage.FAILED.wire} ${summary.failed} · " +
                    "${ToolOutcomeStage.UNSUPPORTED.wire} ${summary.unsupported} · " +
                    "${ToolOutcomeStage.UNKNOWN.wire} ${summary.unknown}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = cursorNote,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun InvocationEvidenceCard(
    row: InvocationEvidenceRow,
    ordinal: Int,
    modifier: Modifier = Modifier,
) {
    val isZh = isChineseLocale(LocalContext.current)
    val displayName = row.labelRes?.let { stringResource(it) } ?: row.toolName
    val stageColor = when (row.stage) {
        ToolOutcomeStage.FAILED,
        ToolOutcomeStage.UNSUPPORTED,
        ToolOutcomeStage.UNKNOWN -> MaterialTheme.colorScheme.error
        ToolOutcomeStage.SUCCEEDED -> if (row.verified) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
        ToolOutcomeStage.REQUESTED,
        ToolOutcomeStage.OPENED,
        ToolOutcomeStage.ACCEPTED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val stageIcon = when (row.stage) {
        ToolOutcomeStage.FAILED,
        ToolOutcomeStage.UNSUPPORTED,
        ToolOutcomeStage.UNKNOWN -> R.drawable.ic_m3_warning_24
        ToolOutcomeStage.SUCCEEDED -> if (row.verified) R.drawable.ic_m3_verified_24 else R.drawable.ic_m3_history_24
        ToolOutcomeStage.REQUESTED,
        ToolOutcomeStage.OPENED,
        ToolOutcomeStage.ACCEPTED -> R.drawable.ic_m3_history_24
    }
    TitleCard(
        title = {
            CardHeaderRow(
                iconRes = stageIcon,
                title = stringResource(R.string.run_receipt_item, ordinal, displayName),
                iconTint = stageColor,
                titleColor = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                iconSize = 18.dp,
            )
        },
        subtitle = {
            Text(
                text = "${invocationStageLabel(row.stage, isZh)} · ${invocationVerifiedLabel(row.verified, isZh)}",
                style = MaterialTheme.typography.labelSmall,
                color = stageColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (isZh) "原因：${row.reason}" else "Reason: ${row.reason}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = safeNextStepHint(row.stage, row.verified, isZh),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = SettingsLayout.RowMinHeight)
            .testTag("$INVOCATION_EVIDENCE_ROW_TAG_PREFIX$ordinal"),
    )
}

@Composable
internal fun SavedReceiptCard(row: SavedReceipt, ordinal: Int) {
    val isZh = isChineseLocale(LocalContext.current)
    val stage = savedReceiptOutcomeStage(row.outcome)
    val verified = false
    val reason = safeEvidenceReason(row.reason.ifBlank { savedReceiptReason(row.outcome) })
    val result = when (row.outcome) {
        null -> R.string.run_receipt_pending
        ToolInvocationOutcome.UNKNOWN -> R.string.settings_task_evidence_unknown
        ToolInvocationOutcome.NOT_RUN -> R.string.settings_task_evidence_not_run
        ToolInvocationOutcome.REPORTED_OK -> R.string.settings_task_evidence_reported_ok
        ToolInvocationOutcome.FAILED -> R.string.settings_task_evidence_failed
        ToolInvocationOutcome.DECLINED -> R.string.settings_task_evidence_declined
        ToolInvocationOutcome.NEEDS_USER_CONFIRMATION -> R.string.run_receipt_confirmation
    }
    val stageColor = when (stage) {
        ToolOutcomeStage.FAILED,
        ToolOutcomeStage.UNSUPPORTED,
        ToolOutcomeStage.UNKNOWN -> MaterialTheme.colorScheme.error
        ToolOutcomeStage.SUCCEEDED,
        ToolOutcomeStage.REQUESTED,
        ToolOutcomeStage.OPENED,
        ToolOutcomeStage.ACCEPTED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val stageIcon = when (stage) {
        ToolOutcomeStage.FAILED,
        ToolOutcomeStage.UNSUPPORTED,
        ToolOutcomeStage.UNKNOWN -> R.drawable.ic_m3_warning_24
        else -> R.drawable.ic_m3_history_24
    }
    TitleCard(
        title = {
            CardHeaderRow(
                iconRes = stageIcon,
                title = stringResource(R.string.run_receipt_item, ordinal, stringResource(row.labelRes)),
                iconTint = stageColor,
                titleColor = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                iconSize = 18.dp,
            )
        },
        subtitle = {
            Text(
                text = "${invocationStageLabel(stage, isZh)} · ${invocationVerifiedLabel(verified, isZh)}",
                style = MaterialTheme.typography.labelSmall,
                color = stageColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(result),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = if (isZh) "原因：$reason" else "Reason: $reason",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = safeNextStepHint(stage, verified, isZh),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SettingsLayout.RowMinHeight),
    )
}
