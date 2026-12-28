package com.example.myapplication.presentation.ui.settings

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.LocalContentColor
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import com.example.myapplication.R
import com.example.myapplication.agent.AgentToolRegistry
import com.example.myapplication.agent.EffectiveModelSettings
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.RootChannel
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.RuntimeMode
import com.example.myapplication.agent.SearchToolGate
import com.example.myapplication.agent.SelfDefinedTool
import com.example.myapplication.agent.ShellPolicy
import com.example.myapplication.agent.SubAgentPolicy
import com.example.myapplication.agent.ToolApprovalPolicy
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.ToolPermissionRule
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.mcp.McpEndpointPolicy
import com.example.myapplication.agent.mcp.McpEndpointVerdict
import com.example.myapplication.agent.mcp.McpRegisteredTool
import com.example.myapplication.agent.toolbox.WatchTools
import com.example.myapplication.agent.tools.CalendarPolicy
import com.example.myapplication.agent.tools.WearClockPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val CAPABILITIES_FILTER_ALL_TAG = "capabilities_filter_all"
internal const val CAPABILITIES_FILTER_EXPOSED_TAG = "capabilities_filter_exposed"
internal const val CAPABILITIES_FILTER_RESTRICTED_TAG = "capabilities_filter_restricted"
internal const val CAPABILITIES_FILTER_DISABLED_TAG = "capabilities_filter_disabled"
internal const val CAPABILITIES_SUMMARY_TAG = "capabilities_summary"
internal const val CAPABILITIES_EMPTY_FILTER_TAG = "capabilities_empty_filter"
internal const val CAPABILITIES_TOOL_CARD_PREFIX = "capabilities_tool_"

internal enum class CapabilitySource {
    BUILTIN,
    CUSTOM,
    MCP,
}

internal enum class CapabilityRuntimeState {
    EXPOSED,
    RESTRICTED,
    DISABLED,
}

internal enum class CapabilityDirectoryFilter {
    ALL,
    EXPOSED,
    RESTRICTED,
    DISABLED,
}

internal enum class CapabilityUnavailableReason {
    TOGGLE_DISABLED,
    POLICY_DENY,
    PARENT_POLICY_DENY,
    ROOT_UNAVAILABLE,
    EXPERT_MODE_REQUIRED,
    SEARCH_FALLBACK_DISABLED,
    MCP_DISABLED,
    MCP_TOOL_DISABLED,
    MCP_CACHE_MISMATCH,
    MODEL_TEXT_ONLY,
    NOT_EXPOSED,
}

internal data class CapabilityDirectoryItem(
    val entry: CapabilityCatalogEntry,
    val source: CapabilitySource,
    val inModelCatalog: Boolean,
    val runtimeState: CapabilityRuntimeState,
    val effectiveRule: ToolPermissionRule,
    val requiresApprovalAlways: Boolean,
    val conditionalWriteApproval: Boolean = false,
    val unavailableReason: CapabilityUnavailableReason? = null,
    val remoteToolName: String? = null,
) {
    fun matchesFilter(filter: CapabilityDirectoryFilter): Boolean = when (filter) {
        CapabilityDirectoryFilter.ALL -> true
        CapabilityDirectoryFilter.EXPOSED -> inModelCatalog
        CapabilityDirectoryFilter.RESTRICTED -> runtimeState == CapabilityRuntimeState.RESTRICTED
        CapabilityDirectoryFilter.DISABLED -> runtimeState == CapabilityRuntimeState.DISABLED
    }
}

internal data class CapabilityDirectoryConfig(
    val supportsTools: Boolean = true,
    val securityMode: SecurityMode = SecurityMode.STANDARD,
    val approvalPolicy: ToolApprovalPolicy = ToolApprovalPolicy.RISKY,
    val explicitRules: Map<String, ToolPermissionRule> = emptyMap(),
    val rootAvailable: Boolean = false,
    val toolDeviceStatusEnabled: Boolean = true,
    val toolWeatherEnabled: Boolean = true,
    val toolVibrateEnabled: Boolean = true,
    val toolMatrixDensityEnabled: Boolean = true,
    val toolPowerModeEnabled: Boolean = true,
    val toolPersonalEnabled: Boolean = true,
    val toolPlanningEnabled: Boolean = true,
    val toolWorkspaceEnabled: Boolean = true,
    val toolMonitorEnabled: Boolean = true,
    val toolWebSearchEnabled: Boolean = true,
    val providerManagedSearchEnabled: Boolean = false,
    val toolClockEnabled: Boolean = true,
    val toolCalendarEnabled: Boolean = true,
    val memoryEnabled: Boolean = true,
    val subAgentEnabled: Boolean = false,
    val mcpEnabled: Boolean = false,
    val mcpEndpointMatchesSnapshot: Boolean = false,
    val disabledMcpTools: Set<String> = emptySet(),
    val cachedMcpTools: List<McpRegisteredTool> = emptyList(),
    val selfDefinedTools: List<SelfDefinedTool> = emptyList(),
)

internal data class CurrentCapabilitiesSnapshot(
    val detached: Boolean,
    val supportsTools: Boolean,
    val catalog: List<CapabilityCatalogEntry>,
    val directory: List<CapabilityDirectoryItem> = emptyList(),
)

internal enum class CurrentCapabilitiesLoadPhase {
    LOADING,
    READY,
    EMPTY,
    ERROR,
}

internal data class CurrentCapabilitiesUiState(
    val phase: CurrentCapabilitiesLoadPhase,
    val snapshot: CurrentCapabilitiesSnapshot? = null,
    val staleAfterError: Boolean = false,
)

internal sealed interface CurrentCapabilitiesLoadResult {
    data class Success(val snapshot: CurrentCapabilitiesSnapshot) : CurrentCapabilitiesLoadResult
    object Failure : CurrentCapabilitiesLoadResult
}

internal fun reduceCurrentCapabilitiesLoad(
    previous: CurrentCapabilitiesSnapshot?,
    result: CurrentCapabilitiesLoadResult,
): CurrentCapabilitiesUiState = when (result) {
    is CurrentCapabilitiesLoadResult.Success -> CurrentCapabilitiesUiState(
        phase = if (result.snapshot.catalog.isEmpty() && !result.snapshot.detached && result.snapshot.supportsTools) {
            CurrentCapabilitiesLoadPhase.EMPTY
        } else {
            CurrentCapabilitiesLoadPhase.READY
        },
        snapshot = result.snapshot,
    )
    CurrentCapabilitiesLoadResult.Failure -> CurrentCapabilitiesUiState(
        phase = CurrentCapabilitiesLoadPhase.ERROR,
        snapshot = previous,
        staleAfterError = previous != null,
    )
}

