package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.ToolPermissionRule
import com.example.myapplication.agent.toolbox.WatchTools

/** Stable category used only to render the current model-facing tool catalog. */
internal enum class CapabilityCategory {
    DEVICE,
    FILES,
    SEARCH,
    DELEGATION,
    OTHER,
}

/**
 * A capability from the local model-facing registry snapshot. This is deliberately read-only:
 * it does not grant permission, report an in-flight run's catalog or execute a tool.
 * [explicitRule] is null when no direct or canonical alias override is present; group/action
 * policy and live checks can still apply, so the UI never invents a final authorization.
 */
internal data class CapabilityCatalogEntry(
    val name: String,
    val category: CapabilityCategory,
    val explicitRule: ToolPermissionRule?,
)

internal fun buildCapabilityCatalog(
    definitions: List<ToolDefinition>,
    explicitRules: Map<String, ToolPermissionRule>,
): List<CapabilityCatalogEntry> = definitions.map { definition ->
    val portable = definition.name.replace('.', '_')
    val canonical = WatchTools.wireAliases[definition.name] ?: definition.name
    val rules = listOfNotNull(
        explicitRules[definition.name], explicitRules[portable], explicitRules[canonical],
    )
    CapabilityCatalogEntry(
        name = definition.name,
        category = when {
            definition.name == "device" || definition.name == "get_device_status" -> CapabilityCategory.DEVICE
            definition.name.startsWith("fs_") || definition.name.startsWith("fs.") -> CapabilityCategory.FILES
            definition.name == "web_search" || definition.name == "provider_web_search" -> CapabilityCategory.SEARCH
            definition.name == "run_subagent" -> CapabilityCategory.DELEGATION
            else -> CapabilityCategory.OTHER
        },
        // This is still only a policy snapshot, never an execution decision. Prefer the stricter
        // explicit alias rule so the catalog cannot label an ASK override as ALLOW.
        explicitRule = when {
            ToolPermissionRule.DENY in rules -> ToolPermissionRule.DENY
            ToolPermissionRule.ASK in rules -> ToolPermissionRule.ASK
            ToolPermissionRule.ALLOW in rules -> ToolPermissionRule.ALLOW
            else -> null
        },
    )
}
