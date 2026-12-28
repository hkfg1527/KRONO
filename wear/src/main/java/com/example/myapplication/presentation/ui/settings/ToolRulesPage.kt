package com.example.myapplication.presentation.ui.settings

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import com.example.myapplication.R
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.EffectiveModelSettings
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.RootChannel
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.RuntimeMode
import com.example.myapplication.agent.SettingsChangeBus
import com.example.myapplication.agent.ToolPermissionRule
import com.example.myapplication.agent.mcp.McpEndpointPolicy
import com.example.myapplication.agent.mcp.McpEndpointVerdict
import com.example.myapplication.agent.remote.ConsoleJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

internal const val TOOL_RULES_OPEN_BUTTON_TAG = "capabilities_open_tool_rules"
internal const val TOOL_RULES_RISK_NOTE_TAG = "tool_rules_risk_note"
internal const val TOOL_RULES_SUMMARY_TAG = "tool_rules_summary"
internal const val TOOL_RULES_RESET_BUTTON_TAG = "tool_rules_reset_button"
internal const val TOOL_RULES_RESET_DIALOG_TITLE_TAG = "tool_rules_reset_dialog_title"
internal const val TOOL_RULES_RESET_CONFIRM_TAG = "tool_rules_reset_confirm"
internal const val TOOL_RULES_RESET_DISMISS_TAG = "tool_rules_reset_dismiss"
internal const val TOOL_RULES_EXTRA_SECTION_TAG = "tool_rules_extra_section"
internal const val TOOL_RULES_EMPTY_TAG = "tool_rules_empty"
internal const val TOOL_RULES_ITEM_PREFIX = "tool_rules_item_"
internal const val TOOL_RULES_CYCLE_PREFIX = "tool_rules_cycle_"

private val toolRulesLock = Any()

internal data class ToolRuleRowItem(
    val name: String,
    val category: CapabilityCategory,
    val source: CapabilitySource,
    val directRule: ToolPermissionRule?,
    val effectiveRule: ToolPermissionRule,
    val inheritedExplicitRule: ToolPermissionRule? = null,
    val requiresApprovalAlways: Boolean = false,
    val conditionalWriteApproval: Boolean = false,
    val inModelCatalog: Boolean = false,
    val remoteToolName: String? = null,
    val isExtraSavedRule: Boolean = false,
)

internal data class ToolRulesSnapshot(
    val detached: Boolean = false,
    val rows: List<ToolRuleRowItem> = emptyList(),
    val extraRows: List<ToolRuleRowItem> = emptyList(),
    val rawRulesJson: String = AgentPreferences.DEFAULT_TOOL_RULES_JSON,
)

internal fun parseRawToolRulesMap(rawJson: String?): LinkedHashMap<String, Any?> {
    val out = LinkedHashMap<String, Any?>()
    if (rawJson.isNullOrBlank()) return out
    val parsed = ConsoleJson.parseObject(rawJson) ?: return out
    out.putAll(parsed)
    return out
}

internal fun parseValidToolRules(rawJson: String?): Map<String, ToolPermissionRule> {
    val out = LinkedHashMap<String, ToolPermissionRule>()
    for ((key, value) in parseRawToolRulesMap(rawJson)) {
        val name = key.trim()
        if (name.isEmpty()) continue
        val rule = ToolPermissionRule.fromStorage(value as? String) ?: continue
        out[name] = rule
    }
    return out
}

internal fun nextToolRule(current: ToolPermissionRule?): ToolPermissionRule? = when (current) {
    null -> ToolPermissionRule.ALLOW
    ToolPermissionRule.ALLOW -> ToolPermissionRule.ASK
    ToolPermissionRule.ASK -> ToolPermissionRule.DENY
    ToolPermissionRule.DENY -> null
}

/**
 * Updates or removes a single tool rule inside `toolRulesJson`, preserving all other keys
 * verbatim (including unknown tool names, aliases, and non-rule entries).
 */
