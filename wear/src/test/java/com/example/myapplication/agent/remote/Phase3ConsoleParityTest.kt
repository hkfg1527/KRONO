package com.example.myapplication.agent.remote

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.GestureAction
import com.example.myapplication.presentation.ui.settings.ClockFormat
import com.example.myapplication.presentation.ui.settings.TtsInterruptMode
import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Phase3ConsoleParityTest {

    @Test
    fun webConsoleSupportsExtendedWatchParityFieldsAndNetDiagAction() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = AgentPreferences(app).apply { resetAll() }
        val api = ConsoleBridge.buildApi(app) { 8080 }

        val body = """
            {
              "autoExpandThought": false,
              "foldThought": false,
              "followReply": false,
              "bottomBarAutoHideMs": 5000,
              "clockFormat": "H12",
              "sessionRetentionDays": 30,
              "ttsInterruptMode": "RESTART",
              "streamEmitIntervalMs": 48,
              "streamEmitChars": 20,
              "mcpMaxToolPages": 9,
              "toolResultMaxChars": 15000,
              "shellCommandTimeoutMs": 30000,
              "approvalAllowThreshold": 0.9,
              "netDiagTimeoutMs": 5000,
              "longPressAction": "STOP_TURN",
              "doubleTapAction": "SWITCH_MODEL",
              "sideKeyShortAction": "FORGET_REMEMBERED",
              "sideKeyLongAction": "STOP_TURN"
            }
        """.trimIndent()
        val resp = api.handle(
            ConsoleRequest(
                method = "POST",
                path = "/api/settings",
                query = mapOf("t" to (ConsoleTokenStore(app).getOrCreate())),
                body = body,
                bodyBytes = body.toByteArray().size,
            )
        )
        assertEquals(200, resp.status)
        val parsed = ConsoleJson.parseObject(resp.text())!!
        assertTrue("任何扩展字段都不应进入 ignored", (parsed["ignored"] as? List<*>).orEmpty().isEmpty())
        assertFalse(prefs.autoExpandThought)
        assertFalse(prefs.foldThought)
        assertFalse(prefs.followReply)
        assertEquals(5000L, prefs.bottomBarAutoHideMs)
        assertEquals(ClockFormat.H12, prefs.clockFormat)
        assertEquals(30, prefs.sessionRetentionDays)
        assertEquals(TtsInterruptMode.RESTART, prefs.ttsInterruptMode)
        assertEquals(48, prefs.streamEmitIntervalMs)
        assertEquals(20, prefs.streamEmitChars)
        assertEquals(9, prefs.mcpMaxToolPages)
        assertEquals(15000, prefs.toolResultMaxChars)
        assertEquals(30_000L, prefs.shellCommandTimeoutMs)
        assertEquals(0.9f, prefs.approvalAllowThreshold, 1e-4f)
        assertEquals(5000, prefs.netDiagTimeoutMs)
        assertEquals(GestureAction.STOP_TURN, prefs.longPressAction)
        assertEquals(GestureAction.SWITCH_MODEL, prefs.doubleTapAction)
        assertEquals(GestureAction.FORGET_REMEMBERED, prefs.sideKeyShortAction)
        assertEquals(GestureAction.STOP_TURN, prefs.sideKeyLongAction)

        assertTrue("net-diag 动作必须登记在 ConsoleApi.ACTION_NAMES", "net-diag" in ConsoleApi.ACTION_NAMES)

        val js = readProjectFile("src/main/assets/console/app.js")
        listOf(
            "autoExpandThought", "foldThought", "followReply", "bottomBarAutoHideMs",
            "clockFormat", "sessionRetentionDays", "ttsInterruptMode", "streamEmitIntervalMs",
            "streamEmitChars", "mcpMaxToolPages", "toolResultMaxChars", "shellCommandTimeoutMs",
            "approvalAllowThreshold", "netDiagTimeoutMs", "longPressAction", "net-diag",
            "OPENAI_RESPONSES"
        ).forEach { token ->
            assertTrue("app.js 必须暴露完整 UI / 选项：$token", js.contains(token))
        }
    }
}
