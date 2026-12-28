package com.example.myapplication.presentation.ui.settings

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import com.example.myapplication.R
import com.example.myapplication.agent.toolbox.AndroidReminderNotifier
import com.example.myapplication.agent.toolbox.ReminderNotificationReadiness
import com.example.myapplication.agent.toolbox.ReminderReceiver
import com.example.myapplication.agent.toolbox.ReminderReconciliation
import com.example.myapplication.agent.toolbox.ReminderRecord
import com.example.myapplication.agent.toolbox.ReminderRepeat
import com.example.myapplication.agent.toolbox.ReminderStatus
import com.example.myapplication.agent.toolbox.ReminderStore
import com.example.myapplication.agent.toolbox.ScheduleOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

internal enum class ReminderReadinessIssue {
    POST_NOTIFICATIONS_MISSING,
    APP_NOTIFICATIONS_DISABLED,
    CHANNEL_MUTED,
    NOTIFICATIONS_NOT_READY,
    EXACT_ALARM_DISALLOWED,
}

internal enum class ReminderReadinessAction {
    OPEN_APP_NOTIFICATIONS,
    OPEN_CHANNEL_SETTINGS,
    REQUEST_EXACT_ALARM,
}

internal data class ReminderStatusCounts(
    val scheduled: Int,
    val fired: Int,
    val missed: Int,
    val missedNoPermission: Int,
    val pendingReconciliation: Int,
    val unavailable: Boolean = false,
    val paused: Int = 0,
    val recurring: Int = 0,
) {
    val totalMissed: Int get() = missed + missedNoPermission
}

internal fun reminderReadinessActions(
    issues: List<ReminderReadinessIssue>,
): List<ReminderReadinessAction> = buildList {
    if (issues.any {
            it == ReminderReadinessIssue.POST_NOTIFICATIONS_MISSING ||
                it == ReminderReadinessIssue.APP_NOTIFICATIONS_DISABLED ||
                it == ReminderReadinessIssue.NOTIFICATIONS_NOT_READY
        }
    ) {
        add(ReminderReadinessAction.OPEN_APP_NOTIFICATIONS)
    }
    if (issues.contains(ReminderReadinessIssue.CHANNEL_MUTED)) {
        add(ReminderReadinessAction.OPEN_CHANNEL_SETTINGS)
    }
    if (issues.contains(ReminderReadinessIssue.EXACT_ALARM_DISALLOWED)) {
        add(ReminderReadinessAction.REQUEST_EXACT_ALARM)
    }
}

internal fun parseReminderStatusSummary(json: JSONObject): ReminderStatusCounts {
    if (json.optString("status", "") != "ok") {
        return ReminderStatusCounts(0, 0, 0, 0, 0, unavailable = true)
    }
    return ReminderStatusCounts(
        scheduled = json.optInt("scheduled_count", 0),
        fired = json.optInt("fired_count", 0),
        missed = json.optInt("missed_count", 0),
        missedNoPermission = json.optInt("missed_no_permission_count", 0),
        pendingReconciliation = json.optInt("pending_reconciliation_count", 0),
        unavailable = false,
        paused = json.optInt("paused_count", 0).coerceAtLeast(0),
        recurring = json.optInt("recurring_count", 0).coerceAtLeast(0),
    )
}

internal fun nextReminderRepeat(current: ReminderRepeat): ReminderRepeat = when (current) {
    ReminderRepeat.ONCE -> ReminderRepeat.DAILY
    ReminderRepeat.DAILY -> ReminderRepeat.WEEKDAYS
    ReminderRepeat.WEEKDAYS -> ReminderRepeat.WEEKLY
    ReminderRepeat.WEEKLY -> ReminderRepeat.ONCE
}

internal fun reminderRepeatLabel(repeat: ReminderRepeat, isZh: Boolean): String = when (repeat) {
    ReminderRepeat.ONCE -> if (isZh) "单次" else "Once"
    ReminderRepeat.DAILY -> if (isZh) "每天" else "Daily"
    ReminderRepeat.WEEKDAYS -> if (isZh) "工作日" else "Weekdays"
    ReminderRepeat.WEEKLY -> if (isZh) "每周" else "Weekly"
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
    val repeat: ReminderRepeat = ReminderRepeat.ONCE,
    val paused: Boolean = false,
) {
    val canCancel: Boolean get() = status == ReminderStatus.SCHEDULED
    val canSnooze: Boolean get() = status == ReminderStatus.FIRED || status == ReminderStatus.MISSED
    val canPause: Boolean get() = status == ReminderStatus.SCHEDULED && !paused
    val canResume: Boolean get() = status == ReminderStatus.SCHEDULED && paused
    val canEditRepeat: Boolean get() = status == ReminderStatus.SCHEDULED
}