private val ALWAYS_ASK_EXTRA_TOOLS = setOf(
    "root_diagnose",
    "memory_update",
    "memory_forget",
    "copy_to_clipboard",
    "workspace_script",
)

private val CONDITIONAL_WRITE_APPROVAL_TOOLS = setOf(
    "personal",
    "plan",
    "reminder",
)

private fun stricterRule(rules: Iterable<ToolPermissionRule>): ToolPermissionRule? = when {
    ToolPermissionRule.DENY in rules -> ToolPermissionRule.DENY
    ToolPermissionRule.ASK in rules -> ToolPermissionRule.ASK
    ToolPermissionRule.ALLOW in rules -> ToolPermissionRule.ALLOW
    else -> null
}

private fun categoryForToolName(name: String): CapabilityCategory = when {
    name == "device" || name in WatchTools.actions.values -> CapabilityCategory.DEVICE
    name.startsWith("fs_") || name.startsWith("fs.") || name == "workspace_script" -> CapabilityCategory.FILES
    name == SearchToolGate.TOOL_LOCAL_SEARCH || name == SearchToolGate.TOOL_PROVIDER_SEARCH -> CapabilityCategory.SEARCH
    name == SubAgentPolicy.TOOL_NAME -> CapabilityCategory.DELEGATION
    else -> CapabilityCategory.OTHER
}

