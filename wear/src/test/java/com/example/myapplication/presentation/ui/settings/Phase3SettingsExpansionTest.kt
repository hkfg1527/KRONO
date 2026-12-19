package com.example.myapplication.presentation.ui.settings

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ApiProtocol
import com.example.myapplication.agent.GestureAction
import com.example.myapplication.agent.ModelConfig
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.SandboxLevel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Phase3SettingsExpansionTest {

    private lateinit var context: Context
    private lateinit var store: SettingsStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        AgentPreferences(context).resetAll()
        store = SettingsStore(context)
    }

    @After
    fun tearDown() {
        AgentPreferences(context).resetAll()
    }

    @Test
    fun expandedProSettingsRoundTripThroughStoreAndPreferences() {
        val prefs = AgentPreferences(context)
        prefs.promptPresetsJson = """[{"id":"brief","name":"简练","prompt":"三句内回复"}]"""
        prefs.modelName = "gpt-4o"
        prefs.modelConfigsJson = ModelConfigCodec.encode(
            com.example.myapplication.agent.ModelConfigBook(
                listOf(ModelConfig(id = "gpt-4o", supportsVision = true, temperatureOverride = 0.4))
            )
        )

        // Connection / Protocol / Proxy / Headers / NetDiag
        store.applyChoice(SettingsKey.MODEL_PROTOCOL, "OPENAI_RESPONSES")
        val updatedCfg = ModelConfigCodec.decode(prefs.modelConfigsJson).findById("gpt-4o")!!
        assertEquals(ApiProtocol.OPENAI_RESPONSES, updatedCfg.protocol)
        assertTrue("切换协议不得丢弃原模型能力标志", updatedCfg.supportsVision == true)
        assertEquals(0.4, updatedCfg.temperatureOverride!!, 1e-4)

        store.applyNumber(SettingsKey.RETRY_BACKOFF_MS, 2500f)
        assertEquals(2500, prefs.retryBackoffMs)

        assertNotNull(validateSettingText(SettingsKey.PROXY_URL, "bad-host:7890"))
        assertNull(validateSettingText(SettingsKey.PROXY_URL, "socks5://127.0.0.1:1080"))
        store.applyText(SettingsKey.PROXY_URL, "socks5://127.0.0.1:1080")
        assertEquals("socks5://127.0.0.1:1080", prefs.proxyUrl)

        store.applyText(SettingsKey.CUSTOM_HEADERS, "X-Trace: abc\nX-Env: prod")
        assertTrue(prefs.customHeadersJson.contains("\"X-Trace\":\"abc\""))
        assertTrue(prefs.customHeadersJson.contains("\"X-Env\":\"prod\""))

        store.applyNumber(SettingsKey.NET_DIAG_TIMEOUT_MS, 6000f)
        assertEquals(6000, prefs.netDiagTimeoutMs)

        // MCP
        store.applyNumber(SettingsKey.MCP_MAX_TOOL_PAGES, 9f)
        assertEquals(9, prefs.mcpMaxToolPages)
        store.applyText(SettingsKey.MCP_HEADERS, """{"Authorization":"Bearer mcp-99"}""")
        assertTrue(prefs.mcpHeadersJson.contains("mcp-99"))
        store.applyText(SettingsKey.MCP_DISABLED_TOOLS, "mcp_drop, mcp_exec")
        assertTrue(prefs.mcpDisabledToolsJson.contains("mcp_drop"))
        assertTrue(prefs.mcpDisabledToolsJson.contains("mcp_exec"))

        // Generation / Stream / Image
        store.applyToggle(SettingsKey.PROVIDER_SEARCH, true)
        assertTrue(prefs.providerManagedSearchEnabled)
        store.applyChoice(SettingsKey.IMAGE_DETAIL, "high")
        assertEquals("high", prefs.imageDetail)
        store.applyNumber(SettingsKey.STREAM_EMIT_INTERVAL_MS, 48f)
        assertEquals(48, prefs.streamEmitIntervalMs)
        store.applyNumber(SettingsKey.STREAM_EMIT_CHARS, 24f)
        assertEquals(24, prefs.streamEmitChars)

        // Context
        store.applyChoice(SettingsKey.CONTEXT_WINDOW_TOKENS, "131072")
        assertEquals(131072, prefs.contextWindowTokens)
        store.applyNumber(SettingsKey.KEEP_LAST_TURNS, 10f)
        assertEquals(10, prefs.keepLastTurns)
        store.applyChoice(SettingsKey.COMPACT_STRATEGY, "trim")
        assertEquals("trim", prefs.compactStrategy)
        store.applyText(SettingsKey.SUMMARY_MODEL, "deepseek-chat")
        assertEquals("deepseek-chat", prefs.summaryModel)

        // Tools / Sandbox / SubAgent
        store.applyChoice(SettingsKey.SANDBOX_LEVEL, SandboxLevel.WORKSPACE.storageKey)
        assertEquals(SandboxLevel.WORKSPACE, prefs.sandboxLevel)
        store.applyToggle(SettingsKey.TOOL_MATRIX_DENSITY, false)
        assertFalse(prefs.toolMatrixDensityEnabled)
        store.applyToggle(SettingsKey.PARALLEL_TOOL_CALLS, false)
        assertFalse(prefs.parallelToolCalls)
        store.applyNumber(SettingsKey.MAX_AGENT_STEPS, 40f)
        assertEquals(40, prefs.maxAgentSteps)
        store.applyNumber(SettingsKey.IDLE_SPIN_STOP_AFTER, 3f)
        assertEquals(3, prefs.idleSpinStopAfter)
        store.applyNumber(SettingsKey.TOOL_RESULT_MAX_CHARS, 12000f)
        assertEquals(12000, prefs.toolResultMaxChars)
        store.applyNumber(SettingsKey.SHELL_TIMEOUT_SECONDS, 45f)
        assertEquals(45_000L, prefs.shellCommandTimeoutMs)
        store.applyNumber(SettingsKey.APPROVAL_ALLOW_THRESHOLD, 0.90f)
        assertEquals(0.90f, prefs.approvalAllowThreshold, 1e-4f)
        store.applyToggle(SettingsKey.SUBAGENT_ENABLED, true)
        assertTrue(prefs.subAgentEnabled)
        store.applyNumber(SettingsKey.SUBAGENT_MAX_DEPTH, 0f)
        assertEquals(0, prefs.subagentMaxDepth)
        store.applyNumber(SettingsKey.SUBAGENT_IDLE_SPIN_LIMIT, 6f)
        assertEquals(6, prefs.subagentIdleSpinLimit)

        // Voice
        store.applyChoice(SettingsKey.ASR_PROVIDER, "BAIDU")
        assertEquals("BAIDU", prefs.asrProvider)
        store.applyToggle(SettingsKey.ASR_LIVE_TRANSCRIPT, false)
        assertFalse(prefs.asrLiveTranscript)
        store.applyText(SettingsKey.BAIDU_API_KEY, "ak-123")
        store.applyText(SettingsKey.BAIDU_SECRET_KEY, "sk-456")
        assertEquals("ak-123", prefs.baiduApiKey)
        assertEquals("sk-456", prefs.baiduSecretKey)

        // Appearance / Gestures
        store.applyNumber(SettingsKey.MATRIX_SPACING_DP, 24f)
        assertEquals(24f, prefs.matrixSpacingDp, 1e-4f)
        store.applyChoice(SettingsKey.GESTURE_LONG_PRESS, GestureAction.STOP_TURN.storageKey)
        store.applyChoice(SettingsKey.GESTURE_DOUBLE_TAP, GestureAction.SWITCH_MODEL.storageKey)
        store.applyChoice(SettingsKey.SIDE_KEY_SHORT, GestureAction.FORGET_REMEMBERED.storageKey)
        store.applyChoice(SettingsKey.SIDE_KEY_LONG, GestureAction.STOP_TURN.storageKey)
        assertEquals(GestureAction.STOP_TURN, prefs.longPressAction)
        assertEquals(GestureAction.SWITCH_MODEL, prefs.doubleTapAction)
        assertEquals(GestureAction.FORGET_REMEMBERED, prefs.sideKeyShortAction)
        assertEquals(GestureAction.STOP_TURN, prefs.sideKeyLongAction)

        // Memory / Prompt preset
        store.applyChoice(SettingsKey.ACTIVE_PROMPT_PRESET, "brief")
        assertEquals("brief", prefs.activePromptPresetId)

        val sections = buildSettingsSections(
            store.snapshot().copy(capabilities = PlatformCapabilities.AllSupported)
        )
        val customHdrCtrl = sections.itemOf(SettingsKey.CUSTOM_HEADERS)!!.control as SettingControl.Text
        assertTrue("CUSTOM_HEADERS 必须是密钥屏蔽输入", customHdrCtrl.secret)
        assertEquals(MASKED_SECRET, customHdrCtrl.display)

        val mcpHdrCtrl = sections.itemOf(SettingsKey.MCP_HEADERS)!!.control as SettingControl.Text
        assertTrue("MCP_HEADERS 必须是密钥屏蔽输入", mcpHdrCtrl.secret)
        assertEquals(MASKED_SECRET, mcpHdrCtrl.display)

        val baiduAkCtrl = sections.itemOf(SettingsKey.BAIDU_API_KEY)!!.control as SettingControl.Text
        assertTrue(baiduAkCtrl.secret)
        assertEquals(MASKED_SECRET, baiduAkCtrl.display)

        val presetChoice = sections.itemOf(SettingsKey.ACTIVE_PROMPT_PRESET)!!.control as SettingControl.Choice
        assertTrue("预设选项必须列出 brief", presetChoice.options.any { it.value == "brief" })
    }

    @Test
    fun netDiagActionExecutesAndUpdatesSnapshotStatus() = runBlocking {
        val summary = store.runNetworkDiagnostics()
        assertTrue(summary.isNotBlank())
        assertFalse(store.snapshot().netDiagStatus.isBlank())
    }
}
