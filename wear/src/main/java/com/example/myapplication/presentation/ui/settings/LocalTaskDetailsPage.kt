package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.FilledTonalButton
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
import com.example.myapplication.agent.runtime.TaskCheckpoint
import com.example.myapplication.agent.runtime.TaskCheckpointStatus
import com.example.myapplication.agent.runtime.localToolResultCheck
import com.example.myapplication.agent.runtime.ipc.RuntimeLinkPhase
import com.example.myapplication.agent.runtime.ipc.RuntimeWorkerClient
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val BYTES_PER_MIB = 1024L * 1024L

internal data class CheckpointSummary(
    val total: Int = 0,
    val recoveryRequired: Int = 0,
    val waitingApproval: Int = 0,
    val interrupted: Int = 0,
    val failed: Boolean = false,
)

internal data class DeviceResourceSummary(
    val ramAvailableMb: Long? = null,
    val ramTotalMb: Long? = null,
    val lowMemory: Boolean? = null,
    val storageFreeMb: Long? = null,
    val storageTotalMb: Long? = null,
    val batteryPercent: Int? = null,
    val batteryTempC: Double? = null,
    val charging: Boolean? = null,
    val powerSave: Boolean? = null,
    val failed: Boolean = false,
)

internal fun summarizeTaskCheckpoints(checkpoints: List<TaskCheckpoint>): CheckpointSummary =
    CheckpointSummary(
        total = checkpoints.size,
        recoveryRequired = checkpoints.count { it.status == TaskCheckpointStatus.RECOVERY_REQUIRED },
        waitingApproval = checkpoints.count { it.status == TaskCheckpointStatus.WAITING_APPROVAL },
        interrupted = checkpoints.count { it.status == TaskCheckpointStatus.INTERRUPTED },
    )

internal fun parseDeviceResourceSummary(json: JSONObject): DeviceResourceSummary =
    DeviceResourceSummary(
        ramAvailableMb = json.optNullableLong("ram_available_bytes")?.takeIf { it >= 0L }?.div(BYTES_PER_MIB),
        ramTotalMb = json.optNullableLong("ram_total_bytes")?.takeIf { it > 0L }?.div(BYTES_PER_MIB),
        lowMemory = json.optNullableBoolean("low_memory"),
        storageFreeMb = json.optNullableLong("storage_free_bytes")?.takeIf { it >= 0L }?.div(BYTES_PER_MIB),
        storageTotalMb = json.optNullableLong("storage_total_bytes")?.takeIf { it > 0L }?.div(BYTES_PER_MIB),
        batteryPercent = json.optNullableInt("battery_level_percent")?.takeIf { it in 0..100 },
        batteryTempC = json.optNullableDouble("battery_temperature_celsius"),
        charging = json.optNullableBoolean("is_charging"),
        powerSave = json.optNullableBoolean("system_power_save"),
    )

private fun JSONObject.optNullableLong(key: String): Long? =
    if (!has(key) || isNull(key)) null else opt(key)?.let { (it as? Number)?.toLong() }

private fun JSONObject.optNullableInt(key: String): Int? =
    if (!has(key) || isNull(key)) null else opt(key)?.let { (it as? Number)?.toInt() }

private fun JSONObject.optNullableDouble(key: String): Double? =
    if (!has(key) || isNull(key)) null else opt(key)?.let { (it as? Number)?.toDouble() }

