package com.example.myapplication.presentation.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.EffectiveModelSettings
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.RuntimeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class LocalAvailability(val detached: Boolean, val supportsTools: Boolean, val totals: Map<Int, Int>)

@Composable
internal fun CurrentCapabilitiesPage(onBack: () -> Unit) {
    val context = LocalContext.current
    var availability by remember { mutableStateOf<LocalAvailability?>(null) }
    LaunchedEffect(context) {
        availability = withContext(Dispatchers.IO) {
            val dependencies = RuntimeDependencies.from(context)
            val prefs = dependencies.preferences
            if (prefs.runtimeMode == RuntimeMode.DETACHED) {
                LocalAvailability(detached = true, supportsTools = false, totals = emptyMap())
            } else {
                val modelId = prefs.modelName
                val config = ModelConfigCodec.decode(prefs.modelConfigsJson).findById(modelId)
                val settings = EffectiveModelSettings.resolve(
                    modelId, config, prefs.temperature.toDouble(), prefs.samplingTopP.toDouble(),
                    prefs.maxOutputTokens, ReasoningEffort.fromStored(prefs.reasoningEffort)
                )
                val supportsTools = settings.capabilities.supportsToolCall
                val totals = dependencies.uiToolRegistry.currentModelDefinitions(supportsTools, refreshRemote = false)
                    .groupingBy {
                        when {
                            it.name == "device" || it.name == "get_device_status" -> R.string.settings_capabilities_device
                            it.name.startsWith("fs_") || it.name.startsWith("fs.") -> R.string.settings_capabilities_files
                            it.name == "web_search" || it.name == "provider_web_search" -> R.string.settings_capabilities_search
                            it.name == "run_subagent" -> R.string.settings_capabilities_delegation
                            else -> R.string.settings_capabilities_other
                        }
                    }.eachCount()
                LocalAvailability(detached = false, supportsTools, totals)
            }
        }
    }

    SettingsScreenScaffold(state = rememberTransformingLazyColumnState(), onBack = onBack) { _ ->
        item { Text(stringResource(R.string.settings_capabilities_title)) }
        item { Text(stringResource(R.string.settings_capabilities_description)) }
        val data = availability
        if (data != null) when {
            data.detached -> item { Text(stringResource(R.string.settings_capabilities_detached)) }
            !data.supportsTools -> item { Text(stringResource(R.string.settings_capabilities_text_model)) }
            else -> {
                for (category in listOf(R.string.settings_capabilities_device, R.string.settings_capabilities_files,
                    R.string.settings_capabilities_search, R.string.settings_capabilities_delegation,
                    R.string.settings_capabilities_other)
                ) item(key = category) {
                    val count = data.totals[category] ?: 0
                    val label = stringResource(category)
                    Text(if (count > 0) stringResource(R.string.settings_capabilities_row_active, label, count)
                        else stringResource(R.string.settings_capabilities_row_inactive, label))
                }
                item { Text(stringResource(R.string.settings_capabilities_child)) }
            }
        }
    }
}