internal data class ReminderListState(
    val scheduled: List<ReminderItemUi>,
    val actionableHistory: List<ReminderItemUi>,
    val otherHistory: List<ReminderItemUi>,
    val readinessIssues: List<ReminderReadinessIssue>,
    val reconciliationCount: Int,
    val statusCounts: ReminderStatusCounts? = null,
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
    statusSummary: JSONObject? = null,
): ReminderListState {
    val parsedSummary = statusSummary?.let(::parseReminderStatusSummary)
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
            statusCounts = parsedSummary,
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
            val repeat = if (obj.isNull("repeat")) {
                ReminderRepeat.ONCE
            } else {
                ReminderRepeat.fromWire(obj.optString("repeat")) ?: ReminderRepeat.ONCE
            }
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
                    repeat = repeat,
                    paused = obj.optBoolean("paused", false),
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
        statusCounts = parsedSummary,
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
    if (status == ReminderStatus.CANCELLED.wire ||
        status == ReminderStatus.SCHEDULED.wire ||
        status == ReminderStore.MODE_PAUSED
    ) {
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

internal enum class ReminderFilter(val zh: String, val en: String) {
    ALL("全部", "All"),
    ACTIVE("待触发", "Upcoming"),
    PAUSED("已暂停", "Paused"),
    MISSED("错过", "Missed"),
    FIRED("已送达", "Delivered"),
    CANCELLED("已取消", "Cancelled");

    fun matches(item: ReminderItemUi): Boolean = when (this) {
        ALL -> true
        ACTIVE -> item.canPause
        PAUSED -> item.canResume
        MISSED -> item.status == ReminderStatus.MISSED || item.status == ReminderStatus.MISSED_NO_PERMISSION
        FIRED -> item.status == ReminderStatus.FIRED
        CANCELLED -> item.status == ReminderStatus.CANCELLED
    }
}

internal enum class ReminderOrder(val zh: String, val en: String) {
    DEFAULT("默认", "Default"), UPDATED("最近修改", "Recently changed"), TITLE("标题", "Title")
}

internal fun ReminderListState.organize(
    query: String,
    filter: ReminderFilter,
    order: ReminderOrder,
): ReminderListState {
    val term = query.trim()
    if (term.isEmpty() && filter == ReminderFilter.ALL && order == ReminderOrder.DEFAULT) return this
    fun project(rows: List<ReminderItemUi>): List<ReminderItemUi> {
        val matches = rows.filter { filter.matches(it) && it.title.contains(term, ignoreCase = true) }
        return when (order) {
            ReminderOrder.DEFAULT -> matches
            ReminderOrder.UPDATED -> matches.sortedByDescending { it.updatedAtMs }
            ReminderOrder.TITLE -> matches.sortedBy { it.title.lowercase(Locale.ROOT) }
        }
    }
    return copy(
        scheduled = project(scheduled),
        actionableHistory = project(actionableHistory),
        otherHistory = project(otherHistory),
    )
}

internal data class ReminderEdit(val title: String?, val delayMs: Long?)

internal fun ReminderItemUi.edit(input: String, minutes: String): ReminderEdit? {
    if (!canCancel && !canSnooze) return null
    val clean = input.trim()
    if (canCancel && clean.length !in 1..ReminderStore.MAX_TITLE_LENGTH) return null
    val rename = clean.takeIf { canCancel && it != title }
    if (minutes.isBlank()) return rename?.let { ReminderEdit(it, null) }
    val count = minutes.trim().toIntOrNull() ?: return null
    val delay = count * 60_000L
    if (delay !in ReminderStore.MIN_SNOOZE_MS..ReminderStore.MAX_SNOOZE_MS) return null
    if (canCancel && dueAtMs > Long.MAX_VALUE - delay) return null
    return ReminderEdit(rename, delay)
}

@Composable
internal fun RemindersPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val isZh = isChineseLocale(LocalConfiguration.current)
    val store = remember(context) { ReminderReceiver.createReminderStore(context) }
    val scope = rememberCoroutineScope()
    var listState by remember { mutableStateOf<ReminderListState?>(null) }
    var loadFailed by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<ReminderActionFeedback?>(null) }
    var pendingCancel by remember { mutableStateOf<ReminderItemUi?>(null) }

    val cancelledFallback = stringResource(R.string.reminders_action_cancelled_ok)
    val snoozedFallback = stringResource(R.string.reminders_action_snoozed_ok)
    val actionFailedText = stringResource(R.string.reminders_action_failed)
    val reconciliationFallback = stringResource(R.string.reminders_reconciliation_required)
    val settingsUnavailableText = stringResource(R.string.reminders_open_settings_unavailable)

    suspend fun reload() {
        refreshing = true
        val outcome = withContext(Dispatchers.IO) {
            runCatching {
                val readiness = AndroidReminderNotifier.readiness(context)
                val reconciliations = store.reconciliationReceipts()
                val json = store.list(includeHistory = true)
                val summary = runCatching { store.statusSummary() }.getOrNull()
                val baseState = parseReminderListJson(json, readiness, reconciliations, summary)
                if (summary == null) {
                    baseState.copy(statusCounts = ReminderStatusCounts(0, 0, 0, 0, 0, unavailable = true))
                } else {
                    baseState
                }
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

    fun runStoreAction(
        item: ReminderItemUi,
        fallbackSuccess: String,
        action: () -> JSONObject,
    ) {
        if (busyId != null || refreshing) return
        busyId = item.id
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { action() }
            }
            feedback = outcome.fold(
                onSuccess = { json ->
                    parseReminderActionMessage(
                        json = json,
                        fallbackSuccess = fallbackSuccess,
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

    fun runCycleRepeat(item: ReminderItemUi) {
        val nextRepeat = nextReminderRepeat(item.repeat)
        runStoreAction(item, reminderRepeatUpdatedFallback(nextRepeat, isZh)) {
            store.update(
                id = item.id,
                title = item.title,
                dueAtMs = item.dueAtMs,
                zoneId = item.zoneId,
                repeat = nextRepeat.wire,
            )
        }
    }

    fun openReadinessSettings(action: ReminderReadinessAction) {
        val intent = buildReminderSettingsIntent(context, action)
        val opened = intent != null && runCatching { context.startActivity(intent) }.isSuccess
        if (!opened) {
            feedback = ReminderActionFeedback(succeeded = false, message = settingsUnavailableText)
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (!refreshing && busyId == null) scope.launch { reload() }
    }

    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ReminderFilter.ALL) }
    var order by remember { mutableStateOf(ReminderOrder.DEFAULT) }
    var showFilters by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ReminderItemUi?>(null) }
    val current = remember(listState, query, filter, order) { listState?.organize(query, filter, order) }
    val controlsEnabled = busyId == null && !refreshing
    val target = editing
    if (target != null) {
        val latest = listState?.let { it.scheduled + it.actionableHistory }?.firstOrNull { it.id == target.id }
        ReminderEditor(
            item = target,
            isZh = isZh,
            enabled = controlsEnabled,
            stale = latest == null || latest.revision != target.revision || latest.status != target.status,
            onBack = { editing = null },
            onSave = { edit ->
                editing = null
                if (target.canSnooze) {
                    runStoreAction(target, snoozedFallback) { store.snooze(target.id, requireNotNull(edit.delayMs)) }
                } else {
                    runStoreAction(target, if (isZh) "已更新提醒" else "Reminder updated") {
                        store.update(
                            id = target.id,
                            title = edit.title,
                            dueAtMs = edit.delayMs?.let { target.dueAtMs + it },
                        )
                    }
                }
            },
        )
        return
    }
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
        val summaryCounts = current?.statusCounts
        if (summaryCounts != null) {
            item(key = "summary") {
                val text = if (summaryCounts.unavailable) {
                    stringResource(R.string.reminders_summary_unavailable)
                } else {
                    val base = stringResource(
                        R.string.reminders_summary_counts,
                        summaryCounts.scheduled,
                        summaryCounts.fired,
                        summaryCounts.totalMissed,
                        summaryCounts.pendingReconciliation,
                    )
                    if (summaryCounts.recurring > 0 || summaryCounts.paused > 0) {
                        "$base\n${reminderSummaryExtraText(summaryCounts.recurring, summaryCounts.paused, isZh)}"
                    } else {
                        base
                    }
                }
                val totalCount = if (summaryCounts.unavailable) {
                    0
                } else {
                    summaryCounts.scheduled +
                        summaryCounts.fired +
                        summaryCounts.totalMissed +
                        summaryCounts.pendingReconciliation
                }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CardHeaderRow(
                            iconRes = if (summaryCounts.unavailable) R.drawable.ic_m3_warning_24 else R.drawable.ic_m3_alarm_24,
                            title = text,
                            iconTint = if (summaryCounts.unavailable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            titleColor = if (summaryCounts.unavailable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            iconSize = 18.dp,
                            maxLines = 4,
                        )
                        if (!summaryCounts.unavailable && totalCount > 0) {
                            ProportionalBreakdownBar(
                                segments = listOf(
                                    BarSegment(summaryCounts.scheduled, MaterialTheme.colorScheme.primary),
                                    BarSegment(summaryCounts.fired, MaterialTheme.colorScheme.secondary),
                                    BarSegment(summaryCounts.totalMissed, MaterialTheme.colorScheme.error),
                                    BarSegment(summaryCounts.pendingReconciliation, MaterialTheme.colorScheme.tertiary),
                                ),
                            )
                        }
                    }
                }
            }
        }
        if (listState?.isEmpty == false && !loadFailed) {
            item(key = "tools") {
                val count = current?.let { it.scheduled.size + it.actionableHistory.size + it.otherHistory.size } ?: 0
                FilledTonalButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { showFilters = !showFilters },
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_drawer_search,
                            label = if (showFilters) {
                                if (isZh) "查看结果 · $count" else "Results · $count"
                            } else if (isZh) "搜索与筛选 · $count" else "Find & filter · $count",
                        )
                    },
                )
            }
            if (showFilters) {
                item(key = "search") {
                    M3ESettingsTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = if (isZh) "搜索提醒标题" else "Find by title",
                    )
                }
                item(key = "filter") {
                    FilledTonalButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { filter = ReminderFilter.entries[(filter.ordinal + 1) % ReminderFilter.entries.size] },
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_m3_filter_24,
                                label = if (isZh) "状态 · ${filter.zh}" else "Status · ${filter.en}",
                            )
                        },
                    )
                }
                item(key = "order") {
                    FilledTonalButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { order = ReminderOrder.entries[(order.ordinal + 1) % ReminderOrder.entries.size] },
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_m3_sort_24,
                                label = if (isZh) "组内排序 · ${order.zh}" else "Sort group · ${order.en}",
                            )
                        },
                    )
                }
            }
            if (query.isNotEmpty() || filter != ReminderFilter.ALL || order != ReminderOrder.DEFAULT) {
                item(key = "reset") {
                    FilledTonalButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            query = ""
                            filter = ReminderFilter.ALL
                            order = ReminderOrder.DEFAULT
                        },
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_close_24,
                                label = if (isZh) "清除筛选与排序" else "Reset view",
                            )
                        },
                    )
                }
            }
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
                ReminderReadinessCard(
                    state = current,
                    onOpenAction = ::openReadinessSettings,
                )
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
                    val message = if (listState?.isEmpty == true) stringResource(R.string.reminders_empty)
                        else if (isZh) "没有匹配的提醒" else "No matching reminders"
                    ReminderNoteCard(text = message, isWarning = false)
                }
            }
            else -> {
                if (current.scheduled.isNotEmpty()) {
                    item(key = "hdr-scheduled") {
                        ListHeader { Text(stringResource(R.string.reminders_group_scheduled)) }
                    }
                    items(current.scheduled, key = { "sched-${it.id}" }) { item ->
                        ReminderEntryCard(
                            item = item,
                            isZh = isZh,
                            busy = busyId == item.id,
                            controlsEnabled = controlsEnabled,
                            onEdit = { editing = item },
                            onPause = { runStoreAction(item, reminderPausedFallback(isZh)) { store.pause(item.id) } },
                            onResume = { runStoreAction(item, reminderResumedFallback(isZh)) { store.resume(item.id) } },
                            onCycleRepeat = { runCycleRepeat(item) },
                            onCancel = { pendingCancel = item },
                            onSnooze = null,
                        )
                    }
                }
                if (current.actionableHistory.isNotEmpty()) {
                    item(key = "hdr-actionable") {
                        ListHeader { Text(stringResource(R.string.reminders_group_actionable)) }
                    }
                    items(current.actionableHistory, key = { "act-${it.id}" }) { item ->
                        ReminderEntryCard(
                            item = item,
                            isZh = isZh,
                            busy = busyId == item.id,
                            controlsEnabled = controlsEnabled,
                            onPause = null,
                            onResume = null,
                            onCycleRepeat = null,
                            onCancel = null,
                            onEdit = { editing = item },
                            onSnooze = {
                                runStoreAction(item, snoozedFallback) {
                                    store.snooze(item.id, ReminderStore.DEFAULT_SNOOZE_MS)
                                }
                            },
                        )
                    }
                }
                if (current.otherHistory.isNotEmpty()) {
                    item(key = "hdr-history") {
                        ListHeader { Text(stringResource(R.string.reminders_group_history)) }
                    }
                    items(current.otherHistory, key = { "hist-${it.id}" }) { item ->
                        ReminderEntryCard(
                            item = item,
                            isZh = isZh,
                            busy = false,
                            controlsEnabled = false,
                            onPause = null,
                            onResume = null,
                            onCycleRepeat = null,
                            onCancel = null,
                            onSnooze = null,
                        )
                    }
                }
            }
        }
        item(key = "refresh") {
            FilledTonalButton(
                modifier = Modifier.fillMaxWidth(),
                enabled = controlsEnabled,
                onClick = { scope.launch { reload() } },
                label = {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_m3_refresh_24,
                        label = stringResource(
                            if (refreshing) R.string.reminders_action_refreshing else R.string.reminders_action_refresh,
                        ),
                    )
                },
            )
        }
    }

    val cancelTarget = pendingCancel
    AlertDialog(
        visible = cancelTarget != null,
        onDismissRequest = { pendingCancel = null },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(
                onClick = {
                    val target = pendingCancel
                    pendingCancel = null
                    if (target != null) {
                        runStoreAction(target, cancelledFallback) { store.cancel(target.id) }
                    }
                },
            )
        },
        dismissButton = {
            AlertDialogDefaults.DismissButton(onClick = { pendingCancel = null })
        },
        title = {
            Text(
                text = stringResource(R.string.reminders_cancel_confirm_title),
                textAlign = TextAlign.Center,
            )
        },
        text = {
            Text(
                text = stringResource(R.string.reminders_cancel_confirm_body, cancelTarget?.title.orEmpty()),
                textAlign = TextAlign.Center,
            )
        },
    )
}

