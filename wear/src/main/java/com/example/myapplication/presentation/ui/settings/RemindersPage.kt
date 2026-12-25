package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.toolbox.AndroidReminderNotifier
import com.example.myapplication.agent.toolbox.ReminderNotificationReadiness
import com.example.myapplication.agent.toolbox.ReminderReceiver
import com.example.myapplication.agent.toolbox.ReminderReconciliation
import com.example.myapplication.agent.toolbox.ReminderRecord
import com.example.myapplication.agent.toolbox.ReminderStatus
import com.example.myapplication.agent.toolbox.ReminderStore
import com.example.myapplication.agent.toolbox.ScheduleOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal enum class ReminderReadinessIssue {
    POST_NOTIFICATIONS_MISSING,
    APP_NOTIFICATIONS_DISABLED,
    CHANNEL_MUTED,
    NOTIFICATIONS_NOT_READY,
    EXACT_ALARM_DISALLOWED,
}

internal data class ReminderItemUi(
    val id: String,
    val title: String,
    val dueAtMs: Long,
    val dueLocal: String,
    val zoneId: String,
    val revision: Int,
    val status: ReminderStatus,
    val deliveryMode: String,
    val deliveryGuaranteed: Boolean,
    val updatedAtMs: Long,
) {
    val canCancel: Boolean get() = status == ReminderStatus.SCHEDULED
    val canSnooze: Boolean get() = status == ReminderStatus.FIRED || status == ReminderStatus.MISSED
}

internal data class ReminderListState(
    val scheduled: List<ReminderItemUi>,
    val actionableHistory: List<ReminderItemUi>,
    val otherHistory: List<ReminderItemUi>,
    val readinessIssues: List<ReminderReadinessIssue>,
    val reconciliationCount: Int,
    val loadError: Boolean = false,
    val loadErrorMessage: String? = null,
) {
    val hasReadinessWarning: Boolean get() = readinessIssues.isNotEmpty() || reconciliationCount > 0
    val isEmpty: Boolean get() = !loadError && scheduled.isEmpty() && actionableHistory.isEmpty() && otherHistory.isEmpty()
}

internal data class ReminderActionFeedback(
    val succeeded: Boolean,
    val message: String,
    val errorType: String? = null,
    val requiresReconciliation: Boolean = false,
)

internal fun parseReminderListJson(
    json: JSONObject,
    readiness: ReminderNotificationReadiness,
    reconciliations: List<ReminderReconciliation>,
): ReminderListState {
    val issues = buildList {
        if (!readiness.postNotificationsGranted) add(ReminderReadinessIssue.POST_NOTIFICATIONS_MISSING)
        if (!readiness.appNotificationsEnabled) add(ReminderReadinessIssue.APP_NOTIFICATIONS_DISABLED)
        if (readiness.channelExists && readiness.channelImportance == "none") add(ReminderReadinessIssue.CHANNEL_MUTED)
        if (!readiness.notificationsReady && isEmpty()) add(ReminderReadinessIssue.NOTIFICATIONS_NOT_READY)
        if (!readiness.exactAlarmAllowed) add(ReminderReadinessIssue.EXACT_ALARM_DISALLOWED)
    }
    val status = json.optString("status", "")
    val errorType = json.optString("error_type", "").takeIf { it.isNotBlank() }
    val itemsArray = json.optJSONArray("items")
    if (status != "success" || errorType != null || itemsArray == null) {
        val safeMsg = json.optString("message", "").trim().takeIf { it.isNotEmpty() }
        return ReminderListState(
            scheduled = emptyList(),
            actionableHistory = emptyList(),
            otherHistory = emptyList(),
            readinessIssues = issues,
            reconciliationCount = reconciliations.size,
            loadError = true,
            loadErrorMessage = safeMsg,
        )
    }
    val parsed = buildList(itemsArray.length()) {
        for (i in 0 until itemsArray.length()) {
            val obj = itemsArray.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").takeIf { it.isNotBlank() } ?: continue
            val itemStatus = ReminderStatus.entries.firstOrNull { it.wire == obj.optString("status", "") } ?: continue
            val dueAtMs = obj.optLong("due_at_ms", 0L)
            val zoneId = obj.optString("zone", "")
            val dueLocal = obj.optString("due_local", "").takeIf { it.isNotBlank() }
                ?: ReminderRecord.formatDueLocal(dueAtMs, zoneId)
            add(
                ReminderItemUi(
                    id = id,
                    title = obj.optString("title", ""),
                    dueAtMs = dueAtMs,
                    dueLocal = dueLocal,
                    zoneId = zoneId,
                    revision = obj.optInt("revision", 1),
                    status = itemStatus,
                    deliveryMode = obj.optString("delivery_mode", ScheduleOutcome.UNSCHEDULED.wire),
                    deliveryGuaranteed = obj.optBoolean("delivery_guaranteed", false),
                    updatedAtMs = obj.optLong("updated_at_ms", 0L),
                ),
            )
        }
    }
    return ReminderListState(
        scheduled = parsed.filter { it.status == ReminderStatus.SCHEDULED }.sortedBy { it.dueAtMs },
        actionableHistory = parsed
            .filter { it.status == ReminderStatus.FIRED || it.status == ReminderStatus.MISSED }
            .sortedWith(compareByDescending<ReminderItemUi> { it.dueAtMs }.thenByDescending { it.updatedAtMs }),
        otherHistory = parsed
            .filter { it.status == ReminderStatus.CANCELLED || it.status == ReminderStatus.MISSED_NO_PERMISSION }
            .sortedWith(compareByDescending<ReminderItemUi> { it.updatedAtMs }.thenByDescending { it.dueAtMs }),
        readinessIssues = issues,
        reconciliationCount = reconciliations.size,
        loadError = false,
        loadErrorMessage = null,
    )
}

