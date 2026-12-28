package com.example.myapplication.agent.remote

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the Material 3 Expressive web console UI and Pro/Expert control parity.
 */
class ConsoleUiMaterial3ContractTest {

    private fun readHtml(): String = readProjectFile("src/main/assets/console/index.html")
    private fun readCss(): String = readProjectFile("src/main/assets/console/app.css")
    private fun readJs(): String = readProjectFile("src/main/assets/console/app.js")

    private fun extractServerKeys(js: String): Set<String> {
        val block = Regex("var\\s+SERVER_KEYS\\s*=\\s*\\[([\\s\\S]*?)\\];")
            .find(js)?.groupValues?.get(1)
            ?: throw AssertionError("app.js must declare var SERVER_KEYS = [...]")
        return Regex("'([A-Za-z0-9_]+)'").findAll(block)
            .map { it.groupValues[1] }
            .toSet()
    }

    @Test
    fun cssDefinesMaterial3DesignSystemTokensAndAdaptiveTheme() {
        val css = readCss()
        val requiredTokens = listOf(
            "--md-sys-color-primary",
            "--md-sys-color-on-primary",
            "--md-sys-color-primary-container",
            "--md-sys-color-on-primary-container",
            "--md-sys-color-secondary-container",
            "--md-sys-color-surface",
            "--md-sys-color-surface-container",
            "--md-sys-color-surface-container-high",
            "--md-sys-color-on-surface",
            "--md-sys-color-on-surface-variant",
            "--md-sys-color-outline",
            "--md-sys-shape-corner-large",
            "--md-sys-shape-corner-extra-large",
            "--md-sys-shape-corner-full"
        )
        val missing = requiredTokens.filterNot { css.contains(it) }
        assertTrue(
            "app.css is missing Material 3 design tokens: $missing",
            missing.isEmpty()
        )
        assertTrue(
            "app.css must support adaptive light/dark theme via prefers-color-scheme",
            css.contains("@media (prefers-color-scheme: light)") ||
                css.contains("@media (prefers-color-scheme: dark)")
        )
        assertTrue(
            "app.css must style M3 navigation rail/pill active indicator",
            css.contains(".nav-item") &&
                (css.contains("--md-sys-color-secondary-container") ||
                    css.contains("--md-sys-color-primary-container"))
        )
    }

    @Test
    fun legacyStyleEnumsAndBoundsDriftBugsAreRemoved() {
        val js = readJs()

        val legacyStyles = listOf("'BALLOON'", "\"BALLOON\"", "'SQUARE'", "\"SQUARE\"", "'GOOGLE_CARD'", "\"GOOGLE_CARD\"")
        val foundLegacyStyles = legacyStyles.filter { js.contains(it) }
        assertTrue(
            "app.js must not contain legacy settingsStyle enum values: $foundLegacyStyles",
            foundLegacyStyles.isEmpty()
        )
        assertTrue(
            "app.js must support M3E and TERMINAL settingsStyle options",
            js.contains("'M3E'") && js.contains("'TERMINAL'")
        )

        val stepsMatch = Regex("var\\s+MAX_TOKEN_STEPS\\s*=\\s*\\[([^\\]]+)\\]")
            .find(js)?.groupValues?.get(1)
            ?: throw AssertionError("app.js must define MAX_TOKEN_STEPS array")
        val steps = Regex("\\d+").findAll(stepsMatch).map { it.value.toInt() }.toList()
        assertTrue("MAX_TOKEN_STEPS must not be empty", steps.isNotEmpty())
        val smallSteps = steps.filter { it < 300 }
        assertTrue(
            "MAX_TOKEN_STEPS must not contain rejected small steps < 300: $smallSteps",
            smallSteps.isEmpty()
        )

        val tempLine = Regex("\\{[^\\n]*id:\\s*'temperature'[^\\n]*\\}").find(js)?.value
            ?: throw AssertionError("app.js must define temperature row")
        assertFalse(
            "temperature slider must not cap at 1.5: $tempLine",
            tempLine.contains("max: 1.5")
        )
        assertTrue(
            "temperature slider must allow up to 2.0: $tempLine",
            Regex("max:\\s*2(\\.0)?\\b").containsMatchIn(tempLine)
        )

        val turnsLine = Regex("\\{[^\\n]*id:\\s*'maxContextTurns'[^\\n]*\\}").find(js)?.value
            ?: throw AssertionError("app.js must define maxContextTurns row")
        assertFalse(
            "maxContextTurns slider must not allow min 0: $turnsLine",
            Regex("min:\\s*0\\b").containsMatchIn(turnsLine)
        )
        assertTrue(
            "maxContextTurns slider must enforce min 1: $turnsLine",
            Regex("min:\\s*1\\b").containsMatchIn(turnsLine)
        )

        assertFalse(
            "app.js must not prompt for 32-char hex token",
            js.contains("32 位十六进制")
        )
        assertTrue(
            "app.js token prompt must mention 4-digit access code (4 位)",
            js.contains("4 位")
        )
    }

