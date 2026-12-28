package com.example.myapplication.agent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ToolCatalogProjectionTest {
    @Test fun staleCatalogCannotResurrectDisabledOrRemovedRoutesAndUsesCurrentSchema() {
        val current = listOf(
            ToolDefinition("device", "current actions", JSONObject().put("allows", "status")),
            ToolDefinition("provider_web_search", "fallback", JSONObject()),
            ToolDefinition("new_tool", "not selected", JSONObject()),
        )
        val selected = setOf("device", "provider_web_search", "removed_remote")
        val visible = projectCurrentToolCatalog(current, selected, hiddenRoutes = setOf("provider_web_search"))
        assertEquals(listOf("device"), visible.map { it.name })
        assertEquals("status", visible.single().parametersSchema.getString("allows"))
        assertTrue(projectCurrentToolCatalog(current, selected, supportsToolCall = false).isEmpty())
    }
}