internal fun buildCapabilityDirectory(
    exposedDefinitions: List<ToolDefinition>,
    config: CapabilityDirectoryConfig,
): List<CapabilityDirectoryItem> {
    val exposedByName = exposedDefinitions.associateBy { it.name }
    val catalogByName = buildCapabilityCatalog(exposedDefinitions, config.explicitRules).associateBy { it.name }
    val customNames = config.selfDefinedTools.map { it.name }.toSet()
    val mcpByLocalName = config.cachedMcpTools.associateBy { it.localName }
    val emitted = LinkedHashSet<String>()
    val items = mutableListOf<CapabilityDirectoryItem>()

    fun explicitRuleFor(wireName: String, parentGroup: String? = null): ToolPermissionRule? {
        val canonical = WatchTools.wireAliases[wireName] ?: wireName
        val portable = canonical.replace('.', '_')
        val candidates = buildList {
            config.explicitRules[wireName]?.let(::add)
            config.explicitRules[portable]?.let(::add)
            config.explicitRules[canonical]?.let(::add)
            parentGroup?.let { config.explicitRules[it]?.let(::add) }
        }
        return stricterRule(candidates)
    }

    fun isAlwaysAsk(wireName: String, source: CapabilitySource): Boolean {
        val canonical = WatchTools.wireAliases[wireName] ?: wireName
        return source == CapabilitySource.MCP ||
            wireName in ALWAYS_ASK_EXTRA_TOOLS ||
            canonical in ALWAYS_ASK_EXTRA_TOOLS ||
            ShellPolicy.requiresApprovalAlways(canonical, customNames)
    }

    fun resolveEffectiveRule(
        wireName: String,
        source: CapabilitySource,
        directOverride: ToolPermissionRule?,
        alwaysAsk: Boolean,
    ): ToolPermissionRule {
        val canonical = WatchTools.wireAliases[wireName] ?: wireName
        if (directOverride == ToolPermissionRule.DENY) return ToolPermissionRule.DENY
        if (alwaysAsk) return ToolPermissionRule.ASK
        if (wireName == SearchToolGate.TOOL_PROVIDER_SEARCH &&
            config.explicitRules[SearchToolGate.TOOL_LOCAL_SEARCH] == ToolPermissionRule.ASK
        ) {
            return ToolPermissionRule.ASK
        }
        if (directOverride != null) return directOverride
        return when (config.approvalPolicy) {
            ToolApprovalPolicy.ALWAYS -> ToolPermissionRule.ASK
            ToolApprovalPolicy.NEVER -> ToolPermissionRule.ALLOW
            ToolApprovalPolicy.RISKY -> {
                if (config.securityMode == SecurityMode.NOVICE ||
                    canonical in AgentToolRegistry.RISK_REQUIRING_BUILTIN_TOOLS ||
                    wireName in AgentToolRegistry.RISK_REQUIRING_BUILTIN_TOOLS
                ) {
                    ToolPermissionRule.ASK
                } else {
                    ToolPermissionRule.ALLOW
                }
            }
        }
    }

    fun addItem(
        wireName: String,
        source: CapabilitySource,
        toggleEnabled: Boolean = true,
        parentGroup: String? = null,
        forcedUnavailableReason: CapabilityUnavailableReason? = null,
        remoteToolName: String? = null,
    ) {
        if (!emitted.add(wireName)) return
        val exposedEntry = catalogByName[wireName]
        val inCatalog = config.supportsTools && exposedEntry != null
        val explicit = exposedEntry?.explicitRule ?: explicitRuleFor(wireName, parentGroup)
        val alwaysAsk = isAlwaysAsk(wireName, source)
        val canonical = WatchTools.wireAliases[wireName] ?: wireName

        val unavailableReason = if (inCatalog) {
            null
        } else when {
            forcedUnavailableReason != null -> forcedUnavailableReason
            !toggleEnabled -> CapabilityUnavailableReason.TOGGLE_DISABLED
            parentGroup != null && config.explicitRules[parentGroup] == ToolPermissionRule.DENY ->
                CapabilityUnavailableReason.PARENT_POLICY_DENY
            explicit == ToolPermissionRule.DENY -> CapabilityUnavailableReason.POLICY_DENY
            !config.supportsTools -> CapabilityUnavailableReason.MODEL_TEXT_ONLY
            else -> CapabilityUnavailableReason.NOT_EXPOSED
        }

        val effectiveRule = if (!inCatalog && unavailableReason != null) {
            if (explicit == ToolPermissionRule.DENY) ToolPermissionRule.DENY
            else resolveEffectiveRule(wireName, source, explicit, alwaysAsk)
        } else {
            resolveEffectiveRule(wireName, source, explicit, alwaysAsk)
        }

        val runtimeState = when {
            inCatalog && (effectiveRule == ToolPermissionRule.ASK || alwaysAsk) ->
                CapabilityRuntimeState.RESTRICTED
            inCatalog -> CapabilityRuntimeState.EXPOSED
            unavailableReason == CapabilityUnavailableReason.TOGGLE_DISABLED ||
                unavailableReason == CapabilityUnavailableReason.MCP_DISABLED ||
                unavailableReason == CapabilityUnavailableReason.MCP_TOOL_DISABLED ->
                CapabilityRuntimeState.DISABLED
            else -> CapabilityRuntimeState.RESTRICTED
        }

        val entry = exposedEntry ?: CapabilityCatalogEntry(
            name = wireName,
            category = categoryForToolName(wireName),
            explicitRule = explicit,
        )
        items.add(
            CapabilityDirectoryItem(
                entry = entry,
                source = source,
                inModelCatalog = inCatalog,
                runtimeState = runtimeState,
                effectiveRule = effectiveRule,
                requiresApprovalAlways = alwaysAsk,
                conditionalWriteApproval = canonical in CONDITIONAL_WRITE_APPROVAL_TOOLS,
                unavailableReason = unavailableReason,
                remoteToolName = remoteToolName,
            ),
        )
    }

    // 1. Device grouped tool and individual action toggles.
    val deviceActions = listOf(
        "get_device_status" to config.toolDeviceStatusEnabled,
        "query_time_weather" to config.toolWeatherEnabled,
        "vibrate_device" to config.toolVibrateEnabled,
        "adjust_matrix_density" to config.toolMatrixDensityEnabled,
        "set_system_power_mode" to config.toolPowerModeEnabled,
    )
    val deviceRule = config.explicitRules["device"]
    if ("device" in exposedByName) {
        addItem("device", CapabilitySource.BUILTIN)
        deviceActions.forEach { (actionTool, enabled) ->
            val actionDenied = config.explicitRules[actionTool] == ToolPermissionRule.DENY
            if (!enabled || actionDenied) {
                addItem(
                    wireName = actionTool,
                    source = CapabilitySource.BUILTIN,
                    toggleEnabled = enabled,
                    parentGroup = "device",
                )
            }
        }
    } else {
        if (deviceRule == ToolPermissionRule.DENY) {
            addItem("device", CapabilitySource.BUILTIN)
            deviceActions.filter { !it.second }.forEach { (actionTool, _) ->
                addItem(
                    wireName = actionTool,
                    source = CapabilitySource.BUILTIN,
                    toggleEnabled = false,
                    parentGroup = "device",
                )
            }
        } else {
            deviceActions.forEach { (actionTool, enabled) ->
                addItem(
                    wireName = actionTool,
                    source = CapabilitySource.BUILTIN,
                    toggleEnabled = enabled,
                    parentGroup = "device",
                )
            }
        }
    }
    addItem("watch_settings", CapabilitySource.BUILTIN, toggleEnabled = config.toolDeviceStatusEnabled)
    addItem("time_calc", CapabilitySource.BUILTIN, toggleEnabled = config.toolWeatherEnabled)

    // 2. Workspace file tools (portable wire names match modelDefinitions()).
    val workspaceTools = listOf(
        "fs_read",
        "fs_write",
        "fs_edit",
        "fs_grep",
        "fs_glob",
        "fs_inspect",
        "fs_copy",
        "fs_compare",
        "fs_append",
        "workspace_script",
    )
    workspaceTools.forEach { name ->
        addItem(name, CapabilitySource.BUILTIN, toggleEnabled = config.toolWorkspaceEnabled)
    }

    // 3. Search tools and hosted fallback gate.
    val localSearchDenied = config.explicitRules[SearchToolGate.TOOL_LOCAL_SEARCH] == ToolPermissionRule.DENY
    addItem(
        SearchToolGate.TOOL_LOCAL_SEARCH,
        CapabilitySource.BUILTIN,
        toggleEnabled = config.toolWebSearchEnabled,
    )
    addItem(
        "web_fetch",
        CapabilitySource.BUILTIN,
        toggleEnabled = config.toolWebSearchEnabled,
    )
    val providerSearchUnavailable = when {
        !config.providerManagedSearchEnabled -> CapabilityUnavailableReason.TOGGLE_DISABLED
        config.explicitRules[SearchToolGate.TOOL_PROVIDER_SEARCH] == ToolPermissionRule.DENY ->
            CapabilityUnavailableReason.POLICY_DENY
        !config.toolWebSearchEnabled || localSearchDenied ->
            CapabilityUnavailableReason.SEARCH_FALLBACK_DISABLED
        !config.supportsTools -> CapabilityUnavailableReason.MODEL_TEXT_ONLY
        else -> null
    }
    addItem(
        SearchToolGate.TOOL_PROVIDER_SEARCH,
        CapabilitySource.BUILTIN,
        toggleEnabled = config.providerManagedSearchEnabled,
        forcedUnavailableReason = providerSearchUnavailable,
    )

    // 4. Clock, calendar, personal, planning, and monitor tools.
    listOf("clock_view", "next_alarm", WearClockPolicy.TOOL_SET_ALARM, WearClockPolicy.TOOL_START_TIMER)
        .forEach { addItem(it, CapabilitySource.BUILTIN, toggleEnabled = config.toolClockEnabled) }
    listOf("calendar_view", CalendarPolicy.TOOL_CREATE_EVENT)
        .forEach { addItem(it, CapabilitySource.BUILTIN, toggleEnabled = config.toolCalendarEnabled) }
    listOf("personal", "copy_to_clipboard")
        .forEach { addItem(it, CapabilitySource.BUILTIN, toggleEnabled = config.toolPersonalEnabled) }
    listOf("plan", "reminder")
        .forEach { addItem(it, CapabilitySource.BUILTIN, toggleEnabled = config.toolPlanningEnabled) }
    addItem("monitor", CapabilitySource.BUILTIN, toggleEnabled = config.toolMonitorEnabled)

    val rootDiagnoseUnavailable = when {
        !config.toolMonitorEnabled -> CapabilityUnavailableReason.TOGGLE_DISABLED
        config.explicitRules[ShellPolicy.TOOL_RUN_SHELL] == ToolPermissionRule.DENY ->
            CapabilityUnavailableReason.PARENT_POLICY_DENY
        config.explicitRules["root_diagnose"] == ToolPermissionRule.DENY ->
            CapabilityUnavailableReason.POLICY_DENY
        !config.rootAvailable -> CapabilityUnavailableReason.ROOT_UNAVAILABLE
        !config.supportsTools -> CapabilityUnavailableReason.MODEL_TEXT_ONLY
        else -> null
    }
    addItem(
        "root_diagnose",
        CapabilitySource.BUILTIN,
        toggleEnabled = config.toolMonitorEnabled,
        parentGroup = ShellPolicy.TOOL_RUN_SHELL,
        forcedUnavailableReason = rootDiagnoseUnavailable,
    )

    // 5. Long-term memory tools.
    listOf(ShellPolicy.TOOL_REMEMBER_FACT, "memory_search", "memory_update", "memory_forget")
        .forEach { addItem(it, CapabilitySource.BUILTIN, toggleEnabled = config.memoryEnabled) }

    // 6. Delegation gate (Expert mode + toggle).
    val subAgentUnavailable = when {
        !config.subAgentEnabled -> CapabilityUnavailableReason.TOGGLE_DISABLED
        config.explicitRules[SubAgentPolicy.TOOL_NAME] == ToolPermissionRule.DENY ->
            CapabilityUnavailableReason.POLICY_DENY
        !SubAgentPolicy.isEffective(config.securityMode, config.subAgentEnabled) ->
            CapabilityUnavailableReason.EXPERT_MODE_REQUIRED
        !config.supportsTools -> CapabilityUnavailableReason.MODEL_TEXT_ONLY
        else -> null
    }
    addItem(
        SubAgentPolicy.TOOL_NAME,
        CapabilitySource.BUILTIN,
        toggleEnabled = config.subAgentEnabled,
        forcedUnavailableReason = subAgentUnavailable,
    )

    // 7. Always-registered privileged & meta tools.
    listOf(
        ShellPolicy.TOOL_RUN_SHELL,
        ShellPolicy.TOOL_DEFINE_TOOL,
        ShellPolicy.TOOL_LIST_TOOLS,
        ShellPolicy.TOOL_REMOVE_TOOL,
    ).forEach { addItem(it, CapabilitySource.BUILTIN) }

    // 8. User self-defined tools.
    config.selfDefinedTools.forEach { tool ->
        addItem(tool.name, CapabilitySource.CUSTOM)
    }

    // 9. Cached MCP tools (never initiates a network call).
    config.cachedMcpTools.forEach { mcpTool ->
        val mcpUnavailable = when {
            !config.mcpEnabled -> CapabilityUnavailableReason.MCP_DISABLED
            mcpTool.disabledBy(config.disabledMcpTools) -> CapabilityUnavailableReason.MCP_TOOL_DISABLED
            config.explicitRules[mcpTool.localName] == ToolPermissionRule.DENY ->
                CapabilityUnavailableReason.POLICY_DENY
            !config.mcpEndpointMatchesSnapshot -> CapabilityUnavailableReason.MCP_CACHE_MISMATCH
            !config.supportsTools -> CapabilityUnavailableReason.MODEL_TEXT_ONLY
            else -> null
        }
        addItem(
            wireName = mcpTool.localName,
            source = CapabilitySource.MCP,
            toggleEnabled = config.mcpEnabled && !mcpTool.disabledBy(config.disabledMcpTools),
            forcedUnavailableReason = mcpUnavailable,
            remoteToolName = mcpTool.remote.name,
        )
    }

    // 10. Defensive catch-all so no tool returned by currentModelDefinitions() is ever dropped.
    exposedDefinitions.forEach { definition ->
        if (definition.name !in emitted) {
            val source = when {
                definition.name in customNames -> CapabilitySource.CUSTOM
                definition.name in mcpByLocalName -> CapabilitySource.MCP
                else -> CapabilitySource.BUILTIN
            }
            addItem(
                wireName = definition.name,
                source = source,
                remoteToolName = mcpByLocalName[definition.name]?.remote?.name,
            )
        }
    }

    return items
}