internal fun parseReminderActionMessage(
    json: JSONObject,
    fallbackSuccess: String,
): ReminderActionFeedback {
    val status = json.optString("status", "")
    val errorType = json.optString("error_type", "").takeIf { it.isNotBlank() }
    val rawMessage = json.optString("message", "").trim()
    if (status == "error" || errorType != null) {
        val requiresReconciliation = errorType == "reconciliation_required"
        return ReminderActionFeedback(
            succeeded = false,
            message = rawMessage,
            errorType = errorType,
            requiresReconciliation = requiresReconciliation,
        )
    }
    if (status == ReminderStatus.CANCELLED.wire || status == ReminderStatus.SCHEDULED.wire) {
        return ReminderActionFeedback(
            succeeded = true,
            message = rawMessage.ifEmpty { fallbackSuccess },
        )
    }
    return ReminderActionFeedback(
        succeeded = false,
        message = rawMessage,
        errorType = status.takeIf { it.isNotBlank() },
    )
}

@Composable
internal fun RemindersPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { ReminderReceiver.createReminderStore(context) }
    val scope = rememberCoroutineScope()
    var listState by remember { mutableStateOf<ReminderListState?>(null) }
    var loadFailed by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<ReminderActionFeedback?>(null) }

    val cancelledFallback = stringResource(R.string.reminders_action_cancelled_ok)
    val snoozedFallback = stringResource(R.string.reminders_action_snoozed_ok)
    val actionFailedText = stringResource(R.string.reminders_action_failed)
    val reconciliationFallback = stringResource(R.string.reminders_reconciliation_required)

    suspend fun reload() {
        refreshing = true
        val outcome = withContext(Dispatchers.IO) {
            runCatching {
                val readiness = AndroidReminderNotifier.readiness(context)
                val reconciliations = store.reconciliationReceipts()
                val json = store.list(includeHistory = true)
                parseReminderListJson(json, readiness, reconciliations)
            }
        }
        outcome.onSuccess {
            listState = it
            loadFailed = it.loadError
        }.onFailure {
            listState = null
            loadFailed = true
        }
        refreshing = false
    }

    fun runAction(item: ReminderItemUi, cancel: Boolean) {
        if (busyId != null || refreshing) return
        busyId = item.id
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    if (cancel) store.cancel(item.id)
                    else store.snooze(item.id, ReminderStore.DEFAULT_SNOOZE_MS)
                }
            }
            feedback = outcome.fold(
                onSuccess = { json ->
                    parseReminderActionMessage(
                        json = json,
                        fallbackSuccess = if (cancel) cancelledFallback else snoozedFallback,
                    )
                },
                onFailure = {
                    ReminderActionFeedback(succeeded = false, message = actionFailedText)
                },
            )
            busyId = null
            reload()
        }
    }

    LaunchedEffect(store) { reload() }

    val current = listState
    val controlsEnabled = busyId == null && !refreshing
    SettingsScreenScaffold(
        state = rememberTransformingLazyColumnState(),
        onBack = onBack,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "header") {
            SettingsHeaderRow(
                title = stringResource(R.string.reminders_page_title),
                motion = motion,
                onBack = onBack,
            )
        }
        val activeFeedback = feedback
        if (activeFeedback != null) {
            item(key = "feedback") {
                val text = activeFeedback.message.ifEmpty {
                    if (activeFeedback.requiresReconciliation) reconciliationFallback else actionFailedText
                }
                ReminderNoteCard(
                    text = text,
                    isWarning = !activeFeedback.succeeded,
                )
            }
        }
        if (current != null && current.hasReadinessWarning) {
            item(key = "readiness") {
                ReminderReadinessCard(current)
            }
        }
        when {
            loadFailed -> {
                item(key = "load-error") {
                    val detail = current?.loadErrorMessage
                    val msg = if (!detail.isNullOrEmpty()) detail else stringResource(R.string.reminders_load_failed)
                    ReminderNoteCard(text = msg, isWarning = true)
                }
            }
            current == null -> {
                item(key = "loading") {
                    ReminderNoteCard(text = stringResource(R.string.reminders_loading), isWarning = false)
                }
            }
            current.isEmpty -> {
                item(key = "empty") {
                    ReminderNoteCard(text = stringResource(R.string.reminders_empty), isWarning = false)
                }
            }
            else -> {
                if (current.scheduled.isNotEmpty()) {
                    item(key = "hdr-scheduled") {
                        SettingsGroupLabel(stringResource(R.string.reminders_group_scheduled))
                    }
                    items(current.scheduled, key = { "sched-${it.id}" }) { item ->
                        ReminderEntryCard(
                            item = item,
                            busy = busyId == item.id,
                            controlsEnabled = controlsEnabled,
                            onCancel = { runAction(item, cancel = true) },
                            onSnooze = null,
                        )
                    }
                }
                if (current.actionableHistory.isNotEmpty()) {
                    item(key = "hdr-actionable") {
                        SettingsGroupLabel(stringResource(R.string.reminders_group_actionable))
                    }
                    items(current.actionableHistory, key = { "act-${it.id}" }) { item ->
                        ReminderEntryCard(
                            item = item,
                            busy = busyId == item.id,
                            controlsEnabled = controlsEnabled,
                            onCancel = null,
                            onSnooze = { runAction(item, cancel = false) },
                        )
                    }
                }
                if (current.otherHistory.isNotEmpty()) {
                    item(key = "hdr-history") {
                        SettingsGroupLabel(stringResource(R.string.reminders_group_history))
                    }
                    items(current.otherHistory, key = { "hist-${it.id}" }) { item ->
                        ReminderEntryCard(
                            item = item,
                            busy = false,
                            controlsEnabled = false,
                            onCancel = null,
                            onSnooze = null,
                        )
                    }
                }
            }
        }
        item(key = "refresh") {
            OutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                enabled = controlsEnabled,
                onClick = { scope.launch { reload() } },
            ) {
                Text(
                    stringResource(
                        if (refreshing) R.string.reminders_action_refreshing else R.string.reminders_action_refresh,
                    ),
                )
            }
        }
    }
}

