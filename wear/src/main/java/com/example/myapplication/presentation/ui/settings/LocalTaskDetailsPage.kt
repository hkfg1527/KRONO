package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import com.example.myapplication.R
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.runtime.localToolResultCheck
import com.example.myapplication.agent.runtime.ipc.RuntimeLinkPhase
import com.example.myapplication.agent.runtime.ipc.RuntimeWorkerClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun localTaskStatusLabel(status: TaskStatus): Int = when (status) {
    TaskStatus.IDLE -> R.string.settings_task_status_idle
    TaskStatus.RUNNING -> R.string.settings_task_status_running
    TaskStatus.WAITING_APPROVAL -> R.string.settings_task_status_waiting_approval
    TaskStatus.COMPLETED -> R.string.settings_task_status_completed
    TaskStatus.FAILED -> R.string.settings_task_status_failed
    TaskStatus.CANCELLED -> R.string.settings_task_status_cancelled
    TaskStatus.INTERRUPTED -> R.string.settings_task_status_interrupted
}

internal fun localTaskPhaseLabel(phase: LocalTaskLoopPhase): Int = when (phase) {
    LocalTaskLoopPhase.IDLE -> R.string.settings_task_phase_idle
    LocalTaskLoopPhase.RUNNING -> R.string.settings_task_phase_running
    LocalTaskLoopPhase.MODEL_THINKING -> R.string.settings_task_phase_model_thinking
    LocalTaskLoopPhase.TOOL_EXECUTING -> R.string.settings_task_phase_tool_executing
    LocalTaskLoopPhase.WAITING_APPROVAL -> R.string.settings_task_phase_waiting_approval
    LocalTaskLoopPhase.COMPLETED -> R.string.settings_task_phase_completed
    LocalTaskLoopPhase.FAILED -> R.string.settings_task_phase_failed
    LocalTaskLoopPhase.CANCELLED -> R.string.settings_task_phase_cancelled
    LocalTaskLoopPhase.INTERRUPTED -> R.string.settings_task_phase_interrupted
}

internal fun localTaskEvidenceLabel(evidence: LocalTaskEvidence): Int = when (evidence) {
    LocalTaskEvidence.NONE -> R.string.settings_task_evidence_none
    LocalTaskEvidence.REPORTED_OK -> R.string.settings_task_evidence_reported_ok
    LocalTaskEvidence.FAILED -> R.string.settings_task_evidence_failed
    LocalTaskEvidence.DECLINED -> R.string.settings_task_evidence_declined
    LocalTaskEvidence.NOT_RUN -> R.string.settings_task_evidence_not_run
    LocalTaskEvidence.UNKNOWN -> R.string.settings_task_evidence_unknown
}

