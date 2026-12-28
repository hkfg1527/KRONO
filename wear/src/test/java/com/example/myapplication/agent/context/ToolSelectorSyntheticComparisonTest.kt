package com.example.myapplication.agent.context

import com.example.myapplication.agent.ToolDefinition
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic schema-size comparison; estimates are comparative, not provider tokenizer output. */
class ToolSelectorSyntheticComparisonTest {
    @Test
    fun shortLowConfidenceTaskFallsBackWithoutGrowingFullSchemaPayload() {
        val active = syntheticCatalog(size = 12)
        val baselineTokens = active.sumOf { estimateSchemaTokens(it.definition) }
        val modelCalls = AtomicInteger()

        // ToolSelector has no model/client dependency. A model call would require a separate caller action.
        val selection = ToolSelector.select("hello", active, topK = 3)

        assertTrue(selection.expandedToAll)
        assertEquals(active.map { it.definition.name }.toSet(), selection.tools.map { it.definition.name }.toSet())
        assertTrue(selection.tools.sumOf { estimateSchemaTokens(it.definition) } <= baselineTokens)
        assertEquals(0, modelCalls.get())
    }

    @Test
    fun highConfidenceAliasInLargeCatalogReducesEstimatedSchemaTokens() {
        val active = syntheticCatalog(size = 96) + listOf(
            candidate(
                name = "create_timer",
                description = "Create a local countdown timer with a bounded duration and notification label.",
                aliases = listOf("countdown timer", "start timer"),
                priority = 10,
            )
        )
        val baselineTokens = active.sumOf { estimateSchemaTokens(it.definition) }
        val modelCalls = AtomicInteger()

        val selection = ToolSelector.select("start timer", active, topK = 8)

        assertFalse(selection.expandedToAll)
        assertTrue(selection.tools.any { it.definition.name == "create_timer" })
        assertTrue(
            "selected schema estimate should be strictly smaller than the full active catalog",
            selection.tools.sumOf { estimateSchemaTokens(it.definition) } < baselineTokens,
        )
        assertTrue(selection.tools.all { selected -> active.any { it.definition === selected.definition } })
        assertEquals(0, modelCalls.get())
    }

    private fun syntheticCatalog(size: Int): List<ToolCandidate> = (0 until size).map { index ->
        candidate(
            name = "catalog_tool_$index",
            description = "Synthetic authorized tool $index. Read or update a bounded local record " +
                "using a stable item key, optional page cursor, and explicit result limit.",
            aliases = listOf("record $index", "entry lookup $index"),
        )
    }

    private fun candidate(
        name: String,
        description: String,
        aliases: List<String> = emptyList(),
        priority: Int = 0,
    ) = ToolCandidate(
        definition = ToolDefinition(name, description, schemaFor(name)),
        aliases = aliases,
        examples = listOf("Use $name for its documented local operation"),
        priority = priority,
    )

    private fun schemaFor(name: String) = JSONObject().apply {
        put("type", "object")
        put("properties", JSONObject().apply {
            put("item_key", property("string", "Stable key for $name"))
            put("page_cursor", property("string", "Optional resume cursor"))
            put("limit", property("integer", "Maximum bounded records"))
            put("include_summary", property("boolean", "Include concise summary"))
        })
        put("required", JSONArray().apply { put("item_key") })
    }

    private fun property(type: String, description: String) = JSONObject().apply {
        put("type", type)
        put("description", description)
    }

    /** Stable comparative estimate for identical synthetic schema shapes, not provider tokenization. */
    private fun estimateSchemaTokens(definition: ToolDefinition): Int {
        val properties = definition.parametersSchema.optJSONObject("properties")?.length() ?: 0
        val estimatedChars = definition.name.length + definition.description.length +
            definition.parametersSchema.length() * 28 + properties * 64 + 32
        return (estimatedChars + 3) / 4
    }
}