private fun JSONObject.optNullableBoolean(key: String): Boolean? =
    if (!has(key) || isNull(key)) null else opt(key) as? Boolean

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
    val isZh = isChineseLocale(context)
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
    var resourceRefreshTick by remember { mutableStateOf(0) }
    var selection by remember(sessionId) { mutableStateOf(EvidenceSelection()) }
    var ranking by remember(sessionId) { mutableStateOf(false) }
    var timeline by remember { mutableStateOf(false) }
    var retryRank by remember { mutableStateOf(false) }
    var points by remember { mutableStateOf(emptyList<TaskCheckpoint>()) }
    var checkpointSummary by remember(dependencies, sessionId) { mutableStateOf<CheckpointSummary?>(null) }
    LaunchedEffect(dependencies, sessionId, task?.terminalOrder, resourceRefreshTick) {
        val result = withContext(Dispatchers.IO) {
            runCatching { dependencies.taskCheckpoints.loadAll().sortedByDescending { it.updatedAtMs } }
        }
        points = result.getOrDefault(emptyList())
        checkpointSummary = if (result.isFailure) CheckpointSummary(failed = true) else summarizeTaskCheckpoints(points)
    }
    var showReceipts by remember(sessionId, isCurrent) { mutableStateOf(false) }
    var receipts by remember(sessionId, showReceipts, task?.terminalOrder, resourceRefreshTick) {
        mutableStateOf<SavedRunReceipts?>(null)
    }
    LaunchedEffect(showReceipts, sessionId, task?.terminalOrder, resourceRefreshTick) {
        if (showReceipts && isCurrent) {
            receipts = withContext(Dispatchers.IO) {
                runCatching {
                    val saved = dependencies.taskCheckpoints.load(sessionId)
                    savedRunReceipts(sessionId, saved, dependencies.auditLogStore)
                }.getOrElse { SavedRunReceipts(failed = true) }
            }
        }
    }
    val completedToolResults = task?.agentState?.completedToolResults.orEmpty()
    // Durable receipts lack live call IDs. Keep their independent list out of live counts.
    var invocationEvidence by remember(sessionId) {
        mutableStateOf<Pair<List<InvocationEvidenceRow>, InvocationEvidenceSummary>?>(null)
    }
    LaunchedEffect(isCurrent, history, completedToolResults) {
        if (!isCurrent) {
            invocationEvidence = emptyList<InvocationEvidenceRow>() to InvocationEvidenceSummary()
        } else {
            invocationEvidence = withContext(Dispatchers.Default) {
                val rows = buildInvocationEvidenceRows(
                    history = history.orEmpty(),
                    completedToolResults = completedToolResults,
                )
                rows to summarizeInvocationEvidence(rows)
            }
        }
    }
    var resourceSummary by remember(dependencies) { mutableStateOf<DeviceResourceSummary?>(null) }
    var baseline by remember { mutableStateOf<DeviceResourceSummary?>(null) }
    var refreshingResources by remember { mutableStateOf(false) }
    LaunchedEffect(dependencies, resourceRefreshTick) {
        refreshingResources = true
        resourceSummary = withContext(Dispatchers.IO) {
            runCatching { parseDeviceResourceSummary(dependencies.currentResourceMonitorResult()) }
                .getOrElse { DeviceResourceSummary(failed = true) }
        }
        if (baseline == null) baseline = resourceSummary?.takeUnless { it.failed }
        refreshingResources = false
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
                    InlineIconLabel(
                        iconRes = R.drawable.ic_m3_refresh_24,
                        label = stringResource(R.string.settings_task_worker_refresh),
                    )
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
                }) {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_m3_stop_24,
                        label = stringResource(R.string.settings_task_stop),
                    )
                }
            }
            item(key = "invocation-evidence-header") {
                ListHeader {
                    Text(if (isZh) "调用证据" else "Invocation evidence")
                }
            }
            val evidenceState = invocationEvidence
            if (evidenceState == null) {
                item(key = "invocation-evidence-loading") {
                    LocalTaskInfoCard(stringResource(R.string.settings_task_checking_history))
                }
            } else {
                val (allRows, summary) = evidenceState
                val visible = selection.select(allRows)
                item(key = "invocation-evidence-summary") {
                    InvocationEvidenceSummaryCard(summary = summary,
                        receiptCursorPresent = points.firstOrNull { it.taskId == sessionId }?.receiptCursor != null)
                }
                if (allRows.isNotEmpty()) {
                    item {
                        BentoActionPair(
                            leftIconRes = R.drawable.ic_m3_sort_24,
                            leftLabel = if (ranking) (if (isZh) "收起排行" else "Hide tools") else (if (isZh) "工具排行" else "By tool"),
                            rightIconRes = R.drawable.ic_m3_warning_24,
                            rightLabel = if (selection.onlyProblems) (if (isZh) "取消核查" else "All results") else (if (isZh) "待核查" else "Review"),
                            onLeft = { ranking = !ranking },
                            onRight = { selection = selection.copy(onlyProblems = !selection.onlyProblems) },
                            rightIconTint = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    if (ranking) for (g in rankEvidence(allRows)) item(key = "tool-" + g.name) {
                        FilledTonalButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { selection = EvidenceSelection(tool = g.name); ranking = false },
                            label = { Text(g.name + " · " + g.count) },
                            secondaryLabel = {
                                Text(if (isZh) "失败或不支持 ${g.failures} · 未核验 ${g.unverified}"
                                    else "${g.failures} failed/unsupported · ${g.unverified} unverified")
                            },
                        )
                    }
                    item {
                        val sources = listOf(null, InvocationEvidenceSource.LIVE_RESULT, InvocationEvidenceSource.HISTORY)
                        val source = when (selection.source) {
                            InvocationEvidenceSource.HISTORY -> if (isZh) "历史" else "History"
                            InvocationEvidenceSource.LIVE_RESULT -> if (isZh) "实时" else "Live"
                            else -> if (isZh) "全部来源" else "Sources"
                        }
                        val stages = listOf(null) + allRows.map { it.stage }.distinct()
                        val fullStageLabel = selection.stage?.let { invocationStageLabel(it, isZh) }
                            ?: if (isZh) "全部阶段" else "Stages"
                        val compactStageLabel = selection.stage?.let { compactInvocationStageLabel(it, isZh) }
                            ?: if (isZh) "全部阶段" else "Stages"
                        BentoActionPair(
                            leftIconRes = R.drawable.ic_m3_filter_24,
                            leftLabel = source,
                            rightIconRes = R.drawable.ic_m3_history_24,
                            rightLabel = compactStageLabel,
                            onLeft = { selection = selection.copy(source = sources.getOrNull(sources.indexOf(selection.source) + 1)) },
                            onRight = { selection = selection.copy(stage = stages.getOrNull(stages.indexOf(selection.stage) + 1)) },
                            rightContentDescription = fullStageLabel,
                        )
                    }
                    if (selection != EvidenceSelection()) item {
                        Button(onClick = { selection = EvidenceSelection() }, modifier = Modifier.fillMaxWidth()) {
                            Text(listOfNotNull(selection.tool, "${visible.size}/${allRows.size}",
                                if (isZh) "重置" else "Reset").joinToString(" · "))
                        }
                    }
                }
                items(count = visible.size, key = { "invocation-evidence-${visible[it].ordinal}" }) { index ->
                    InvocationEvidenceCard(row = visible[index].row, ordinal = visible[index].ordinal)
                }
            }
        }
        if (projection.isCurrentSession) {
            item(key = "saved-receipts-toggle") {
                FilledTonalButton(
                    onClick = { showReceipts = !showReceipts },
                    modifier = Modifier.fillMaxWidth(),
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_history_24,
                            label = stringResource(if (showReceipts) R.string.run_receipts_hide else R.string.run_receipts_show),
                        )
                    },
                )
            }
            if (showReceipts) {
                val saved = receipts
                item(key = "saved-receipts-status") {
                    val message = when {
                        saved == null -> stringResource(R.string.run_receipts_loading)
                        saved.failed -> stringResource(R.string.run_receipts_error)
                        saved.rows.isEmpty() -> stringResource(R.string.run_receipts_empty)
                        else -> stringResource(
                            R.string.run_receipts_scope,
                            java.text.DateFormat.getDateTimeInstance(
                                java.text.DateFormat.SHORT, java.text.DateFormat.SHORT,
                            ).format(java.util.Date(requireNotNull(saved.checkpointTime))),
                        )
                    }
                    LocalTaskInfoCard(message)
                }
                if (saved != null) {
                    items(count = saved.rows.size, key = { "saved-receipt-$it" }) { index ->
                        SavedReceiptCard(saved.rows[index], saved.rows.size - index)
                    }
                }
            }
        }
        item {
            ListHeader { Text(stringResource(R.string.settings_task_checkpoints_title)) }
        }
        item {
            LocalTaskCheckpointsCard(checkpointSummary)
        }
        if (points.isNotEmpty()) {
            item {
                FilledTonalButton(modifier = Modifier.fillMaxWidth(), onClick = { timeline = !timeline }) {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_m3_history_24,
                        label = if (timeline) (if (isZh) "收起时间线" else "Hide timeline")
                            else (if (isZh) "检查点时间线" else "Checkpoint timeline"),
                    )
                }
            }
            if (timeline) for (point in points) item(key = "checkpoint-" + point.taskId) {
                val stamp = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                    java.text.DateFormat.SHORT).format(java.util.Date(point.updatedAtMs))
                val scope = if (point.taskId == sessionId) (if (isZh) "当前会话" else "This chat")
                    else (if (isZh) "其他会话" else "Other chat")
                LocalTaskInfoCard(listOfNotNull(scope, stamp, checkpointLabel(point.status, isZh),
                    if (point.evidenceCursor != null) (if (isZh) "证据游标" else "Evidence cursor") else null,
                    if (point.receiptCursor != null) (if (isZh) "回执游标" else "Receipt cursor") else null,
                ).joinToString(" · "))
            }
        }
        item {
            ListHeader { Text(stringResource(R.string.settings_task_resources_title)) }
        }
        item {
            LocalTaskResourceCard(
                summary = resourceSummary,
                refreshing = refreshingResources,
                onRefresh = { resourceRefreshTick++ },
            )
        }
        val reference = baseline
        val latest = resourceSummary
        if (reference != null && latest != null && reference !== latest && !refreshingResources) {
            val changes = resourceChanges(reference, latest, isZh)
            if (changes.isNotEmpty()) item {
                FilledTonalButton(
                    modifier = Modifier.fillMaxWidth(), onClick = { baseline = latest },
                    label = { Text(if (isZh) "对比基准 · 点按重设" else "Changes · reset baseline") },
                    secondaryLabel = { Text(changes.joinToString("\n"), maxLines = 4) },
                )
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
            val retries = routes.sumOf { it.second.retry.toLong() }
            val total = retries + routes.sumOf { it.second.initial.toLong() }
            if (retries > 0) item {
                FilledTonalButton(modifier = Modifier.fillMaxWidth(), onClick = { retryRank = !retryRank },
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_sort_24,
                            label = if (isZh) "重试 $retries / $total" else "Retries $retries / $total",
                        )
                    },
                    secondaryLabel = {
                        Text(if (retryRank) (if (isZh) "查看所有路径" else "Show all routes")
                            else (if (isZh) "按重试次数定位" else "Rank retrying routes"))
                    })
            }
            val ranked = if (retryRank && retries > 0) routes.filter { it.second.retry > 0 }
                .sortedByDescending { it.second.retry } else routes
            for ((label, count) in ranked) item(key = label) {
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
            if (projection.status == TaskStatus.RUNNING) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.5.dp,
                    )
                    Text(
                        stringResource(localTaskStatusLabel(projection.status)),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            } else {
                val (statusIcon, statusTint) = when (projection.status) {
                    TaskStatus.COMPLETED -> R.drawable.ic_m3_verified_24 to MaterialTheme.colorScheme.primary
                    TaskStatus.FAILED -> R.drawable.ic_m3_warning_24 to MaterialTheme.colorScheme.error
                    TaskStatus.WAITING_APPROVAL -> R.drawable.ic_m3_lock_24 to MaterialTheme.colorScheme.tertiary
                    TaskStatus.CANCELLED,
                    TaskStatus.INTERRUPTED,
                    -> R.drawable.ic_m3_stop_24 to MaterialTheme.colorScheme.error
                    else -> R.drawable.ic_m3_info_24 to MaterialTheme.colorScheme.onSurfaceVariant
                }
                CardHeaderRow(
                    iconRes = statusIcon,
                    title = stringResource(localTaskStatusLabel(projection.status)),
                    iconTint = statusTint,
                    titleColor = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                    iconSize = 20.dp,
                )
            }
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
internal fun LocalTaskCheckpointsCard(summary: CheckpointSummary?) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when {
                summary == null -> Text(
                    text = stringResource(R.string.settings_task_checkpoints_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                summary.failed -> Text(
                    text = stringResource(R.string.settings_task_checkpoints_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                else -> {
                    CardHeaderRow(
                        iconRes = R.drawable.ic_m3_history_24,
                        title = stringResource(R.string.settings_task_checkpoints_total, summary.total),
                        iconTint = MaterialTheme.colorScheme.primary,
                        titleColor = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodyMedium,
                        iconSize = 18.dp,
                    )
                    if (summary.total > 0) {
                        val otherCount = (summary.total - summary.recoveryRequired - summary.waitingApproval - summary.interrupted)
                            .coerceAtLeast(0)
                        ProportionalBreakdownBar(
                            segments = listOf(
                                BarSegment(otherCount, MaterialTheme.colorScheme.primary),
                                BarSegment(summary.waitingApproval, MaterialTheme.colorScheme.tertiary),
                                BarSegment(summary.recoveryRequired, MaterialTheme.colorScheme.error),
                                BarSegment(summary.interrupted, MaterialTheme.colorScheme.outlineVariant),
                            ),
                        )
                    }
                    Text(
                        text = stringResource(
                            R.string.settings_task_checkpoints_counts,
                            summary.recoveryRequired,
                            summary.waitingApproval,
                            summary.interrupted,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (summary.recoveryRequired > 0 || summary.interrupted > 0) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun LocalTaskResourceCard(
    summary: DeviceResourceSummary?,
    refreshing: Boolean,
    onRefresh: () -> Unit,
) {
    val unknown = stringResource(R.string.settings_task_resources_unknown_value)
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when {
                summary == null -> Text(
                    text = stringResource(R.string.settings_task_resources_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                summary.failed -> Text(
                    text = stringResource(R.string.settings_task_resources_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                else -> {
                    val ramText = stringResource(
                        if (summary.lowMemory == true) R.string.settings_task_resources_ram_low
                        else R.string.settings_task_resources_ram,
                        summary.ramAvailableMb?.toString() ?: unknown,
                        summary.ramTotalMb?.toString() ?: unknown,
                    )
                    val ramLow = summary.lowMemory == true
                    val ramColor = if (ramLow) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    CardHeaderRow(
                        iconRes = R.drawable.ic_m3_memory_24,
                        title = ramText,
                        iconTint = ramColor,
                        titleColor = if (ramLow) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodySmall,
                        iconSize = 16.dp,
                    )
                    if (summary.ramAvailableMb != null && summary.ramTotalMb != null && summary.ramTotalMb > 0L) {
                        QuotaProgressBar(
                            used = (summary.ramTotalMb - summary.ramAvailableMb).coerceAtLeast(0L),
                            total = summary.ramTotalMb,
                            fillColor = ramColor,
                        )
                    }
                    val storageLow = summary.storageFreeMb != null && summary.storageTotalMb != null &&
                        summary.storageTotalMb > 0L && summary.storageFreeMb * 10L < summary.storageTotalMb
                    val storageColor = if (storageLow) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
                    CardHeaderRow(
                        iconRes = R.drawable.ic_m3_storage_24,
                        title = stringResource(
                            R.string.settings_task_resources_storage,
                            summary.storageFreeMb?.toString() ?: unknown,
                            summary.storageTotalMb?.toString() ?: unknown,
                        ),
                        iconTint = storageColor,
                        titleColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        iconSize = 16.dp,
                    )
                    if (summary.storageFreeMb != null && summary.storageTotalMb != null && summary.storageTotalMb > 0L) {
                        QuotaProgressBar(
                            used = (summary.storageTotalMb - summary.storageFreeMb).coerceAtLeast(0L),
                            total = summary.storageTotalMb,
                            fillColor = storageColor,
                        )
                    }
                    val batteryParts = buildList {
                        add(summary.batteryPercent?.let { "$it%" } ?: unknown)
                        if (summary.charging == true) add(stringResource(R.string.settings_task_resources_charging))
                        summary.batteryTempC?.let { add(String.format(Locale.US, "%.1f°C", it)) }
                    }.joinToString(" · ")
                    val batteryLow = summary.batteryPercent != null && summary.batteryPercent <= 20 && summary.charging != true
                    val batteryColor = if (batteryLow) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary
                    CardHeaderRow(
                        iconRes = R.drawable.ic_m3_battery_24,
                        title = stringResource(R.string.settings_task_resources_battery, batteryParts),
                        iconTint = batteryColor,
                        titleColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        iconSize = 16.dp,
                    )
                    if (summary.batteryPercent != null) {
                        QuotaProgressBar(
                            used = summary.batteryPercent.toLong(),
                            total = 100L,
                            fillColor = batteryColor,
                        )
                    }
                    val powerSaveText = when (summary.powerSave) {
                        true -> stringResource(R.string.settings_task_resources_on)
                        false -> stringResource(R.string.settings_task_resources_off)
                        null -> unknown
                    }
                    Text(
                        text = stringResource(R.string.settings_task_resources_power_save, powerSaveText),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            FilledTonalButton(
                modifier = Modifier.fillMaxWidth(),
                enabled = !refreshing,
                onClick = onRefresh,
                label = {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_m3_refresh_24,
                        label = stringResource(
                            if (refreshing) R.string.settings_task_resources_refreshing
                            else R.string.settings_task_resources_refresh,
                        ),
                    )
                },
            )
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
