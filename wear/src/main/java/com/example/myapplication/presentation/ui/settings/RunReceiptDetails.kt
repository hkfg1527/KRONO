package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.AuditLogStore
import com.example.myapplication.agent.ToolInvocationOutcome
import com.example.myapplication.agent.runtime.AgentRunIdentity
import com.example.myapplication.agent.runtime.TaskCheckpoint
import com.example.myapplication.agent.runtime.TaskCheckpointStatus
import com.example.myapplication.presentation.ui.ToolVisualMeta

internal data class SavedReceipt(val labelRes: Int, val outcome: ToolInvocationOutcome?)
internal data class SavedRunReceipts(
    val rows: List<SavedReceipt> = emptyList(),
    val checkpointTime: Long? = null,
    val failed: Boolean = false,
)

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
            SavedReceipt(ToolVisualMeta.resolve(it.toolName).displayNameRes ?: R.string.run_receipt_other, it.outcome)
        },
        checkpointTime = checkpoint.updatedAtMs,
    )
}

@Composable
internal fun SavedReceiptCard(row: SavedReceipt, ordinal: Int) {
    val result = when (row.outcome) {
        null -> R.string.run_receipt_pending
        ToolInvocationOutcome.UNKNOWN -> R.string.settings_task_evidence_unknown
        ToolInvocationOutcome.NOT_RUN -> R.string.settings_task_evidence_not_run
        ToolInvocationOutcome.REPORTED_OK -> R.string.settings_task_evidence_reported_ok
        ToolInvocationOutcome.FAILED -> R.string.settings_task_evidence_failed
        ToolInvocationOutcome.DECLINED -> R.string.settings_task_evidence_declined
        ToolInvocationOutcome.NEEDS_USER_CONFIRMATION -> R.string.run_receipt_confirmation
    }
    Card(modifier = Modifier.fillMaxWidth(), contentPadding = SettingsLayout.RowContentPadding) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.run_receipt_item, ordinal, stringResource(row.labelRes)),
                style = MaterialTheme.typography.titleSmall)
            Text(stringResource(result), style = MaterialTheme.typography.bodySmall)
        }
    }
}