internal fun updateToolRuleJson(
    rawJson: String,
    toolName: String,
    rule: ToolPermissionRule?,
): String {
    val key = toolName.trim()
    if (key.isEmpty()) return rawJson
    val map = parseRawToolRulesMap(rawJson)
    if (rule == null) {
        map.remove(key)
    } else {
        map[key] = rule.name.lowercase(Locale.ROOT)
    }
    return ConsoleJson.write(map)
}

internal fun persistToolRule(
    preferences: AgentPreferences,
    toolName: String,
    rule: ToolPermissionRule?,
): String = synchronized(toolRulesLock) {
    val updated = updateToolRuleJson(preferences.toolRulesJson, toolName, rule)
    preferences.toolRulesJson = updated
    SettingsChangeBus.bump()
    updated
}

internal fun resetToolRuleOverrides(preferences: AgentPreferences): String = synchronized(toolRulesLock) {
    val empty = AgentPreferences.DEFAULT_TOOL_RULES_JSON
    preferences.toolRulesJson = empty
    SettingsChangeBus.bump()
    empty
}

internal fun applyLocalToolRuleUpdate(
    snapshot: ToolRulesSnapshot,
    updatedJson: String,
    toolName: String,
    nextRule: ToolPermissionRule?,
): ToolRulesSnapshot {
    val key = toolName.trim()
    val updatedRows = snapshot.rows.map { row ->
        if (row.name != key) return@map row
        val effective = when {
            nextRule == ToolPermissionRule.DENY -> ToolPermissionRule.DENY
            row.inheritedExplicitRule == ToolPermissionRule.DENY -> ToolPermissionRule.DENY
            row.requiresApprovalAlways -> ToolPermissionRule.ASK
            row.inheritedExplicitRule == ToolPermissionRule.ASK -> ToolPermissionRule.ASK
            nextRule != null -> nextRule
            row.inheritedExplicitRule != null -> row.inheritedExplicitRule
            else -> row.effectiveRule
        }
        row.copy(directRule = nextRule, effectiveRule = effective)
    }
    val updatedExtras = snapshot.extraRows.mapNotNull { row ->
        if (row.name != key) row
        else if (nextRule == null) null
        else row.copy(directRule = nextRule, effectiveRule = nextRule)
    }
    return snapshot.copy(
        rows = updatedRows,
        extraRows = updatedExtras,
        rawRulesJson = updatedJson,
    )
}

