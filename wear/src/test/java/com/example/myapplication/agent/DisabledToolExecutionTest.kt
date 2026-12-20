package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.mcp.FakeMcpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DisabledToolExecutionTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun disablingRemoteToolAfterDiscoveryStopsCallsByWireAndOriginalName() = runBlocking {
        val server = FakeMcpServer()
        server.startServer()
        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            mcpEndpoint = server.endpointUrl
            isMcpEnabled = true
            toolRulesJson = """{"mcp_echo":"allow"}"""
        }
        val registry = AgentToolRegistry(app, prefs)
        try {
            assertTrue(registry.mcpTools.refresh().isOk)
            val oldCatalog = registry.getToolDefinitions()
            assertTrue(oldCatalog.any { it.name == "mcp_echo" })
            for (disabled in listOf("mcp_echo", "echo")) {
                prefs.mcpDisabledToolsJson = """["$disabled"]"""
                val staleCall = ToolCall("old", "mcp_echo", """{"text":"private"}""")
                val result = registry.executeTool(staleCall)
                assertEquals("禁用 $disabled 后不能发起远端调用", 0, server.methods.count { it == "tools/call" })
                assertEquals("tool_denied", JSONObject(result.output).getString("error_type"))
                assertFalse(result.output.contains("private"))
                assertTrue(result.isError)
                assertEquals(ToolPermissionRule.DENY, registry.resolveToolApproval(staleCall))
                assertFalse("mcp_echo" in prefs.calledToolNames)
                assertFalse(registry.getToolDefinitions().any { it.name == "mcp_echo" })
                val names = registry.activeDefinitions(baseDefinitions = oldCatalog).map { it.name }
                assertFalse("mcp_echo" in names)
                assertTrue("mcp_add" in names)
            }
            prefs.mcpDisabledToolsJson = "[]"
            val result = registry.executeTool(ToolCall("new", "mcp_echo", """{"text":"again"}"""))
            assertFalse(result.isError)
            assertEquals(1, server.methods.count { it == "tools/call" })
        } finally {
            registry.mcpTools.close()
            server.stop()
        }
    }

    @Test
    fun disablingProviderSearchInvalidatesOldCatalogAndStaleCallsEvenWithAllowRule() = runBlocking {
        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            toolWebSearchEnabled = true
            providerManagedSearchEnabled = true
            securityMode = SecurityMode.EXPERT
            toolApprovalPolicy = ToolApprovalPolicy.NEVER
            toolRulesJson = """{"provider_web_search":"allow"}"""
        }
        val registry = AgentToolRegistry(app, prefs)
        val oldCatalog = registry.getToolDefinitions()
        assertTrue(oldCatalog.any { it.name == "provider_web_search" })
        prefs.providerManagedSearchEnabled = false
        val call = ToolCall("old", "provider_web_search", "{}")
        val result = registry.executeTool(call)
        assertFalse("入口被关闭的调用不应计入执行账本", call.name in prefs.calledToolNames)
        assertEquals(ToolPermissionRule.DENY, registry.resolveToolApproval(call))
        assertEquals("tool_denied", JSONObject(result.output).getString("error_type"))
        val names = registry.activeDefinitions(baseDefinitions = oldCatalog).map { it.name }
        assertFalse(call.name in names)
        assertTrue("web_search" in names)
    }

    @Test
    fun providerSearchCannotFallbackThroughDisabledOrDeniedLocalSearch() = runBlocking {
        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            providerManagedSearchEnabled = true
        }
        val registry = AgentToolRegistry(app, prefs)
        val call = ToolCall("provider", "provider_web_search", "{}")
        for (localEnabled in listOf(false, true)) {
            prefs.toolWebSearchEnabled = localEnabled
            prefs.toolRulesJson = if (localEnabled) """{"web_search":"deny"}""" else "{}"
            assertTrue(registry.activeDefinitions().any { it.name == call.name })
            val result = registry.executeTool(call)
            val json = JSONObject(result.output)
            assertTrue(result.isError)
            assertEquals("未授权本地检索，不得回退", "unavailable", json.optString("search_route"))
            assertEquals("hosted_search_unavailable", json.getString("error_type"))
            assertFalse(json.getBoolean("hosted_search_supported"))
        }
        prefs.toolRulesJson = "{}"
        assertEquals("local_fallback", JSONObject(registry.executeTool(call).output).getString("search_route"))
    }
}