private fun CurrentCapabilitiesUiState.loadingWith(previous: CurrentCapabilitiesSnapshot?): CurrentCapabilitiesUiState =
    copy(phase = CurrentCapabilitiesLoadPhase.LOADING, snapshot = previous, staleAfterError = false)

private suspend fun loadCurrentCapabilities(context: Context): CurrentCapabilitiesSnapshot {
    val dependencies = RuntimeDependencies.from(context)
    val prefs = dependencies.preferences
    if (prefs.runtimeMode == RuntimeMode.DETACHED) {
        return CurrentCapabilitiesSnapshot(detached = true, supportsTools = false, catalog = emptyList())
    }
    val modelId = prefs.modelName
    val config = ModelConfigCodec.decode(prefs.modelConfigsJson).findById(modelId)
    val settings = EffectiveModelSettings.resolve(
        modelId, config, prefs.temperature.toDouble(), prefs.samplingTopP.toDouble(),
        prefs.maxOutputTokens, ReasoningEffort.fromStored(prefs.reasoningEffort),
    )
    val supportsTools = settings.capabilities.supportsToolCall
    val registry = dependencies.uiToolRegistry
    val definitions = registry.currentModelDefinitions(supportsTools, refreshRemote = false)
    val explicitRules = registry.parseToolRules()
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
        disabledMcpTools = registry.parseDisabledMcpTools(),
        cachedMcpTools = mcpSnapshot.tools,
        selfDefinedTools = registry.selfDefinedTools(),
    )
    return CurrentCapabilitiesSnapshot(
        detached = false,
        supportsTools = supportsTools,
        catalog = buildCapabilityCatalog(definitions, explicitRules),
        directory = buildCapabilityDirectory(definitions, directoryConfig),
    )
}

