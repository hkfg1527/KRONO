package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.ToolPermissionRule
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CurrentCapabilitiesCatalogTest {
    private fun tool(name: String) = ToolDefinition(name, "description", JSONObject().apply { put("type", "object") })

    @Test
    fun catalogListsEveryModelExposedToolWithStableCategory() {
        val catalog = buildCapabilityCatalog(
            listOf(tool("device"), tool("fs_read"), tool("web_search"), tool("run_subagent"), tool("reminder")),
            emptyMap(),
        )

        assertEquals(listOf("device", "fs_read", "web_search", "run_subagent", "reminder"), catalog.map { it.name })
        assertEquals(CapabilityCategory.DEVICE, catalog[0].category)
        assertEquals(CapabilityCategory.FILES, catalog[1].category)
        assertEquals(CapabilityCategory.SEARCH, catalog[2].category)
        assertEquals(CapabilityCategory.DELEGATION, catalog[3].category)
        assertEquals(CapabilityCategory.OTHER, catalog[4].category)
    }

    @Test
    fun catalogKeepsExplicitPermissionOverrideWithoutInventingOne() {
        val catalog = buildCapabilityCatalog(
            listOf(tool("web_search"), tool("reminder")),
            mapOf("web_search" to ToolPermissionRule.ASK),
        )

        assertEquals(ToolPermissionRule.ASK, catalog.first { it.name == "web_search" }.explicitRule)
        assertNull(catalog.first { it.name == "reminder" }.explicitRule)
        assertTrue(catalog.all { it.name.isNotBlank() })
    }

    @Test
    fun portableAliasKeepsItsOwnExplicitOverride() {
        val catalog = buildCapabilityCatalog(
            listOf(tool("fs.read")),
            mapOf("fs_read" to ToolPermissionRule.ASK),
        )

        assertEquals("fs.read", catalog.single().name)
        assertEquals(ToolPermissionRule.ASK, catalog.single().explicitRule)
    }

    @Test
    fun portableModelNameKeepsCanonicalAskOverride() {
        val catalog = buildCapabilityCatalog(
            listOf(tool("fs_read")),
            mapOf("fs.read" to ToolPermissionRule.ASK),
        )

        assertEquals(ToolPermissionRule.ASK, catalog.single().explicitRule)
    }

    @Test
    fun stricterCanonicalAskIsNotHiddenByPortableAllowOverride() {
        val catalog = buildCapabilityCatalog(
            listOf(tool("fs_read")),
            mapOf("fs.read" to ToolPermissionRule.ASK, "fs_read" to ToolPermissionRule.ALLOW),
        )

        assertEquals(ToolPermissionRule.ASK, catalog.single().explicitRule)
    }
}