    @Test
    fun allTwentySixNewServerKeysAreRegisteredInAppJs() {
        val js = readJs()
        val serverKeys = extractServerKeys(js)
        val expectedNewKeys = listOf(
            "samplingTopP",
            "reasoningEffort",
            "showThoughtChain",
            "idleSpinStopAfter",
            "ttsSpeechRate",
            "ttsVolume",
            "ttsQueueMode",
            "rotaryGain",
            "hapticAmplitude",
            "fontScale",
            "accentPreset",
            "modelConfigsJson",
            "contextWindowTokens",
            "keepLastTurns",
            "compactStrategy",
            "summaryModel",
            "maxAgentSteps",
            "modelCallBudget",
            "modelRepeatLimit",
            "modelRunTimeoutSeconds",
            "maxConcurrentTasks",
            "toolRulesJson",
            "mcpHeadersJson",
            "mcpDisabledToolsJson",
            "promptPresetsJson",
            "activePromptPresetId",
            "subagentMaxDepth",
            "subagentIdleSpinLimit",
            "imageDetail",
            "parallelToolCalls"
        )
        val missing = expectedNewKeys.filterNot { it in serverKeys }
        assertTrue(
            "app.js SERVER_KEYS is missing new R2-A keys: $missing",
            missing.isEmpty()
        )
    }

    @Test
    fun proAndExpertFeaturesAreExposedInConsoleUi() {
        val html = readHtml()
        val js = readJs()
        val combined = "$html\n$js"

        // 1. Protocol & Provider v2 controls (apiProtocol, multi-key, headers, proxy)
        assertTrue("Provider v2 must expose apiProtocol", js.contains("apiProtocol"))
        assertTrue(
            "Provider v2 must support multi-key configuration",
            js.contains("apiKeys") || js.contains("multiKey") || js.contains("多 Key")
        )
        assertTrue("Provider v2 must expose customHeaders", js.contains("customHeaders"))
        assertTrue("Provider v2 must expose proxyUrl", js.contains("proxyUrl"))

        // 2. Per-Model Capability Editor
        val modelCapTokens = listOf(
            "modelConfigsJson",
            "supportsToolCall",
            "supportsVision",
            "supportsThinking",
            "thinkingBudgetTokens"
        )
        val missingModelCap = modelCapTokens.filterNot { js.contains(it) }
        assertTrue(
            "Per-Model Capability Editor is missing fields: $missingModelCap",
            missingModelCap.isEmpty()
        )

        // 3. Context Window, Summary Strategy, Compact-Now, Memory CRUD
        val contextAndMemoryTokens = listOf(
            "contextWindowTokens",
            "keepLastTurns",
            "compactStrategy",
            "SUMMARY",
            "summaryModel",
            "compact-now",
            "/api/memory"
        )
        val missingContextMem = contextAndMemoryTokens.filterNot { js.contains(it) }
        assertTrue(
            "Context & Memory CRUD controls are missing: $missingContextMem",
            missingContextMem.isEmpty()
        )

        // 4. Per-Tool Permission Rules matrix + MCP disabled tools + maxAgentSteps
        assertTrue("Tool rules matrix must bind toolRulesJson", js.contains("toolRulesJson"))
        val hasRuleModes = (js.contains("allow") && js.contains("ask") && js.contains("deny")) ||
            (js.contains("ALLOW") && js.contains("ASK") && js.contains("DENY"))
        assertTrue("Tool rules matrix must expose allow/ask/deny modes", hasRuleModes)
        assertTrue("MCP config must bind mcpDisabledToolsJson", js.contains("mcpDisabledToolsJson"))
        assertTrue("MCP config must bind mcpHeadersJson", js.contains("mcpHeadersJson"))
        assertTrue("Agent execution must expose maxAgentSteps", js.contains("maxAgentSteps"))
        assertTrue(js.contains("id: 'modelCallBudget', type: 'slider'"))
        assertTrue(js.contains("id: 'modelRepeatLimit', type: 'slider'"))
        assertTrue(js.contains("id: 'modelRunTimeoutSeconds', type: 'slider'"))
        assertTrue(js.contains("id: 'maxConcurrentTasks', type: 'slider'"))

        // 5. Phone Image Upload / Push to Watch
        assertTrue(
            "Console must call /api/chat/draft-image endpoint",
            js.contains("/api/chat/draft-image")
        )
        assertTrue(
            "Console must provide a file input for image selection",
            combined.contains("type=\"file\"") ||
                combined.contains("type: 'file'") ||
                combined.contains("type:'file'")
        )
        assertTrue(
            "Console must accept image files and perform client-side resize/compress",
            combined.contains("image/*") &&
                (js.contains("toDataURL") || js.contains("toBlob")) &&
                js.contains("canvas")
        )
    }
}
