package com.example.myapplication.agent

/** Intersect current capabilities with an earlier caller's selection by name,
 * but use the current schema (especially grouped device actions). */
internal fun projectCurrentToolCatalog(
    current: List<ToolDefinition>,
    selectedNames: Set<String>? = null,
    supportsToolCall: Boolean = true,
    hiddenRoutes: Set<String> = emptySet(),
): List<ToolDefinition> {
    if (!supportsToolCall) return emptyList()
    return current.asSequence()
        .filter { it.name !in hiddenRoutes && (selectedNames == null || it.name in selectedNames) }
        .distinctBy { it.name }.toList()
}
