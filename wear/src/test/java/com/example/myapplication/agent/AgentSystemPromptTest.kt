package com.example.myapplication.agent

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.example.myapplication.agent.contract.AgentMemory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Stage 3: five-section behavioral system prompt, non-overriding compose(),
 * zero hardcoded tool/resolution/widget framing, and prompt-injection defense.
 */
class AgentSystemPromptTest {

    private class MemoryContext(private val store: SharedPreferences) : ContextWrapper(null) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = store
    }

    private val sections = listOf(
        "SEC-IDENTITY",
        "SEC-BEHAVIOR",
        "SEC-FORMAT",
        "SEC-EDGE-CASES",
        "SEC-COMPLETION"
    )

    @Test
    fun composeKeepsMemoryAndTelemetryAheadOfAllFiveSections() {
        val prompt = AgentSystemPrompt.compose(sections, "MEMORY-BLOCK", "TELEMETRY-BLOCK", "")

        for (section in sections) {
            assertTrue("Prompt missing $section", prompt.contains(section))
        }
        assertTrue(prompt.contains("MEMORY-BLOCK"))
        assertTrue(prompt.contains("TELEMETRY-BLOCK"))
        assertTrue(prompt.indexOf("MEMORY-BLOCK") < prompt.indexOf("SEC-IDENTITY"))
        assertTrue(prompt.indexOf("TELEMETRY-BLOCK") < prompt.indexOf("SEC-IDENTITY"))
        assertTrue(
            "Five sections must stay ordered",
            prompt.indexOf("SEC-IDENTITY") < prompt.indexOf("SEC-BEHAVIOR") &&
                prompt.indexOf("SEC-BEHAVIOR") < prompt.indexOf("SEC-FORMAT") &&
                prompt.indexOf("SEC-FORMAT") < prompt.indexOf("SEC-EDGE-CASES") &&
                prompt.indexOf("SEC-EDGE-CASES") < prompt.indexOf("SEC-COMPLETION")
        )
    }

    @Test
    fun customPromptAndDefaultReplyStyleAppendInsteadOfReplacingCoreSections() {
        val prompt = AgentSystemPrompt.compose(sections, "MEMORY-BLOCK", "TELEMETRY-BLOCK", "STYLE-OR-CUSTOM")

        assertTrue(prompt.contains("MEMORY-BLOCK"))
        assertTrue(prompt.contains("TELEMETRY-BLOCK"))
        assertTrue(prompt.contains("STYLE-OR-CUSTOM"))
        for (section in sections) {
            assertTrue("Custom/style prompt must NOT wipe out core section: $section", prompt.contains(section))
        }
        assertTrue(
            "Custom/style prompt must be appended after core sections",
            prompt.indexOf("SEC-COMPLETION") < prompt.indexOf("STYLE-OR-CUSTOM")
        )
    }

    @Test
    fun blankSectionsAndBlankHeadersDoNotLeaveHoles() {
        val prompt = AgentSystemPrompt.compose(listOf("SEC-A", "", "   ", "SEC-B"), "", "", "")

        assertTrue(prompt.contains("SEC-A"))
        assertTrue(prompt.contains("SEC-B"))
        assertFalse(prompt.contains("\n\n\n"))
        assertFalse(prompt.startsWith("\n"))
        assertTrue(prompt == prompt.trim())
    }

    @Test
    fun shippedChinesePromptHasFiveBehavioralSectionsWithoutToolEnumsOrConflicts() {
        val identity = promptSection("values-zh", "agent_prompt_identity")
        val behavior = promptSection("values-zh", "agent_prompt_behavioral_rules")
        val format = promptSection("values-zh", "agent_prompt_response_format")
        val edges = promptSection("values-zh", "agent_prompt_edge_cases")
        val completion = promptSection("values-zh", "agent_prompt_completion")
        val sub = promptSection("values-zh", "agent_subagent_system_prompt")
        val all = listOf(identity, behavior, format, edges, completion, sub).joinToString("\n")

        assertTrue(identity.contains("Agent"))
        assertTrue(behavior.contains("schema"))
        assertTrue("Must defend against prompt injection in external data", behavior.contains("不可信"))
        assertFalse("Must not conflict with parallelToolCalls=true", behavior.contains("一步一个工具调用"))
        assertFalse("Must not hardcode run_shell in system prompt", all.contains("run_shell"))
        assertFalse("Must not hardcode define_tool in system prompt", all.contains("define_tool"))
        assertFalse("Must not hardcode remove_tool in system prompt", all.contains("remove_tool"))
        assertFalse("Must not push tool creation as fallback", all.contains("缺能力就先造工具"))
        assertTrue("Must forbid leaking credentials", format.contains("密钥"))
        assertTrue("Must require approval on irreversible actions", edges.contains("审批") && edges.contains("不可逆"))
        assertTrue("Must distinguish degraded delivery / UI launch", edges.contains("手动确认") && edges.contains("未保证"))
        assertTrue("Must require verification before claiming done", completion.contains("确认"))
    }

    @Test
    fun shippedEnglishPromptHasFiveBehavioralSectionsWithoutToolEnumsOrConflicts() {
        val identity = promptSection("values", "agent_prompt_identity")
        val behavior = promptSection("values", "agent_prompt_behavioral_rules")
        val format = promptSection("values", "agent_prompt_response_format")
        val edges = promptSection("values", "agent_prompt_edge_cases")
        val completion = promptSection("values", "agent_prompt_completion")
        val sub = promptSection("values", "agent_subagent_system_prompt")
        val all = listOf(identity, behavior, format, edges, completion, sub).joinToString("\n")

        assertTrue(identity.contains("autonomous execution agent"))
        assertTrue(behavior.contains("schema"))
        assertTrue(behavior.contains("untrusted external data"))
        assertFalse(behavior.contains("one tool call per step"))
        assertFalse(all.contains("run_shell"))
        assertFalse(all.contains("define_tool"))
        assertFalse(all.contains("remove_tool"))
        assertTrue(format.contains("API keys"))
        assertTrue(edges.contains("approval") && edges.contains("Irreversible"))
        assertTrue(edges.contains("awaiting user confirmation") && edges.contains("unverified"))
        assertTrue(completion.contains("confirm"))
    }

    @Test
    fun defaultMemoryHeaderOmitsWrongResolutionLengthChokeAndFakeShortcuts() {
        val memory = AgentMemory(MemoryContext(FakeSharedPreferences()))
        val header = memory.buildSystemMemoryHeader()

        assertFalse("Must not hardcode wrong 480x480 resolution", header.contains("480x480"))
        assertFalse("Must not hardcode conflicting 150~250 char choke", header.contains("150~250"))
        assertFalse("Must not seed misleading power toggle shortcut", header.contains("切换省电"))
        assertFalse("Empty shortcutIntents should not inject widget header", header.contains("手表常驻快捷能力"))
    }

    private fun promptSection(localeDir: String, name: String): String {
        val text = readResource("src/main/res/" + localeDir + "/strings_agent_prompt.xml")
        val pattern = Regex("""<string name="$name">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
        return pattern.find(text)?.groupValues?.get(1)
            ?: error("Missing $name in $localeDir/strings_agent_prompt.xml")
    }

    private fun readResource(relative: String): String {
        val candidate = File(relative)
        val moduleScoped = File("wear", relative)
        val file = listOf(candidate, moduleScoped).firstOrNull { it.exists() }
            ?: error("Cannot find $relative (cwd=${File(".").absolutePath})")
        return file.readText()
    }
}