@Composable
private fun ReminderReadinessCard(
    state: ReminderListState,
    onOpenAction: (ReminderReadinessAction) -> Unit,
) {
    val actions = reminderReadinessActions(state.readinessIssues)
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            CardHeaderRow(
                iconRes = R.drawable.ic_m3_warning_24,
                title = stringResource(R.string.reminders_warn_title),
                iconTint = MaterialTheme.colorScheme.error,
                titleColor = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.titleSmall,
                iconSize = 18.dp,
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
            actions.forEach { action ->
                FilledTonalButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onOpenAction(action) },
                    label = {
                        InlineIconLabel(
                            iconRes = if (action == ReminderReadinessAction.REQUEST_EXACT_ALARM) {
                                R.drawable.ic_m3_alarm_24
                            } else {
                                R.drawable.ic_drawer_settings
                            },
                            label = stringResource(readinessActionLabelRes(action)),
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun ReminderEntryCard(
    item: ReminderItemUi,
    isZh: Boolean,
    busy: Boolean,
    controlsEnabled: Boolean,
    onPause: (() -> Unit)?,
    onResume: (() -> Unit)?,
    onCycleRepeat: (() -> Unit)?,
    onCancel: (() -> Unit)?,
    onSnooze: (() -> Unit)?,
    onEdit: (() -> Unit)? = null,
) {
    val statusIcon = when {
        item.status == ReminderStatus.SCHEDULED && item.paused -> R.drawable.ic_m3_pause_24
        item.status == ReminderStatus.MISSED ||
            item.status == ReminderStatus.MISSED_NO_PERMISSION ||
            item.deliveryMode == ReminderStore.MODE_NOTIFICATION_DENIED -> R.drawable.ic_m3_warning_24
        item.status == ReminderStatus.SCHEDULED && item.repeat != ReminderRepeat.ONCE -> R.drawable.ic_m3_repeat_24
        item.status == ReminderStatus.CANCELLED -> R.drawable.ic_close_24
        else -> R.drawable.ic_m3_alarm_24
    }
    val statusTint = when {
        item.status == ReminderStatus.MISSED ||
            item.status == ReminderStatus.MISSED_NO_PERMISSION ||
            item.deliveryMode == ReminderStore.MODE_NOTIFICATION_DENIED -> MaterialTheme.colorScheme.error
        item.status == ReminderStatus.SCHEDULED && item.paused -> MaterialTheme.colorScheme.tertiary
        item.status == ReminderStatus.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.primary
    }
    // FilledTonalButton defaults to surfaceContainer; use surfaceContainerLow on the card so the button stays visible.
    TitleCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        contentPadding = SettingsLayout.RowContentPadding,
        title = {
            CardHeaderRow(
                iconRes = statusIcon,
                title = item.title,
                iconTint = statusTint,
                titleColor = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                iconSize = 18.dp,
            )
        },
        subtitle = {
            Text(
                text = formatReminderDisplayTime(item.dueLocal),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val isPausedScheduled = item.status == ReminderStatus.SCHEDULED && item.paused
                val meta = when {
                    isPausedScheduled -> reminderPausedLabel(isZh)
                    item.status == ReminderStatus.SCHEDULED -> stringResource(deliveryModeRes(item.deliveryMode))
                    else -> stringResource(reminderStatusRes(item.status))
                }
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        item.status == ReminderStatus.MISSED_NO_PERMISSION ||
                            (!isPausedScheduled && item.deliveryMode == ReminderStore.MODE_NOTIFICATION_DENIED) ->
                            MaterialTheme.colorScheme.error
                        isPausedScheduled -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Text(
                    text = reminderRepeatLabel(item.repeat, isZh),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item.repeat != ReminderRepeat.ONCE) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                if (item.status != ReminderStatus.SCHEDULED && item.paused) {
                    Text(
                        text = reminderPausedLabel(isZh),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (item.canPause && onPause != null) {
                    FilledTonalButton(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = controlsEnabled && !busy,
                        onClick = onPause,
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_m3_pause_24,
                                label = reminderPauseActionLabel(isZh),
                            )
                        },
                    )
                }
                if (item.canResume && onResume != null) {
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = controlsEnabled && !busy,
                        onClick = onResume,
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_m3_play_24,
                                label = reminderResumeActionLabel(isZh),
                            )
                        },
                    )
                }
                if (item.canEditRepeat && onCycleRepeat != null) {
                    FilledTonalButton(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = controlsEnabled && !busy,
                        onClick = onCycleRepeat,
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_m3_repeat_24,
                                label = reminderRepeatActionLabel(item.repeat, isZh),
                            )
                        },
                    )
                }
                if (onEdit != null) {
                    FilledTonalButton(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = controlsEnabled && !busy,
                        onClick = onEdit,
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_edit_24,
                                label = if (item.canSnooze) {
                                    if (isZh) "自定稍后时间" else "Custom snooze"
                                } else if (isZh) "编辑与延期" else "Edit or delay",
                            )
                        },
                    )
                }
                if (item.canCancel && onCancel != null) {
                    FilledTonalButton(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = controlsEnabled && !busy,
                        onClick = onCancel,
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_close_24,
                                label = stringResource(R.string.reminders_action_cancel),
                            )
                        },
                    )
                }
                if (item.canSnooze && onSnooze != null) {
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = controlsEnabled && !busy,
                        onClick = onSnooze,
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_m3_alarm_24,
                                label = stringResource(R.string.reminder_snooze_5_minutes),
                            )
                        },
                    )
                }
            }
        },
    )
}

