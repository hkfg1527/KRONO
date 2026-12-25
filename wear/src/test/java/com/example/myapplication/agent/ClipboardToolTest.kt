package com.example.myapplication.agent

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import com.example.myapplication.agent.toolbox.WatchTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClipboardToolTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun registry(
        context: Context = app,
        prefs: FakeSharedPreferences = FakeSharedPreferences(),
    ) = AgentToolRegistry(context, AgentPreferences(prefs))

    private fun call(registry: AgentToolRegistry, text: String) = runBlocking {
        registry.executeTool(ToolCall("clipboard-test", "copy_to_clipboard", JSONObject().put("text", text).toString()))
    }

    @Test
    fun schemaAndApprovalAreExplicitAndPersonalToggleHidesAndBlocksStaleCalls() {
        val prefs = FakeSharedPreferences()
        AgentPreferences(prefs).toolApprovalPolicy = ToolApprovalPolicy.NEVER
        val registry = registry(prefs = prefs)
        val definition = registry.getToolDefinitions(refreshRemote = false).single { it.name == "copy_to_clipboard" }
        val properties = definition.parametersSchema.getJSONObject("properties")
        assertTrue(properties.has("text"))
        assertEquals("string", properties.getJSONObject("text").getString("type"))
        assertEquals(ToolPermissionRule.ASK, registry.resolveToolApproval(
            ToolCall("clipboard-policy", "copy_to_clipboard", ""),
        ))
        assertTrue(registry.requiresApprovalAlways("copy_to_clipboard"))

        val manager = app.getSystemService(ClipboardManager::class.java)
        assertNotNull(manager)
        manager!!.setPrimaryClip(android.content.ClipData.newPlainText("previous", "keep this"))
        AgentPreferences(prefs).toolPersonalEnabled = false

        assertFalse(registry.getToolDefinitions(refreshRemote = false).any { it.name == "copy_to_clipboard" })
        val staleResult = call(registry, "must not be copied")
        assertTrue(staleResult.isError)
        assertEquals("DENY", registry.resolveToolApproval(
            ToolCall("clipboard-disabled", "copy_to_clipboard", "{\"text\":\"must not be copied\"}"),
        ).name)
        assertEquals("keep this", manager.primaryClip?.getItemAt(0)?.text?.toString())
        assertFalse(staleResult.output.contains("must not be copied"))
    }

    @Test
    fun validTextIsCopiedLocallyWithoutReturningClipboardContents() {
        val manager = app.getSystemService(ClipboardManager::class.java)
        assertNotNull(manager)
        val text = "从手表复制的文字\n第二行"
        val result = call(registry(), text)

        assertFalse(result.output, result.isError)
        assertEquals(text, manager!!.primaryClip?.getItemAt(0)?.text?.toString())
        assertFalse("回执不应复述剪贴板内容", result.output.contains(text))
        assertFalse("不应承诺与手机同步", result.output.contains("同步"))
    }

    @Test
    fun blankAndOverLimitTextAreRejectedWithoutChangingExistingClip() {
        val manager = app.getSystemService(ClipboardManager::class.java)
        assertNotNull(manager)
        manager!!.setPrimaryClip(android.content.ClipData.newPlainText("previous", "keep this"))
        val registry = registry()

        for (invalid in listOf("", " \n\t", "x".repeat(32 * 1024 + 1))) {
            val result = call(registry, invalid)
            assertTrue("长度 ${invalid.length} 必须拒绝", result.isError)
            assertEquals("拒绝时不得触碰现有剪贴板", "keep this", manager.primaryClip?.getItemAt(0)?.text?.toString())
        }
    }

    @Test
    fun nonStringTextNeverOverwritesTheClipboard() = runBlocking {
        val manager = app.getSystemService(ClipboardManager::class.java)!!
        manager.setPrimaryClip(android.content.ClipData.newPlainText("previous", "keep this"))
        val registry = registry()

        for (value in listOf("42", "true", "null", """{"token":"sensitive"}""", """["sensitive"]""")) {
            val request = ToolCall("invalid-text", "copy_to_clipboard", """{"text":$value}""")
            val result = registry.executeTool(request)
            assertTrue("Only strings may be copied", result.isError)
            assertEquals("keep this", manager.primaryClip?.getItemAt(0)?.text?.toString())
            assertFalse(result.output.contains("sensitive"))
        }
    }

    @Test
    fun unavailableClipboardServiceReturnsError() {
        val result = WatchTools.copyToClipboard(app, "valid text", clipboardOverride = null)
        assertEquals("error", result.optString("status"))
    }
}