private suspend fun loadToolRulesSnapshot(context: Context): ToolRulesSnapshot {
    val dependencies = RuntimeDependencies.from(context)
    val prefs = dependencies.preferences
    val rawJson = prefs.toolRulesJson
    if (prefs.runtimeMode == RuntimeMode.DETACHED) {
        val saved = parseValidToolRules(rawJson)
        return ToolRulesSnapshot(
            detached = true,
            extraRows = saved.map { (name, rule) ->
                ToolRuleRowItem(
                    name = name,
                    category = CapabilityCategory.OTHER,
                    source = CapabilitySource.BUILTIN,
                    directRule = rule,
                    effectiveRule = rule,
                    isExtraSavedRule = true,
                )
            },
            rawRulesJson = rawJson,
        )
    }

    val modelId = prefs.modelName
    val config = ModelConfigCodec.decode(prefs.modelConfigsJson).findById(modelId)
    val settings = EffectiveModelSettings.resolve(
        modelId,
        config,
        prefs.temperature.toDouble(),
        prefs.samplingTopP.toDouble(),
        prefs.maxOutputTokens,
        ReasoningEffort.fromStored(prefs.reasoningEffort),
    )
    val supportsTools = settings.capabilities.supportsToolCall
    val registry = dependencies.uiToolRegistry
    val definitions = registry.currentModelDefinitions(supportsTools, refreshRemote = false)
    val explicitRules = registry.parseToolRules(rawJson)
    val mcpSnapshot = registry.mcpTools.snapshot()
    val configuredEndpoint = (McpEndpointPolicy.parse(prefs.mcpEndpoint) as? McpEndpointVerdict.Accept)?.endpoint
    val rootAvailable = prefs.rootChannel != RootChannel.OFF && dependencies.privilege.status.value.rootAvailable
    val directoryConfig = CapabilityDirectoryConfig(
        supportsTools = supportsTools,
        securityMode = prefs.securityMode,
        approvalPolicy = prefs.toolApprovalPolicy,
        explicitRules = explicitRules,
        rootAvailable = rootAvailable,
        toolDeviceStatusEnabled = prefs.toolDeviceStatusEnabled,
        toolWeatherEnabled = prefs.toolWeatherEnabled,
        toolVibrateEnabled = prefs.toolVibrateEnabled,
        toolMatrixDensityEnabled = prefs.toolMatrixDensityEnabled,
        toolPowerModeEnabled = prefs.toolPowerModeEnabled,
        toolPersonalEnabled = prefs.toolPersonalEnabled,
        toolPlanningEnabled = prefs.toolPlanningEnabled,
        toolWorkspaceEnabled = prefs.toolWorkspaceEnabled,
        toolMonitorEnabled = prefs.toolMonitorEnabled,
        toolWebSearchEnabled = prefs.toolWebSearchEnabled,
        providerManagedSearchEnabled = prefs.providerManagedSearchEnabled,
        toolClockEnabled = prefs.toolClockEnabled,
        toolCalendarEnabled = prefs.toolCalendarEnabled,
        memoryEnabled = prefs.memoryEnabled,
        subAgentEnabled = prefs.subAgentEnabled,
        mcpEnabled = prefs.isMcpEnabled,
        mcpEndpointMatchesSnapshot = configuredEndpoint != null && mcpSnapshot.endpoint == configuredEndpoint,
        disabledMcpTools = registry.parseDisabledMcpTools(prefs.mcpDisabledToolsJson),
        cachedMcpTools = mcpSnapshot.tools,
        selfDefinedTools = registry.selfDefinedTools(),
    )
    val directory = buildCapabilityDirectory(definitions, directoryConfig)
    val emittedNames = directory.mapTo(HashSet()) { it.entry.name }
    val rows = directory.map { item ->
        val direct = explicitRules[item.entry.name]
        ToolRuleRowItem(
            name = item.entry.name,
            category = item.entry.category,
            source = item.source,
            directRule = direct,
            effectiveRule = item.effectiveRule,
            inheritedExplicitRule = item.entry.explicitRule?.takeIf { it != direct },
            requiresApprovalAlways = item.requiresApprovalAlways,
            conditionalWriteApproval = item.conditionalWriteApproval,
            inModelCatalog = item.inModelCatalog,
            remoteToolName = item.remoteToolName,
        )
    }
    val extraRows = explicitRules.entries
        .filter { (name, _) -> name !in emittedNames }
        .map { (name, rule) ->
            ToolRuleRowItem(
                name = name,
                category = CapabilityCategory.OTHER,
                source = CapabilitySource.BUILTIN,
                directRule = rule,
                effectiveRule = rule,
                isExtraSavedRule = true,
            )
        }
    return ToolRulesSnapshot(
        detached = false,
        rows = rows,
        extraRows = extraRows,
        rawRulesJson = rawJson,
    )
}

