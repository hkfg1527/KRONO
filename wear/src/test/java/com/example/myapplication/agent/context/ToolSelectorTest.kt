package com.example.myapplication.agent.context

import com.example.myapplication.agent.ToolDefinition
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSelectorTest {
    private fun tool(name: String, description: String) = ToolDefinition(
        name = name,
        description = description,
        parametersSchema = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject())
        },
    )

    @Test
    fun selectsHighPriorityAliasMatchFromOnlyProvidedActiveTools() {
        val status = tool("get_device_status", "Read watch battery and current device status")
        val weather = tool("web_search", "Search public web pages for current information")
        val selection = ToolSelector.select(
            taskText = "查一下手表电量",
            activeTools = listOf(
                ToolCandidate(weather, aliases = listOf("网页搜索", "search the web")),
                ToolCandidate(status, aliases = listOf("电量", "battery"), priority = 5),
            ),
            topK = 1,
        )

        assertEquals(listOf("get_device_status"), selection.tools.map { it.definition.name })
        assertSame(status, selection.tools.single().definition)
        assertFalse(selection.expandedToAll)
        assertTrue(selection.tools.single().matchedTerms.isNotEmpty())
    }

    @Test
    fun expandsToEntireActiveSetWhenThereIsNoConfidentMatch() {
        val active = listOf(
            ToolCandidate(tool("read_file", "Read a file from the approved workspace")),
            ToolCandidate(tool("create_reminder", "Create a local reminder")),
        )

        val selection = ToolSelector.select("给我讲个笑话", active, topK = 1)

        assertTrue(selection.expandedToAll)
        assertEquals(active.map { it.definition.name }.toSet(), selection.tools.map { it.definition.name }.toSet())
        assertTrue(selection.tools.all { it.matchedTerms.isEmpty() })
    }

    @Test
    fun expandsWhenBestLexicalMatchIsBelowConfiguredConfidence() {
        val active = listOf(
            ToolCandidate(tool("battery_status", "Read watch battery"), aliases = listOf("battery")),
            ToolCandidate(tool("weather", "Read forecast")),
        )

        val selection = ToolSelector.select(
            taskText = "battery forecast tomorrow",
            activeTools = active,
            topK = 1,
            minimumConfidence = 0.9,
        )

        assertTrue(selection.expandedToAll)
        assertEquals(active.size, selection.tools.size)
    }

    @Test
    fun capsTopKAndUsesDeterministicPriorityThenNameTieBreak() {
        val candidates = listOf(
            ToolCandidate(tool("zeta", "open a document"), aliases = listOf("document"), priority = 2),
            ToolCandidate(tool("alpha", "open a document"), aliases = listOf("document"), priority = 2),
            ToolCandidate(tool("beta", "open a document"), aliases = listOf("document"), priority = 1),
        )

        val first = ToolSelector.select("open document", candidates, topK = 2)
        val second = ToolSelector.select("open document", candidates.reversed(), topK = 2)

        assertEquals(listOf("alpha", "zeta"), first.tools.map { it.definition.name })
        assertEquals(first.tools.map { it.definition.name }, second.tools.map { it.definition.name })
    }

    @Test
    fun rejectsInvalidLimitsAndTreatsEmptyActiveSetAsEmpty() {
        val candidate = ToolCandidate(tool("read_file", "Read a file"))
        assertTrue(ToolSelector.select("read", emptyList(), topK = 1).tools.isEmpty())
        assertFalse(ToolSelector.select("read", emptyList(), topK = 1).expandedToAll)
        try {
            ToolSelector.select("read", listOf(candidate), topK = 0)
            throw AssertionError("topK=0 must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun neverAddsAToolThatWasNotInTheAuthorizedInput() {
        val active = ToolCandidate(tool("read_file", "Read an approved workspace file"))
        val inactive = tool("delete_everything", "Delete files")

        val selection = ToolSelector.select("delete files", listOf(active), topK = 5)

        assertTrue(selection.expandedToAll)
        assertEquals(listOf("read_file"), selection.tools.map { it.definition.name })
        assertFalse(selection.tools.any { it.definition === inactive })
    }

    @Test
    fun oversizedSearchMetadataFailsOpenOnlyToTheSameActiveSet() {
        val bulky = ToolCandidate(
            tool("read_file", "Read approved workspace files"),
            aliases = List(33) { "alias-$it" },
        )
        val other = ToolCandidate(tool("status", "Read device status"))

        val selection = ToolSelector.select("read file", listOf(bulky, other), topK = 1)

        assertTrue(selection.expandedToAll)
        assertEquals(setOf("read_file", "status"), selection.tools.map { it.definition.name }.toSet())
    }
}
