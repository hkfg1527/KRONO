package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.wear.compose.material3.Button
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.runtime.localToolResultCheck
import com.example.myapplication.agent.runtime.ipc.RuntimeLinkPhase
import com.example.myapplication.agent.runtime.ipc.RuntimeWorkerClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun LocalTaskDetailsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val dependencies = remember(context) { RuntimeDependencies.from(context) }
    val controller = remember(dependencies) { dependencies.runtime }
    val nativeOwner = dependencies.nativeRuntimeOwner()
    val remote = controller as? RuntimeWorkerClient
    val phase = remote?.linkPhase?.collectAsState()?.value
    val snapshot by controller.state.collectAsState()
    val sessionId = remember(controller) { snapshot.activeSessionId }
    val isCurrent = snapshot.activeSessionId == sessionId
    val task = snapshot.tasks[sessionId].takeIf { isCurrent }
    val receipt = task?.agentState?.modelAttempts
    val history = snapshot.activeSession.history.takeIf { isCurrent }
    var unresolved by remember(sessionId, history) { mutableStateOf<Int?>(null) }
    LaunchedEffect(history) {
        if (history != null && history.isNotEmpty()) {
            unresolved = withContext(Dispatchers.Default) { localToolResultCheck(history) }
        }
    }
    SettingsScreenScaffold(state = rememberTransformingLazyColumnState(), onBack = onBack) { _ ->
        item { Text(stringResource(R.string.settings_task_details)) }
        if (phase != null) {
            val label = when (phase) {
                RuntimeLinkPhase.READY -> R.string.settings_task_worker_ready
                RuntimeLinkPhase.CONNECTING -> R.string.settings_task_worker_connecting
                RuntimeLinkPhase.OFFLINE -> R.string.settings_task_worker_offline
                RuntimeLinkPhase.REVOKED -> R.string.settings_runtime_access_revoked
            }
            item { Text(stringResource(label)) }
            if (phase == RuntimeLinkPhase.OFFLINE && remote != null) item {
                Button(modifier = Modifier.fillMaxWidth(), onClick = remote::refreshSnapshotOnly) {
                    Text(stringResource(R.string.settings_task_worker_refresh))
                }
            }
        }
        if (!isCurrent) {
            item { Text(stringResource(R.string.settings_task_changed)) }
        } else {
            item { Text(stringResource(R.string.settings_task_check_policy)) }
            val count = unresolved
            if (count != null && count > 0) item { Text(stringResource(R.string.settings_task_check_unknown, count)) }
            else item { Text(stringResource(R.string.settings_task_check_none)) }
            if (task?.isExecuting == true && nativeOwner != null) item {
                Button(modifier = Modifier.fillMaxWidth(), onClick = {
                    nativeOwner.stopFromLocalDetails(sessionId, task.terminalOrder)
                }) { Text(stringResource(R.string.settings_task_stop)) }
            }
        }
        item { Text(stringResource(R.string.settings_task_attempt_title)) }
        item { Text(stringResource(R.string.settings_task_attempt_policy)) }
        if (receipt == null) item { Text(stringResource(R.string.settings_task_attempt_unknown)) }
        else {
            val routes = listOf(R.string.settings_task_attempt_main to receipt.primary,
                R.string.settings_task_attempt_child to receipt.subAgent,
                R.string.settings_task_attempt_risk to receipt.riskNarration,
                R.string.settings_task_attempt_review to receipt.ownerReview,
                R.string.settings_task_attempt_worker to receipt.controlledWorker)
            for ((label, count) in routes) item(key = label) {
                Text(stringResource(R.string.settings_task_attempt_count, stringResource(label), count.initial, count.retry))
            }
        }
    }
}