@Composable
internal fun LocalTaskDetailsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val dependencies = remember(context) { RuntimeDependencies.from(context) }
    val controller = remember(dependencies) { dependencies.runtime }
    val nativeOwner = dependencies.nativeRuntimeOwner()
    val remote = controller as? RuntimeWorkerClient
    val workerPhase = remote?.linkPhase?.collectAsState()?.value
    val snapshot by controller.state.collectAsState()
    val sessionId = remember(controller) { snapshot.activeSessionId }
    val isCurrent = snapshot.activeSessionId == sessionId
    val task = snapshot.tasks[sessionId].takeIf { isCurrent }
    val history = snapshot.activeSession.history.takeIf { isCurrent }
    var unresolved by remember(sessionId, history) { mutableStateOf<Int?>(null) }
    LaunchedEffect(history) {
        if (history != null && history.isNotEmpty()) {
            unresolved = null
            unresolved = withContext(Dispatchers.Default) { localToolResultCheck(history) }
        } else {
            unresolved = 0
        }
    }
    val projection = remember(snapshot, sessionId, unresolved) {
        projectLocalTaskDetails(snapshot, sessionId, unresolved)
    }

    SettingsScreenScaffold(state = rememberTransformingLazyColumnState(), onBack = onBack) { _ ->
        item {
            ListHeader { Text(stringResource(R.string.settings_task_details)) }
        }
        item {
            LocalTaskStatusCard(projection)
        }
        if (workerPhase != null) {
            val label = when (workerPhase) {
                RuntimeLinkPhase.READY -> R.string.settings_task_worker_ready
                RuntimeLinkPhase.CONNECTING -> R.string.settings_task_worker_connecting
                RuntimeLinkPhase.OFFLINE -> R.string.settings_task_worker_offline
                RuntimeLinkPhase.REVOKED -> R.string.settings_runtime_access_revoked
            }
            item { LocalTaskInfoCard(stringResource(label)) }
            if (workerPhase == RuntimeLinkPhase.OFFLINE && remote != null) item {
                Button(modifier = Modifier.fillMaxWidth(), onClick = remote::refreshSnapshotOnly) {
                    Text(stringResource(R.string.settings_task_worker_refresh))
                }
            }
        }
        if (!projection.isCurrentSession) {
            item { LocalTaskInfoCard(stringResource(R.string.settings_task_changed)) }
        } else {
            item { LocalTaskInfoCard(stringResource(R.string.settings_task_check_policy)) }
            val count = projection.unconfirmedCount
            if (!projection.unconfirmedCountKnown) item {
                LocalTaskInfoCard(stringResource(R.string.settings_task_checking_history))
            } else if (count > 0) item {
                LocalTaskInfoCard(stringResource(R.string.settings_task_check_unknown, count))
            } else item {
                LocalTaskInfoCard(stringResource(R.string.settings_task_check_none))
            }
            if (projection.showStopAction && nativeOwner != null) item {
                Button(modifier = Modifier.fillMaxWidth(), onClick = {
                    nativeOwner.stopFromLocalDetails(sessionId, snapshot.tasks[sessionId]?.terminalOrder ?: 0L)
                }) { Text(stringResource(R.string.settings_task_stop)) }
            }
        }
        item {
            ListHeader { Text(stringResource(R.string.settings_task_attempt_title)) }
        }
        item { LocalTaskInfoCard(stringResource(R.string.settings_task_attempt_policy)) }
        val receipt = projection.modelAttempts
        if (receipt == null) item { LocalTaskInfoCard(stringResource(R.string.settings_task_attempt_unknown)) }
        else {
            val routes = listOf(R.string.settings_task_attempt_main to receipt.primary,
                R.string.settings_task_attempt_child to receipt.subAgent,
                R.string.settings_task_attempt_risk to receipt.riskNarration,
                R.string.settings_task_attempt_review to receipt.ownerReview,
                R.string.settings_task_attempt_worker to receipt.controlledWorker)
            for ((label, count) in routes) item(key = label) {
                LocalTaskInfoCard(stringResource(R.string.settings_task_attempt_count, stringResource(label), count.initial, count.retry))
            }
        }
    }
}

@Composable
internal fun LocalTaskStatusCard(projection: LocalTaskDetailsProjection) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(localTaskStatusLabel(projection.status)), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.settings_task_phase_value, stringResource(localTaskPhaseLabel(projection.loopPhase))))
            Text(stringResource(localTaskEvidenceLabel(projection.evidence)))
            if (projection.completedToolCount > 0 || projection.activeToolCount > 0) {
                Text(stringResource(
                    R.string.settings_task_tool_counts,
                    projection.activeToolCount,
                    projection.completedToolCount,
                ))
            }
            if (projection.evidenceIsCurrentHistoryOnly) {
                Text(stringResource(R.string.settings_task_evidence_current_only))
            } else if (projection.evidence != LocalTaskEvidence.NONE) {
                Text(stringResource(R.string.settings_task_evidence_runtime_only))
            }
            if (!projection.durableEvidenceExposed) {
                Text(stringResource(R.string.settings_task_evidence_not_durable))
            }
            if (projection.hasPendingApproval) {
                Text(stringResource(R.string.settings_task_approval_read_only))
            }
            if (projection.projectionLimited || projection.historyReadOnly || projection.historyRecoveryActive) {
                Text(stringResource(R.string.settings_task_projection_limited))
            }
        }
    }
}

@Composable
private fun LocalTaskInfoCard(text: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
    ) {
        Text(text)
    }
}