@Composable
internal fun ToolRulesPage(focusedName: String? = null, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val preferences = remember(context) { RuntimeDependencies.from(context).preferences }
    var snapshot by remember { mutableStateOf<ToolRulesSnapshot?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var loadFailed by remember { mutableStateOf(false) }

    suspend fun reload() {
        isLoading = true
        loadFailed = false
        try {
            snapshot = withContext(Dispatchers.IO) { loadToolRulesSnapshot(context) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            loadFailed = true
        } finally {
            isLoading = false
        }
    }

    LaunchedEffect(context) {
        reload()
    }

    ToolRulesContent(
        focusedName = focusedName,
        snapshot = snapshot,
        isLoading = isLoading,
        loadFailed = loadFailed,
        onCycleRule = { toolName, nextRule ->
            val updatedJson = persistToolRule(preferences, toolName, nextRule)
            snapshot = snapshot?.let { applyLocalToolRuleUpdate(it, updatedJson, toolName, nextRule) }
            scope.launch { reload() }
        },
        onResetOverrides = {
            val emptyJson = resetToolRuleOverrides(preferences)
            snapshot = snapshot?.let { current ->
                current.copy(
                    rows = current.rows.map { row ->
                        row.copy(
                            directRule = null,
                            inheritedExplicitRule = null,
                            effectiveRule = if (row.requiresApprovalAlways) ToolPermissionRule.ASK else row.effectiveRule,
                        )
                    },
                    extraRows = emptyList(),
                    rawRulesJson = emptyJson,
                )
            }
            scope.launch { reload() }
        },
        onBack = onBack,
    )
}

@Composable
internal fun ToolRulesContent(
    snapshot: ToolRulesSnapshot?,
    isLoading: Boolean,
    loadFailed: Boolean = false,
    onCycleRule: (toolName: String, nextRule: ToolPermissionRule?) -> Unit,
    onResetOverrides: () -> Unit,
    onBack: () -> Unit,
    focusedName: String? = null,
) {
    val context = LocalContext.current
    val isZh = LocalConfiguration.current.locales.get(0)?.language?.startsWith("zh") == true
    var showResetDialog by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf(ToolDirectoryQuery()) }

    BackHandler(enabled = !showResetDialog, onBack = onBack)

    val rawCount = remember(snapshot?.rawRulesJson) {
        parseRawToolRulesMap(snapshot?.rawRulesJson).size
    }
    val validOverrides = remember(snapshot?.rawRulesJson) {
        parseValidToolRules(snapshot?.rawRulesJson)
    }

    SettingsScreenScaffold(
        state = rememberTransformingLazyColumnState(),
        onBack = onBack,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "header") {
            SettingsHeaderRow(
                title = toolRuleLocalizedText(isZh, "工具策略管理", "Tool rules"),
                motion = motion,
                onBack = onBack,
            )
        }
        item(key = "risk-note") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(TOOL_RULES_RISK_NOTE_TAG),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                contentPadding = SettingsLayout.RowContentPadding,
            ) {
                CardHeaderRow(
                    iconRes = R.drawable.ic_m3_warning_24,
                    title = toolRuleLocalizedText(
                        isZh,
                        "单项策略优先于全局设置。拒绝优先，允许也不能跳过强制审批。",
                        "Tool rules override global settings. Denials take priority. Mandatory approval still applies.",
                    ),
                    iconTint = MaterialTheme.colorScheme.tertiary,
                    titleColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    iconSize = 16.dp,
                    maxLines = Int.MAX_VALUE,
                )
            }
        }
        if (isLoading && snapshot == null) {
            item(key = "loading") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = SettingsLayout.RowMinHeight),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = stringResource(R.string.settings_capabilities_loading),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
        if (loadFailed && snapshot == null) {
            item(key = "load-error") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = SettingsLayout.RowMinHeight),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                ) {
                    Text(
                        text = stringResource(R.string.settings_capabilities_load_error),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
        if (snapshot != null) {
            if (focusedName != null) {
                val target = snapshot.rows.firstOrNull { it.name == focusedName }
                    ?: snapshot.extraRows.firstOrNull { it.name == focusedName }
                if (target == null) {
                    item(key = "missing-tool") {
                        Text(toolRuleLocalizedText(isZh, "当前目录已无此工具", "Tool no longer listed"))
                    }
                } else {
                    item(key = "selected-rule") {
                        Card(modifier = Modifier.fillMaxWidth(), contentPadding = SettingsLayout.RowContentPadding) {
                            Text(target.name, style = MaterialTheme.typography.titleSmall)
                            Text(toolRuleLocalizedText(isZh, "当前生效 ${target.effectiveRule.name}",
                                "Effective ${target.effectiveRule.name}"))
                            if (target.requiresApprovalAlways || target.conditionalWriteApproval) {
                                Text(toolRuleLocalizedText(isZh, "强制审批条件仍生效", "Mandatory checks still apply"),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    for (choice in listOf(null, ToolPermissionRule.ALLOW, ToolPermissionRule.ASK, ToolPermissionRule.DENY)) {
                        item(key = "choice-$choice") {
                            RadioButton(
                                selected = target.directRule == choice,
                                onSelect = { if (target.directRule != choice) onCycleRule(target.name, choice) },
                                enabled = !isLoading,
                                label = {
                                    Text(stringResource(when (choice) {
                                        null -> R.string.capability_rule_inherited
                                        ToolPermissionRule.ALLOW -> R.string.capability_rule_allow
                                        ToolPermissionRule.ASK -> R.string.capability_rule_ask
                                        ToolPermissionRule.DENY -> R.string.capability_rule_deny
                                    }))
                                },
                                modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                            )
                        }
                    }
                }
                return@SettingsScreenScaffold
            }
            fun matches(row: ToolRuleRowItem) = query.matches(row, if (query.text.isBlank()) "" else
                capabilityDisplayName(context, row.name, row.remoteToolName, isZh))
            val visibleRows = snapshot.rows.filter(::matches)
            val visibleExtras = snapshot.extraRows.filter(::matches)
            item(key = "rule-search") {
                ToolDirectoryControls(query, isZh, rules = true) { query = it }
            }
            if (query != ToolDirectoryQuery()) item(key = "clear-search") {
                OutlinedButton(
                    onClick = { query = ToolDirectoryQuery() },
                    modifier = Modifier.fillMaxWidth(),
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_close_24,
                            label = toolRuleLocalizedText(isZh, "清除筛选", "Clear filters"),
                        )
                    },
                )
            }
            val allowCount = validOverrides.values.count { it == ToolPermissionRule.ALLOW }
            val askCount = validOverrides.values.count { it == ToolPermissionRule.ASK }
            val denyCount = validOverrides.values.count { it == ToolPermissionRule.DENY }
            item(key = "summary") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(TOOL_RULES_SUMMARY_TAG),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_shield_24,
                            label = toolRuleLocalizedText(
                                isZh,
                                "全部覆写 $rawCount · 允许 $allowCount · 询问 $askCount · 拒绝 $denyCount",
                                "All overrides $rawCount · Allow $allowCount · Ask $askCount · Deny $denyCount",
                            ),
                            iconTint = MaterialTheme.colorScheme.primary,
                            textColor = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        if (rawCount > 0) {
                            ProportionalBreakdownBar(
                                segments = listOf(
                                    BarSegment(allowCount, MaterialTheme.colorScheme.primary),
                                    BarSegment(askCount, MaterialTheme.colorScheme.tertiary),
                                    BarSegment(denyCount, MaterialTheme.colorScheme.error),
                                ),
                            )
                        }
                    }
                }
            }
            if (query == ToolDirectoryQuery()) item(key = "reset") {
                FilledTonalButton(
                    onClick = { showResetDialog = true },
                    enabled = rawCount > 0,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = SettingsLayout.RowMinHeight)
                        .testTag(TOOL_RULES_RESET_BUTTON_TAG),
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_refresh_24,
                            label = toolRuleLocalizedText(isZh, "重置覆写", "Reset overrides"),
                        )
                    },
                )
            }
            if (snapshot.detached) {
                item(key = "detached") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = SettingsLayout.RowMinHeight),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                        contentPadding = SettingsLayout.RowContentPadding,
                    ) {
                        Text(
                            text = stringResource(R.string.settings_capabilities_detached),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            } else if (visibleRows.isEmpty() && visibleExtras.isEmpty()) {
                item(key = "empty") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = SettingsLayout.RowMinHeight)
                            .testTag(TOOL_RULES_EMPTY_TAG),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        contentPadding = SettingsLayout.RowContentPadding,
                    ) {
                        Text(
                            text = if (query == ToolDirectoryQuery()) stringResource(R.string.settings_capabilities_empty)
                                else toolRuleLocalizedText(isZh, "没有匹配的策略", "No matching rules"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            val categories = listOf(
                CapabilityCategory.DEVICE to R.string.settings_capabilities_device,
                CapabilityCategory.FILES to R.string.settings_capabilities_files,
                CapabilityCategory.SEARCH to R.string.settings_capabilities_search,
                CapabilityCategory.DELEGATION to R.string.settings_capabilities_delegation,
                CapabilityCategory.OTHER to R.string.settings_capabilities_other,
            )
            for ((category, categoryRes) in categories) {
                val entries = visibleRows.filter { it.category == category }
                if (entries.isEmpty()) continue
                item(key = "header-$category") {
                    val categoryTitle = stringResource(categoryRes)
                    ListHeader {
                        Text("$categoryTitle (${entries.size})")
                    }
                }
                items(entries, key = { "rule-${it.name}" }) { row ->
                    ToolRuleCard(
                        row = row,
                        isZh = isZh,
                        onCycle = { onCycleRule(row.name, nextToolRule(row.directRule)) },
                    )
                }
            }

            if (visibleExtras.isNotEmpty()) {
                item(key = "header-extra") {
                    ListHeader(modifier = Modifier.testTag(TOOL_RULES_EXTRA_SECTION_TAG)) {
                        Text(
                            toolRuleLocalizedText(
                                isZh,
                                "其他已保存覆写 (${visibleExtras.size})",
                                "Other saved overrides (${visibleExtras.size})",
                            ),
                        )
                    }
                }
                items(visibleExtras, key = { "extra-${it.name}" }) { row ->
                    ToolRuleCard(
                        row = row,
                        isZh = isZh,
                        onCycle = { onCycleRule(row.name, nextToolRule(row.directRule)) },
                    )
                }
            }
        }
    }

    AlertDialog(
        visible = showResetDialog,
        onDismissRequest = { showResetDialog = false },
        title = {
            Text(
                text = toolRuleLocalizedText(isZh, "重置工具覆写", "Reset overrides"),
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag(TOOL_RULES_RESET_DIALOG_TITLE_TAG),
            )
        },
        text = {
            Text(
                text = toolRuleLocalizedText(
                    isZh,
                    "仅清空单工具策略覆写（toolRulesJson），不影响其他设置。",
                    "Clears only per-tool rule overrides (toolRulesJson). Other settings remain unchanged.",
                ),
                textAlign = TextAlign.Center,
            )
        },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(
                onClick = {
                    showResetDialog = false
                    onResetOverrides()
                },
                modifier = Modifier.testTag(TOOL_RULES_RESET_CONFIRM_TAG),
            )
        },
        dismissButton = {
            AlertDialogDefaults.DismissButton(
                onClick = { showResetDialog = false },
                modifier = Modifier.testTag(TOOL_RULES_RESET_DISMISS_TAG),
            )
        },
    )
}

