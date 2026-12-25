package com.example.myapplication.presentation.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.EffectiveModelSettings
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.RuntimeMode
import com.example.myapplication.agent.ToolPermissionRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class CurrentCapabilitiesSnapshot(
    val detached: Boolean,
    val supportsTools: Boolean,
    val catalog: List<CapabilityCatalogEntry>,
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

private fun CurrentCapabilitiesUiState.loadingWith(previous: CurrentCapabilitiesSnapshot?): CurrentCapabilitiesUiState =
    copy(phase = CurrentCapabilitiesLoadPhase.LOADING, snapshot = previous, staleAfterError = false)

private suspend fun loadCurrentCapabilities(context: android.content.Context): CurrentCapabilitiesSnapshot {
    val dependencies = RuntimeDependencies.from(context)
    val prefs = dependencies.preferences
    if (prefs.runtimeMode == RuntimeMode.DETACHED) {
        return CurrentCapabilitiesSnapshot(detached = true, supportsTools = false, catalog = emptyList())
    }
    val modelId = prefs.modelName
    val config = ModelConfigCodec.decode(prefs.modelConfigsJson).findById(modelId)
    val settings = EffectiveModelSettings.resolve(
        modelId, config, prefs.temperature.toDouble(), prefs.samplingTopP.toDouble(),
        prefs.maxOutputTokens, ReasoningEffort.fromStored(prefs.reasoningEffort)
    )
    val supportsTools = settings.capabilities.supportsToolCall
    val definitions = dependencies.uiToolRegistry.currentModelDefinitions(supportsTools, refreshRemote = false)
    return CurrentCapabilitiesSnapshot(
        detached = false,
        supportsTools = supportsTools,
        catalog = buildCapabilityCatalog(definitions, dependencies.uiToolRegistry.parseToolRules()),
    )
}

@Composable
internal fun CurrentCapabilitiesPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var uiState by remember {
        mutableStateOf(CurrentCapabilitiesUiState(CurrentCapabilitiesLoadPhase.LOADING))
    }
    var requestInFlight by remember { mutableStateOf(false) }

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

    LaunchedEffect(context) {
        reloadCapabilities()
    }

    SettingsScreenScaffold(state = rememberTransformingLazyColumnState(), onBack = onBack) { _ ->
        item { Text(stringResource(R.string.settings_capabilities_title)) }
        item { Text(stringResource(R.string.settings_capabilities_description)) }
        val data = uiState.snapshot
        item {
            CurrentCapabilitiesStatusContent(uiState) {
                scope.launch { reloadCapabilities() }
            }
        }
        if (data != null) when {
            data.detached -> item { Text(stringResource(R.string.settings_capabilities_detached)) }
            !data.supportsTools -> item { Text(stringResource(R.string.settings_capabilities_text_model)) }
            else -> {
                if (data.catalog.isEmpty()) {
                    item { Text(stringResource(R.string.settings_capabilities_empty)) }
                }
                val categories = listOf(
                    CapabilityCategory.DEVICE to R.string.settings_capabilities_device,
                    CapabilityCategory.FILES to R.string.settings_capabilities_files,
                    CapabilityCategory.SEARCH to R.string.settings_capabilities_search,
                    CapabilityCategory.DELEGATION to R.string.settings_capabilities_delegation,
                    CapabilityCategory.OTHER to R.string.settings_capabilities_other,
                )
                for ((category, categoryRes) in categories) {
                    val entries = data.catalog.filter { it.category == category }
                    item(key = "category-$category") {
                        val label = stringResource(categoryRes)
                        SettingsInfoRow(
                            title = label,
                            value = entries.size.toString(),
                            subtitle = if (entries.isEmpty()) {
                                stringResource(R.string.settings_capabilities_row_inactive, label)
                            } else {
                                stringResource(R.string.settings_capabilities_row_active, label, entries.size)
                            },
                        )
                    }
                    entries.forEach { entry ->
                        item(key = "tool-${entry.name}") {
                            val policy = stringResource(when (entry.explicitRule) {
                                ToolPermissionRule.ALLOW -> R.string.capability_rule_allow
                                ToolPermissionRule.ASK -> R.string.capability_rule_ask
                                ToolPermissionRule.DENY -> R.string.capability_rule_deny
                                null -> R.string.capability_rule_inherited
                            })
                            SettingsInfoRow(
                                title = entry.name,
                                value = policy,
                                subtitle = if (entry.explicitRule == null) {
                                    stringResource(R.string.capability_exposed_inherited)
                                } else {
                                    stringResource(R.string.capability_exposed_override, policy)
                                },
                            )
                        }
                    }
                }
                item { Text(stringResource(R.string.settings_capabilities_child)) }
            }
        }
    }
}

@Composable
internal fun CurrentCapabilitiesStatusContent(
    state: CurrentCapabilitiesUiState,
    onRefresh: () -> Unit,
) {
    androidx.compose.foundation.layout.Column {
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = state.phase != CurrentCapabilitiesLoadPhase.LOADING,
            onClick = onRefresh,
        ) { Text(stringResource(R.string.settings_capabilities_refresh)) }
        when {
            state.phase == CurrentCapabilitiesLoadPhase.LOADING && state.snapshot == null ->
                Text(stringResource(R.string.settings_capabilities_loading))
            state.phase == CurrentCapabilitiesLoadPhase.LOADING ->
                Text(stringResource(R.string.settings_capabilities_refreshing))
            state.phase == CurrentCapabilitiesLoadPhase.ERROR && state.snapshot == null ->
                Text(stringResource(R.string.settings_capabilities_load_error))
        }
        if (state.staleAfterError) {
            Text(stringResource(R.string.settings_capabilities_stale))
        }
    }
}