@Composable
private fun ReminderEditor(
    item: ReminderItemUi,
    isZh: Boolean,
    enabled: Boolean,
    stale: Boolean,
    onBack: () -> Unit,
    onSave: (ReminderEdit) -> Unit,
) {
    BackHandler(onBack = onBack)
    var title by remember(item.id) { mutableStateOf(item.title) }
    var minutes by remember(item.id) { mutableStateOf("") }
    val edit = item.edit(title, minutes)
    val header = if (item.canSnooze) {
        if (isZh) "稍后提醒" else "Snooze"
    } else if (isZh) "编辑提醒" else "Edit reminder"
    SettingsScreenScaffold(state = rememberTransformingLazyColumnState(), onBack = onBack) { motion ->
        item { SettingsHeaderRow(title = header, motion = motion, onBack = onBack) }
        item {
            ReminderNoteCard("${item.title}\n${formatReminderDisplayTime(item.dueLocal)}", false)
        }
        if (!item.canSnooze) item {
            M3ESettingsTextField(
                value = title,
                onValueChange = { title = it },
                placeholder = if (isZh) "提醒标题" else "Reminder title",
                isError = title.trim().length !in 1..ReminderStore.MAX_TITLE_LENGTH,
                maxLines = 3,
            )
        }
        item {
            val hint = if (item.canSnooze) {
                if (isZh) "从现在起 1–1440 分钟" else "From now, 1–1440 min"
            } else if (isZh) "原时间顺延 1–1440 分钟，可留空" else "Add 1–1440 min to due time (optional)"
            Text(hint, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        }
        item {
            M3ESettingsTextField(
                value = minutes,
                onValueChange = { minutes = it },
                placeholder = if (isZh) "分钟" else "Minutes",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = minutes.isNotBlank() && item.edit(item.title, minutes) == null,
            )
        }
        if (stale) item {
            ReminderNoteCard(if (isZh) "提醒已变化，请返回刷新" else "Reminder changed. Go back and refresh.", true)
        }
        item {
            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled && !stale && edit != null,
                onClick = { edit?.let(onSave) },
                label = {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_check_24,
                        label = if (isZh) "保存" else "Save",
                    )
                },
            )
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

private fun isChineseLocale(configuration: Configuration): Boolean {
    val locale = if (!configuration.locales.isEmpty) configuration.locales[0] else Locale.getDefault()
    return locale.language.equals("zh", ignoreCase = true)
}

private fun reminderPausedLabel(isZh: Boolean): String = if (isZh) "已暂停" else "Paused"

private fun reminderPauseActionLabel(isZh: Boolean): String = if (isZh) "暂停" else "Pause"

private fun reminderResumeActionLabel(isZh: Boolean): String = if (isZh) "恢复" else "Resume"

private fun reminderRepeatActionLabel(repeat: ReminderRepeat, isZh: Boolean): String =
    if (isZh) "重复：${reminderRepeatLabel(repeat, true)}" else "Repeat: ${reminderRepeatLabel(repeat, false)}"

private fun reminderSummaryExtraText(recurring: Int, paused: Int, isZh: Boolean): String =
    if (isZh) "重复 $recurring · 已暂停 $paused" else "Recurring $recurring · Paused $paused"

private fun reminderPausedFallback(isZh: Boolean): String = if (isZh) "已暂停提醒" else "Reminder paused"

private fun reminderResumedFallback(isZh: Boolean): String = if (isZh) "已恢复提醒" else "Reminder resumed"

private fun reminderRepeatUpdatedFallback(repeat: ReminderRepeat, isZh: Boolean): String =
    if (isZh) "已设为${reminderRepeatLabel(repeat, true)}" else "Repeat set to ${reminderRepeatLabel(repeat, false)}"

private fun formatReminderDisplayTime(dueLocal: String): String =
    dueLocal.replace('T', ' ').substringBefore('.')

private fun buildReminderSettingsIntent(context: Context, action: ReminderReadinessAction): Intent? = when (action) {
    ReminderReadinessAction.OPEN_APP_NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }
    ReminderReadinessAction.OPEN_CHANNEL_SETTINGS -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, AndroidReminderNotifier.CHANNEL_ID)
        }
    } else {
        null
    }
    ReminderReadinessAction.REQUEST_EXACT_ALARM -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    } else {
        null
    }
}?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

private fun readinessActionLabelRes(action: ReminderReadinessAction): Int = when (action) {
    ReminderReadinessAction.OPEN_APP_NOTIFICATIONS -> R.string.reminders_action_open_notifications
    ReminderReadinessAction.OPEN_CHANNEL_SETTINGS -> R.string.reminders_action_open_channel
    ReminderReadinessAction.REQUEST_EXACT_ALARM -> R.string.reminders_action_request_exact_alarm
}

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