@Composable
internal fun CurrentCapabilitiesPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var uiState by remember {
        mutableStateOf(CurrentCapabilitiesUiState(CurrentCapabilitiesLoadPhase.LOADING))
    }
    var selectedFilter by remember { mutableStateOf(CapabilityDirectoryFilter.ALL) }
    var requestInFlight by remember { mutableStateOf(false) }
    var showToolRules by remember { mutableStateOf(false) }
    var focusedTool by remember { mutableStateOf<String?>(null) }
    val directoryState = rememberTransformingLazyColumnState()
    val queryState = remember { mutableStateOf(ToolDirectoryQuery()) }
    var refreshTick by remember { mutableStateOf(0) }

    suspend fun reloadCapabilities() {
        if (requestInFlight) return
        requestInFlight = true
        val previous = uiState.snapshot
        uiState = uiState.loadingWith(previous)
        try {
            val result = try {
                CurrentCapabilitiesLoadResult.Success(withContext(Dispatchers.IO) { loadCurrentCapabilities(context) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                CurrentCapabilitiesLoadResult.Failure
            }
            uiState = reduceCurrentCapabilitiesLoad(previous, result)
        } finally {
            requestInFlight = false
        }
    }

    if (showToolRules) {
        ToolRulesPage(focusedName = focusedTool, onBack = {
            showToolRules = false
            focusedTool = null
            refreshTick++
        })
        return
    }

    LaunchedEffect(context, refreshTick) {
        reloadCapabilities()
    }

    CurrentCapabilitiesDirectoryContent(
        uiState = uiState,
        selectedFilter = selectedFilter,
        onSelectFilter = { selectedFilter = it },
        onRefresh = { scope.launch { reloadCapabilities() } },
        onBack = onBack,
        onOpenToolRules = { showToolRules = true },
        onEditRule = {
            focusedTool = it
            showToolRules = true
        },
        listState = directoryState,
        queryState = queryState,
    )
}

@Composable
internal fun CurrentCapabilitiesDirectoryContent(
    uiState: CurrentCapabilitiesUiState,
    selectedFilter: CapabilityDirectoryFilter,
    onSelectFilter: (CapabilityDirectoryFilter) -> Unit,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    onOpenToolRules: (() -> Unit)? = null,
    onEditRule: ((String) -> Unit)? = null,
    listState: TransformingLazyColumnState = rememberTransformingLazyColumnState(),
    queryState: androidx.compose.runtime.MutableState<ToolDirectoryQuery> = remember { mutableStateOf(ToolDirectoryQuery()) },
) {
    var query by queryState
    val context = LocalContext.current
    val isZh = LocalConfiguration.current.locales.get(0)?.language?.startsWith("zh") == true

    SettingsScreenScaffold(
        state = listState,
        onBack = onBack,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "header") {
            SettingsHeaderRow(
                title = stringResource(R.string.settings_capabilities_title),
                motion = motion,
                onBack = onBack,
            )
        }
        item(key = "description") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                contentPadding = SettingsLayout.RowContentPadding,
            ) {
                Text(
                    text = stringResource(R.string.settings_capabilities_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item(key = "status") {
            CurrentCapabilitiesStatusContent(uiState, onRefresh)
        }
        if (onOpenToolRules != null) {
            item(key = "tool-rules") {
                FilledTonalButton(
                    onClick = onOpenToolRules,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = SettingsLayout.RowMinHeight)
                        .testTag(TOOL_RULES_OPEN_BUTTON_TAG),
                    label = {
                        InlineIconLabel(
                            iconRes = R.drawable.ic_m3_shield_24,
                            label = localizedText(isZh, "工具策略管理", "Tool rules"),
                        )
                    },
                )
            }
        }
        val data = uiState.snapshot
        if (data != null) when {
            data.detached -> {
                item(key = "detached") {
                    Card(
                        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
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
            }
            else -> {
                if (!data.supportsTools) {
                    item(key = "text-only") {
                        Card(
                            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                            contentPadding = SettingsLayout.RowContentPadding,
                        ) {
                            Text(
                                text = stringResource(R.string.settings_capabilities_text_model),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                } else if (data.catalog.isEmpty()) {
                    item(key = "empty") {
                        Card(
                            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                            contentPadding = SettingsLayout.RowContentPadding,
                        ) {
                            Text(
                                text = stringResource(R.string.settings_capabilities_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                val directoryItems = if (data.directory.isNotEmpty()) {
                    data.directory
                } else {
                    data.catalog.map { entry ->
                        val alwaysAsk = entry.name in ALWAYS_ASK_EXTRA_TOOLS ||
                            ShellPolicy.requiresApprovalAlways(entry.name, emptySet())
                        val effectiveRule = when {
                            entry.explicitRule == ToolPermissionRule.DENY -> ToolPermissionRule.DENY
                            alwaysAsk -> ToolPermissionRule.ASK
                            entry.explicitRule != null -> entry.explicitRule
                            else -> ToolPermissionRule.ALLOW
                        }
                        val inCatalog = data.supportsTools && effectiveRule != ToolPermissionRule.DENY
                        CapabilityDirectoryItem(
                            entry = entry,
                            source = CapabilitySource.BUILTIN,
                            inModelCatalog = inCatalog,
                            runtimeState = when {
                                inCatalog && (effectiveRule == ToolPermissionRule.ASK || alwaysAsk) ->
                                    CapabilityRuntimeState.RESTRICTED
                                inCatalog -> CapabilityRuntimeState.EXPOSED
                                else -> CapabilityRuntimeState.RESTRICTED
                            },
                            effectiveRule = effectiveRule,
                            requiresApprovalAlways = alwaysAsk,
                            conditionalWriteApproval = entry.name in CONDITIONAL_WRITE_APPROVAL_TOOLS,
                            unavailableReason = if (!data.supportsTools) CapabilityUnavailableReason.MODEL_TEXT_ONLY else null,
                        )
                    }
                }

                if (directoryItems.isNotEmpty()) {
                    val matches = directoryItems.filter {
                        query.matches(it, if (query.text.isBlank()) "" else
                            capabilityDisplayName(context, it.entry.name, it.remoteToolName, isZh))
                    }
                    val exposedCount = matches.count { it.inModelCatalog }
                    val exposedActiveCount = matches.count {
                        it.inModelCatalog && it.runtimeState == CapabilityRuntimeState.EXPOSED
                    }
                    val restrictedCount = matches.count { it.runtimeState == CapabilityRuntimeState.RESTRICTED }
                    val disabledCount = matches.count { it.runtimeState == CapabilityRuntimeState.DISABLED }
                    item(key = "directory-search") {
                        ToolDirectoryControls(query, isZh, rules = false) { query = it }
                    }
                    if (query != ToolDirectoryQuery()) item(key = "clear-search") {
                        OutlinedButton(
                            onClick = { query = ToolDirectoryQuery(); onSelectFilter(CapabilityDirectoryFilter.ALL) },
                            modifier = Modifier.fillMaxWidth(),
                            label = {
                                InlineIconLabel(
                                    iconRes = R.drawable.ic_close_24,
                                    label = localizedText(isZh, "清除筛选", "Clear filters"),
                                )
                            },
                        )
                    }
                    item(key = "summary") {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(CAPABILITIES_SUMMARY_TAG),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                            contentPadding = SettingsLayout.RowContentPadding,
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                InlineIconLabel(
                                    iconRes = R.drawable.ic_m3_info_24,
                                    label = localizedText(
                                        isZh = isZh,
                                        zh = "已暴露 $exposedCount · 受限 $restrictedCount · 已禁用 $disabledCount",
                                        en = "Exposed $exposedCount · Restricted $restrictedCount · Disabled $disabledCount",
                                    ),
                                    iconTint = MaterialTheme.colorScheme.primary,
                                    textColor = MaterialTheme.colorScheme.onSurface,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                                ProportionalBreakdownBar(
                                    segments = listOf(
                                        BarSegment(exposedActiveCount, MaterialTheme.colorScheme.primary),
                                        BarSegment(restrictedCount, MaterialTheme.colorScheme.tertiary),
                                        BarSegment(disabledCount, MaterialTheme.colorScheme.outlineVariant),
                                    ),
                                )
                            }
                        }
                    }
                    item(key = "filters") {
                        CapabilityFilterGrid(
                            selectedFilter = selectedFilter,
                            allCount = matches.size,
                            exposedCount = exposedCount,
                            restrictedCount = restrictedCount,
                            disabledCount = disabledCount,
                            isZh = isZh,
                            onSelectFilter = onSelectFilter,
                        )
                    }
                    val filteredItems = matches.filter { it.matchesFilter(selectedFilter) }
                    if (filteredItems.isEmpty()) {
                        item(key = "empty-filter") {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = SettingsLayout.RowMinHeight)
                                    .testTag(CAPABILITIES_EMPTY_FILTER_TAG),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                                contentPadding = SettingsLayout.RowContentPadding,
                            ) {
                                Text(
                                    text = localizedText(
                                        isZh = isZh,
                                        zh = "当前筛选下无匹配工具",
                                        en = "No tools match this filter.",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    } else {
                        val categories = listOf(
                            CapabilityCategory.DEVICE to R.string.settings_capabilities_device,
                            CapabilityCategory.FILES to R.string.settings_capabilities_files,
                            CapabilityCategory.SEARCH to R.string.settings_capabilities_search,
                            CapabilityCategory.DELEGATION to R.string.settings_capabilities_delegation,
                            CapabilityCategory.OTHER to R.string.settings_capabilities_other,
                        )
                        for ((category, categoryRes) in categories) {
                            val entries = filteredItems.filter { it.entry.category == category }
                            if (entries.isEmpty()) continue
                            item(key = "category-$category") {
                                val categoryTitle = stringResource(categoryRes)
                                ListHeader {
                                    Text("$categoryTitle (${entries.size})")
                                }
                            }
                            items(entries, key = { "tool-${it.entry.name}" }) { toolItem ->
                                CapabilityToolCard(
                                    item = toolItem,
                                    categoryLabel = stringResource(categoryRes),
                                    isZh = isZh,
                                    onEditRule = onEditRule,
                                )
                            }
                        }
                    }
                }
                item(key = "child-note") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        contentPadding = SettingsLayout.RowContentPadding,
                    ) {
                        Text(
                            text = stringResource(R.string.settings_capabilities_child),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CapabilityFilterGrid(
    selectedFilter: CapabilityDirectoryFilter,
    allCount: Int,
    exposedCount: Int,
    restrictedCount: Int,
    disabledCount: Int,
    isZh: Boolean,
    onSelectFilter: (CapabilityDirectoryFilter) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            CapabilityFilterChip(
                iconRes = R.drawable.ic_m3_filter_24,
                label = localizedText(isZh, "全部", "All"),
                count = allCount,
                selected = selectedFilter == CapabilityDirectoryFilter.ALL,
                tag = CAPABILITIES_FILTER_ALL_TAG,
                iconTint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
                onClick = { onSelectFilter(CapabilityDirectoryFilter.ALL) },
            )
            CapabilityFilterChip(
                iconRes = R.drawable.ic_m3_verified_24,
                label = localizedText(isZh, "已暴露", "Exposed"),
                count = exposedCount,
                selected = selectedFilter == CapabilityDirectoryFilter.EXPOSED,
                tag = CAPABILITIES_FILTER_EXPOSED_TAG,
                iconTint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
                onClick = { onSelectFilter(CapabilityDirectoryFilter.EXPOSED) },
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            CapabilityFilterChip(
                iconRes = R.drawable.ic_m3_lock_24,
                label = localizedText(isZh, "受限", "Restricted"),
                count = restrictedCount,
                selected = selectedFilter == CapabilityDirectoryFilter.RESTRICTED,
                tag = CAPABILITIES_FILTER_RESTRICTED_TAG,
                iconTint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.weight(1f),
                onClick = { onSelectFilter(CapabilityDirectoryFilter.RESTRICTED) },
            )
            CapabilityFilterChip(
                iconRes = R.drawable.ic_m3_policy_block_24,
                label = localizedText(isZh, "已禁用", "Disabled"),
                count = disabledCount,
                selected = selectedFilter == CapabilityDirectoryFilter.DISABLED,
                tag = CAPABILITIES_FILTER_DISABLED_TAG,
                iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                onClick = { onSelectFilter(CapabilityDirectoryFilter.DISABLED) },
            )
        }
    }
}

@Composable
private fun CapabilityFilterChip(
    @DrawableRes iconRes: Int,
    label: String,
    count: Int,
    selected: Boolean,
    tag: String,
    iconTint: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val chipModifier = modifier
        .heightIn(min = 60.dp)
        .semantics {
            this.selected = selected
            contentDescription = "$label $count"
        }
        .testTag(tag)
    val contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
    val shape = when (tag) {
        CAPABILITIES_FILTER_ALL_TAG -> RoundedCornerShape(28.dp, 12.dp, 12.dp, 12.dp)
        CAPABILITIES_FILTER_EXPOSED_TAG -> RoundedCornerShape(12.dp, 28.dp, 12.dp, 12.dp)
        CAPABILITIES_FILTER_RESTRICTED_TAG -> RoundedCornerShape(12.dp, 12.dp, 12.dp, 28.dp)
        else -> RoundedCornerShape(12.dp, 12.dp, 28.dp, 12.dp)
    }
    val tileContent: @Composable () -> Unit = {
        BentoIconTileContent(
            iconRes = iconRes,
            label = label,
            count = count.toString(),
            iconTint = if (selected) LocalContentColor.current else iconTint,
            labelColor = LocalContentColor.current,
            countColor = if (selected) LocalContentColor.current else MaterialTheme.colorScheme.onSurface,
            iconSize = 18.dp,
            maxLines = 1,
        )
    }
    if (selected) {
        Button(
            shape = shape,
            onClick = onClick,
            modifier = chipModifier,
            contentPadding = contentPadding,
            label = { tileContent() },
        )
    } else {
        FilledTonalButton(
            shape = shape,
            onClick = onClick,
            modifier = chipModifier,
            contentPadding = contentPadding,
            label = { tileContent() },
        )
    }
}

@Composable
private fun CapabilityToolCard(
    item: CapabilityDirectoryItem,
    categoryLabel: String,
    isZh: Boolean,
    onEditRule: ((String) -> Unit)?,
) {
    val sourceLabel = when (item.source) {
        CapabilitySource.BUILTIN -> localizedText(isZh, "内置", "Built-in")
        CapabilitySource.CUSTOM -> localizedText(isZh, "自写", "Custom")
        CapabilitySource.MCP -> stringResource(R.string.settings_row_mcp_enabled)
    }
    val ruleLabel = stringResource(
        when (item.entry.explicitRule) {
            ToolPermissionRule.ALLOW -> R.string.capability_rule_allow
            ToolPermissionRule.ASK -> R.string.capability_rule_ask
            ToolPermissionRule.DENY -> R.string.capability_rule_deny
            null -> R.string.capability_rule_inherited
        },
    )
    val approvalNote = when {
        !item.inModelCatalog && item.effectiveRule == ToolPermissionRule.DENY ->
            localizedText(isZh, "DENY · 已拒绝", "DENY · Blocked")
        item.requiresApprovalAlways ->
            localizedText(isZh, "ASK · 强制每次审批", "ASK · Always asks")
        item.effectiveRule == ToolPermissionRule.ASK ->
            localizedText(isZh, "ASK · 需实时审批", "ASK · Approval required")
        item.conditionalWriteApproval && item.inModelCatalog ->
            localizedText(isZh, "ALLOW · 写操作需审批", "ALLOW · Write actions ask")
        item.inModelCatalog ->
            localizedText(isZh, "ALLOW · 按策略放行", "ALLOW · Permitted by policy")
        else ->
            "${item.effectiveRule.name} · $ruleLabel"
    }
    val statusText = when {
        item.inModelCatalog && item.runtimeState == CapabilityRuntimeState.EXPOSED ->
            localizedText(isZh, "当前已暴露 · 可调用", "Exposed · Active")
        item.inModelCatalog ->
            localizedText(isZh, "当前已暴露 · 受审批约束", "Exposed · Approval gated")
        item.runtimeState == CapabilityRuntimeState.DISABLED ->
            localizedText(isZh, "已禁用", "Disabled")
        else ->
            "${stringResource(R.string.ui_history_unavailable)} · ${stringResource(R.string.profile_admission_blocked)}"
    }
    val statusColor = when {
        item.inModelCatalog && item.runtimeState == CapabilityRuntimeState.EXPOSED ->
            MaterialTheme.colorScheme.primary
        item.inModelCatalog ->
            MaterialTheme.colorScheme.tertiary
        item.runtimeState == CapabilityRuntimeState.DISABLED ->
            MaterialTheme.colorScheme.onSurfaceVariant
        else ->
            MaterialTheme.colorScheme.error
    }
    val containerColor = when {
        item.inModelCatalog && item.runtimeState == CapabilityRuntimeState.EXPOSED ->
            MaterialTheme.colorScheme.surfaceContainer
        else ->
            MaterialTheme.colorScheme.surfaceContainerLow
    }
    val displayTitle = capabilityDisplayName(LocalContext.current, item.entry.name, item.remoteToolName, isZh)
    val subtitleText = if (displayTitle == item.entry.name) {
        "$categoryLabel · $sourceLabel"
    } else {
        "${item.entry.name} · $categoryLabel · $sourceLabel"
    }
    val reasonText = item.unavailableReason?.let { unavailableReasonText(it, isZh) }

    val statusIcon = when {
        item.inModelCatalog && item.runtimeState == CapabilityRuntimeState.EXPOSED ->
            R.drawable.ic_m3_verified_24
        item.inModelCatalog ->
            R.drawable.ic_m3_lock_24
        item.runtimeState == CapabilityRuntimeState.DISABLED ->
            R.drawable.ic_m3_policy_block_24
        else ->
            R.drawable.ic_m3_warning_24
    }
    TitleCard(
        title = {
            CardHeaderRow(
                iconRes = statusIcon,
                title = displayTitle,
                iconTint = statusColor,
                titleColor = if (item.inModelCatalog) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                style = MaterialTheme.typography.titleSmall,
                iconSize = 18.dp,
            )
        },
        subtitle = {
            Text(
                text = subtitleText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                )
                Text(
                    text = localizedText(isZh, "策略：$ruleLabel · $approvalNote", "Policy: $ruleLabel · $approvalNote"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (reasonText != null) {
                    Text(
                        text = reasonText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (item.runtimeState == CapabilityRuntimeState.DISABLED) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }
                if (onEditRule != null) {
                    Button(
                        onClick = { onEditRule(item.entry.name) },
                        modifier = Modifier.fillMaxWidth(),
                        label = {
                            InlineIconLabel(
                                iconRes = R.drawable.ic_edit_24,
                                label = localizedText(isZh, "编辑策略", "Edit policy"),
                            )
                        },
                    )
                }
            }
        },
        colors = CardDefaults.cardColors(containerColor = containerColor),
        contentPadding = SettingsLayout.RowContentPadding,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SettingsLayout.RowMinHeight)
            .testTag(CAPABILITIES_TOOL_CARD_PREFIX + item.entry.name),
    )
}

internal fun capabilityDisplayName(context: Context, name: String, remoteToolName: String?, isZh: Boolean): String {
    val resId = when (name) {
        "device" -> R.string.tool_chip_device
        "get_device_status" -> R.string.settings_row_tool_device_status
        "query_time_weather" -> R.string.settings_row_tool_weather
        "vibrate_device" -> R.string.settings_row_tool_vibrate
        "adjust_matrix_density" -> R.string.settings_row_tool_matrix_density
        "set_system_power_mode" -> R.string.settings_row_tool_power_mode
        "personal" -> R.string.tool_chip_personal
        "plan" -> R.string.tool_chip_plan
        "reminder" -> R.string.tool_chip_reminder
        "copy_to_clipboard" -> R.string.tool_chip_copy_to_clipboard
        "monitor" -> R.string.tool_chip_monitor
        "root_diagnose" -> R.string.tool_chip_root_diagnose
        "time_calc" -> R.string.tool_chip_time_calc
        "web_search" -> R.string.tools_name_web_search
        "provider_web_search" -> R.string.tool_chip_provider_web_search
        "web_fetch" -> R.string.tool_chip_web_fetch
        "calendar_view" -> R.string.tool_chip_calendar_view
        "create_calendar_event" -> R.string.tool_chip_create_calendar_event
        "clock_view" -> R.string.tool_chip_clock_view
        "next_alarm" -> R.string.tool_chip_next_alarm
        "set_alarm" -> R.string.tool_chip_set_alarm
        "start_timer" -> R.string.tool_chip_start_timer
        "run_shell" -> R.string.tool_chip_run_shell
        "memory_search" -> R.string.tool_chip_memory_search
        "memory_update" -> R.string.tool_chip_memory_update
        "memory_forget" -> R.string.tool_chip_memory_forget
        "remember_fact" -> R.string.tool_chip_remember_fact
        "fs_read", "fs.read" -> R.string.tool_chip_fs_read
        "fs_write", "fs.write" -> R.string.tool_chip_fs_write
        "fs_edit", "fs.edit" -> R.string.tool_chip_fs_edit
        "fs_grep", "fs.grep" -> R.string.tool_chip_fs_grep
        "fs_glob", "fs.glob" -> R.string.tool_chip_fs_glob
        "fs_inspect" -> R.string.tool_chip_fs_inspect
        "fs_copy" -> R.string.tool_chip_fs_copy
        "fs_append" -> R.string.tool_chip_fs_append
        "fs_compare" -> R.string.tool_chip_fs_compare
        "run_subagent" -> R.string.tool_chip_run_subagent
        "define_tool" -> R.string.tool_chip_define_tool
        "list_tools" -> R.string.tool_chip_list_tools
        "remove_tool" -> R.string.tool_chip_remove_tool
        "watch_settings" -> R.string.tool_chip_watch_settings
        else -> null
    }
    return when {
        resId != null -> context.getString(resId)
        name == "workspace_script" -> localizedText(isZh, "工作区脚本", "Workspace script")
        !remoteToolName.isNullOrBlank() -> remoteToolName
        else -> name
    }
}

private fun unavailableReasonText(reason: CapabilityUnavailableReason, isZh: Boolean): String = when (reason) {
    CapabilityUnavailableReason.TOGGLE_DISABLED ->
        localizedText(isZh, "原因：对应设置开关已关闭", "Reason: Disabled in tool settings")
    CapabilityUnavailableReason.POLICY_DENY ->
        localizedText(isZh, "原因：被单工具策略拒绝（DENY）", "Reason: Blocked by tool DENY rule")
    CapabilityUnavailableReason.PARENT_POLICY_DENY ->
        localizedText(isZh, "原因：被所属分组/前置策略拒绝（DENY）", "Reason: Blocked by parent DENY policy")
    CapabilityUnavailableReason.ROOT_UNAVAILABLE ->
        localizedText(isZh, "原因：Root 通道未启用或不可用", "Reason: Root channel is off or unavailable")
    CapabilityUnavailableReason.EXPERT_MODE_REQUIRED ->
        localizedText(isZh, "原因：仅专家安全模式下生效", "Reason: Requires Expert security mode")
    CapabilityUnavailableReason.SEARCH_FALLBACK_DISABLED ->
        localizedText(isZh, "原因：本地检索已关闭或被拒，托管回退不可用", "Reason: Local search is off or denied; fallback unavailable")
    CapabilityUnavailableReason.MCP_DISABLED ->
        localizedText(isZh, "原因：MCP 总开关已关闭", "Reason: MCP switch is off")
    CapabilityUnavailableReason.MCP_TOOL_DISABLED ->
        localizedText(isZh, "原因：已在禁用 MCP 工具列表中", "Reason: Listed in disabled MCP tools")
    CapabilityUnavailableReason.MCP_CACHE_MISMATCH ->
        localizedText(isZh, "原因：MCP 缓存与当前端点不一致", "Reason: Cached MCP tools do not match current endpoint")
    CapabilityUnavailableReason.MODEL_TEXT_ONLY ->
        localizedText(isZh, "原因：当前模型仅支持文本，不暴露工具", "Reason: Current model is text-only")
    CapabilityUnavailableReason.NOT_EXPOSED ->
        localizedText(isZh, "原因：未出现在当前模型出站工具清单中", "Reason: Not exposed in current model definitions")
}

private fun localizedText(isZh: Boolean, zh: String, en: String): String = if (isZh) zh else en

@Composable
internal fun CurrentCapabilitiesStatusContent(
    state: CurrentCapabilitiesUiState,
    onRefresh: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = state.phase != CurrentCapabilitiesLoadPhase.LOADING,
            onClick = onRefresh,
        ) {
            InlineIconLabel(
                iconRes = R.drawable.ic_m3_refresh_24,
                label = stringResource(R.string.settings_capabilities_refresh),
            )
        }
        when {
            state.phase == CurrentCapabilitiesLoadPhase.LOADING && state.snapshot == null -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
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
            state.phase == CurrentCapabilitiesLoadPhase.LOADING -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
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
                            text = stringResource(R.string.settings_capabilities_refreshing),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            state.phase == CurrentCapabilitiesLoadPhase.ERROR && state.snapshot == null -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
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
        if (state.staleAfterError) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                contentPadding = SettingsLayout.RowContentPadding,
            ) {
                Text(
                    text = stringResource(R.string.settings_capabilities_stale),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