@Composable
private fun ToolRuleCard(
    row: ToolRuleRowItem,
    isZh: Boolean,
    onCycle: () -> Unit,
) {
    val sourceLabel = when {
        row.isExtraSavedRule -> toolRuleLocalizedText(isZh, "已保存覆写", "Saved override")
        row.source == CapabilitySource.BUILTIN -> toolRuleLocalizedText(isZh, "内置", "Built-in")
        row.source == CapabilitySource.CUSTOM -> toolRuleLocalizedText(isZh, "自写", "Custom")
        else -> stringResource(R.string.settings_row_mcp_enabled)
    }
    val catalogLabel = when {
        row.isExtraSavedRule -> toolRuleLocalizedText(isZh, "不在当前清单", "Not in current catalog")
        row.inModelCatalog -> toolRuleLocalizedText(isZh, "已暴露", "Exposed")
        else -> toolRuleLocalizedText(isZh, "未暴露", "Not exposed")
    }
    val directLabel = stringResource(
        when (row.directRule) {
            ToolPermissionRule.ALLOW -> R.string.capability_rule_allow
            ToolPermissionRule.ASK -> R.string.capability_rule_ask
            ToolPermissionRule.DENY -> R.string.capability_rule_deny
            null -> R.string.capability_rule_inherited
        },
    )
    val nextRule = nextToolRule(row.directRule)
    val cycleLabel = "${toolRuleBadgeText(row.directRule, isZh)} → ${toolRuleBadgeText(nextRule, isZh)}"
    val statusIcon = when (row.effectiveRule) {
        ToolPermissionRule.ALLOW -> R.drawable.ic_m3_verified_24
        ToolPermissionRule.ASK -> R.drawable.ic_m3_lock_24
        ToolPermissionRule.DENY -> R.drawable.ic_m3_policy_block_24
    }
    val statusTint = when (row.effectiveRule) {
        ToolPermissionRule.ALLOW -> MaterialTheme.colorScheme.primary
        ToolPermissionRule.ASK -> MaterialTheme.colorScheme.tertiary
        ToolPermissionRule.DENY -> MaterialTheme.colorScheme.error
    }
    val nextIcon = when (nextRule) {
        ToolPermissionRule.ALLOW -> R.drawable.ic_m3_verified_24
        ToolPermissionRule.ASK -> R.drawable.ic_m3_lock_24
        ToolPermissionRule.DENY -> R.drawable.ic_m3_policy_block_24
        null -> R.drawable.ic_m3_shield_24
    }

    // FilledTonalButton defaults to surfaceContainer; keep the hosting card on surfaceContainerLow.
    TitleCard(
        title = {
            CardHeaderRow(
                iconRes = statusIcon,
                title = row.name,
                iconTint = statusTint,
                titleColor = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                iconSize = 18.dp,
            )
        },
        subtitle = {
            Text(
                text = "$sourceLabel · $catalogLabel",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = toolRuleLocalizedText(
                        isZh,
                        "当前：$directLabel · 生效 ${row.effectiveRule.name}",
                        "Current: $directLabel · Effective ${row.effectiveRule.name}",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (row.inheritedExplicitRule != null) {
                    Text(
                        text = toolRuleLocalizedText(
                            isZh,
                            "别名/分组规则：${row.inheritedExplicitRule.name}",
                            "Alias/group rule: ${row.inheritedExplicitRule.name}",
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (row.requiresApprovalAlways) {
                    Text(
                        text = toolRuleLocalizedText(
                            isZh,
                            "强制审批 · 设为 ALLOW 仍会询问",
                            "Always-approve · ALLOW still asks",
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                } else if (row.conditionalWriteApproval) {
                    Text(
                        text = toolRuleLocalizedText(
                            isZh,
                            "写操作需审批（只读可按策略放行）",
                            "Write actions ask (read-only follows policy)",
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val buttonModifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = SettingsLayout.RowMinHeight)
                    .testTag(TOOL_RULES_CYCLE_PREFIX + row.name)
                FilledTonalButton(
                    onClick = onCycle,
                    modifier = buttonModifier,
                    label = {
                        InlineIconLabel(
                            iconRes = nextIcon,
                            label = cycleLabel,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    },
                )
            }
        },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        contentPadding = SettingsLayout.RowContentPadding,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SettingsLayout.RowMinHeight)
            .testTag(TOOL_RULES_ITEM_PREFIX + row.name),
    )
}

private fun toolRuleBadgeText(rule: ToolPermissionRule?, isZh: Boolean): String = when (rule) {
    null -> toolRuleLocalizedText(isZh, "默认", "DEFAULT")
    ToolPermissionRule.ALLOW -> "ALLOW"
    ToolPermissionRule.ASK -> "ASK"
    ToolPermissionRule.DENY -> "DENY"
}

private fun toolRuleLocalizedText(isZh: Boolean, zh: String, en: String): String = if (isZh) zh else en