@Composable
private fun ReminderReadinessCard(state: ReminderListState) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.reminders_warn_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.error,
            )
            state.readinessIssues.forEach { issue ->
                Text(
                    text = stringResource(readinessIssueRes(issue)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.reconciliationCount > 0) {
                Text(
                    text = stringResource(R.string.reminders_warn_reconciliation_count, state.reconciliationCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun ReminderEntryCard(
    item: ReminderItemUi,
    busy: Boolean,
    controlsEnabled: Boolean,
    onCancel: (() -> Unit)?,
    onSnooze: (() -> Unit)?,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = formatReminderDisplayTime(item.dueLocal),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val meta = if (item.status == ReminderStatus.SCHEDULED) {
                stringResource(deliveryModeRes(item.deliveryMode))
            } else {
                stringResource(reminderStatusRes(item.status))
            }
            Text(
                text = meta,
                style = MaterialTheme.typography.bodySmall,
                color = if (item.status == ReminderStatus.MISSED_NO_PERMISSION ||
                    item.deliveryMode == ReminderStore.MODE_NOTIFICATION_DENIED
                ) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (item.canCancel && onCancel != null) {
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = controlsEnabled && !busy,
                    onClick = onCancel,
                ) {
                    Text(stringResource(R.string.reminders_action_cancel))
                }
            }
            if (item.canSnooze && onSnooze != null) {
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = controlsEnabled && !busy,
                    onClick = onSnooze,
                ) {
                    Text(stringResource(R.string.reminder_snooze_5_minutes))
                }
            }
        }
    }
}

@Composable
private fun ReminderNoteCard(text: String, isWarning: Boolean) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = if (isWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun formatReminderDisplayTime(dueLocal: String): String =
    dueLocal.replace('T', ' ').substringBefore('.')

private fun readinessIssueRes(issue: ReminderReadinessIssue): Int = when (issue) {
    ReminderReadinessIssue.POST_NOTIFICATIONS_MISSING -> R.string.reminders_warn_post_notifications
    ReminderReadinessIssue.APP_NOTIFICATIONS_DISABLED -> R.string.reminders_warn_app_notifications
    ReminderReadinessIssue.CHANNEL_MUTED -> R.string.reminders_warn_channel_muted
    ReminderReadinessIssue.NOTIFICATIONS_NOT_READY -> R.string.reminders_warn_notifications_unavailable
    ReminderReadinessIssue.EXACT_ALARM_DISALLOWED -> R.string.reminders_warn_exact_alarm
}

private fun reminderStatusRes(status: ReminderStatus): Int = when (status) {
    ReminderStatus.SCHEDULED -> R.string.reminders_status_scheduled
    ReminderStatus.FIRED -> R.string.reminders_status_fired
    ReminderStatus.MISSED -> R.string.reminders_status_missed
    ReminderStatus.CANCELLED -> R.string.reminders_status_cancelled
    ReminderStatus.MISSED_NO_PERMISSION -> R.string.reminders_status_missed_no_permission
}

private fun deliveryModeRes(mode: String): Int = when (mode) {
    ScheduleOutcome.EXACT.wire -> R.string.reminders_delivery_exact
    ScheduleOutcome.INEXACT.wire -> R.string.reminders_delivery_inexact
    ReminderStore.MODE_NOTIFICATION_DENIED -> R.string.reminders_delivery_denied
    else -> R.string.reminders_delivery_unscheduled
}
