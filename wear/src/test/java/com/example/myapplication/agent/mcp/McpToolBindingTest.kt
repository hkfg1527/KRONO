package com.example.myapplication.agent.mcp

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * MCP 装配点：真实 HTTP 服务器 + 真实 JSON-RPC。
 * 覆盖注册（前缀 + 重名让位）、执行、服务端 error 降级、连接被拒降级、超时预算、
 * 以及开关关闭时的"零请求"。
 */
class McpToolBindingTest {

    private lateinit var server: FakeMcpServer

    private var binding: McpToolBinding? = null

    @Before
    fun setUp() {
        server = FakeMcpServer()
        server.startServer()
    }

    @After
    fun tearDown() {
        binding?.close()
        server.stop()
    }

    private fun bindingFor(endpoint: String, enabled: Boolean = true): McpToolBinding {
        val created = McpToolBinding(
            endpointSource = { endpoint },
            enabledSource = { enabled },
            timeouts = McpTimeouts(connectMs = 1500, readMs = 2000, requestMs = 5000)
        )
        binding = created
        return created
    }

    private fun json(text: String): McpJson.Obj = McpJson.parse(text) as McpJson.Obj

    private fun field(json: McpJson.Obj, name: String): String? = json.field(name)?.stringValue()

    @Test
    fun refreshRegistersPrefixedToolsAndYieldsToReservedNames() = runBlocking {
        val binding = bindingFor(server.endpointUrl)
        val report = binding.refresh()

        assertEquals("ok", report.status)
        assertEquals("fake-mcp", report.serverName)
        assertEquals("2024-11-05", report.protocolVersion)
        assertEquals(listOf("mcp_echo", "mcp_add", "mcp_fail_now"), report.tools)

        val definitions = binding.toolDefinitions(emptySet())
        assertEquals(listOf("mcp_echo", "mcp_add", "mcp_fail_now"), definitions.map { it.name })
        assertTrue("描述里必须标出 MCP 来源：" + definitions.first().description, definitions.first().description.contains("MCP"))
        assertNotNull(definitions.first().parametersSchema)

        val collision = binding.toolDefinitions(setOf("mcp_echo"))
        assertEquals("与内置工具重名时远端工具必须让位", listOf("mcp_add", "mcp_fail_now"), collision.map { it.name })
    }

    @Test
    fun aFailedCallDoesNotHideTheWholeRemoteCatalog() = runBlocking {
        // 回归：一次工具调用抛异常时，以前会把 snapshot 的 tools 一起清空并锁 retryAtMs 15 秒 ——
        // 某条工具超时就会**把整份远端清单从模型视野里拿走**，而兄弟调用可能还在跑。
        // 用 callToolOverride 造"传输层抛异常"这条路：假服务器只能造"工具自报失败"，走不到 catch 分支。
        val failing = McpToolBinding(
            endpointSource = { server.endpointUrl },
            enabledSource = { true },
            callToolOverride = { _, _, _ -> throw McpTransportException("timeout", "读超时") }
        )
        this@McpToolBindingTest.binding = failing
        failing.refresh()
        assertEquals("准备阶段必须有三条远端工具", 3, failing.snapshot().tools.size)

        val failed = failing.toolResult("call_fail", "mcp_echo", "{}")
        // MCP 回执以 output 里的 status/error_type 表达失败（与内置工具的约定一致），不是 isError
        assertEquals("error", McpJson.parse(failed.output)?.field("status")?.stringValue())
        assertEquals("mcp_timeout", McpJson.parse(failed.output)?.field("error_type")?.stringValue())

        assertEquals("一次调用失败不许把整份清单清空", 3, failing.snapshot().tools.size)
        assertTrue("必须记下最后一次错误", !failing.snapshot().lastError.isNullOrEmpty())
        assertEquals("工具定义也必须还在", 3, failing.toolDefinitions(emptySet()).size)
    }

    @Test
    fun toolCallRoundTripsThroughRealServer() = runBlocking {
        val binding = bindingFor(server.endpointUrl)
        binding.refresh()

        val result = binding.toolResult("call_1", "mcp_echo", "{\"text\":\"你好\"}")
        assertEquals("call_1", result.toolCallId)
        assertEquals("mcp_echo", result.toolName)
        assertFalse("回执走 output 而不是 isError，与内置工具保持一致", result.isError)

        val payload = json(result.output)
        assertEquals("success", field(payload, "status"))
        assertEquals("mcp", field(payload, "source"))
        assertEquals("echo:你好", field(payload, "text"))
        assertEquals("127.0.0.1:" + server.port, field(payload, "server"))
        assertEquals("echo", field(payload, "tool"))
    }

    @Test
    fun serverReportedToolErrorDegradesToReadableResult() = runBlocking {
        val binding = bindingFor(server.endpointUrl)
        binding.refresh()

        val payload = json(binding.toolResult("call_2", "mcp_fail_now", "{}").output)
        assertEquals("error", field(payload, "status"))
        assertEquals("工具自报失败也要原样带回模型", "tool exploded", field(payload, "text"))
        assertEquals(true, payload.field("is_error")?.boolValue())
    }

    @Test
    fun jsonRpcErrorDegradesToStructuredFailure() = runBlocking {
        server.failCallWithRpcError = true
        val binding = bindingFor(server.endpointUrl)
        binding.refresh()

        val payload = json(binding.toolResult("call_3", "mcp_echo", "{}").output)
        assertEquals("error", field(payload, "status"))
        assertEquals("mcp_rpc_error", field(payload, "error_type"))
        assertEquals(true, payload.field("degraded")?.boolValue())
        assertTrue(
            "失败说明要带服务端原文：" + field(payload, "message"),
            field(payload, "message")!!.contains("fake server boom")
        )
    }

    @Test
    fun disabledSwitchMeansZeroRequests() = runBlocking {
        val binding = bindingFor(server.endpointUrl, enabled = false)

        assertEquals("disabled", binding.refresh().status)
        assertTrue("开关关闭时清单里不能有任何远端工具", binding.toolDefinitions(emptySet()).isEmpty())

        val payload = json(binding.toolResult("call_4", "mcp_echo", "{}").output)
        assertEquals("mcp_disabled", field(payload, "error_type"))
        assertEquals("开关关闭后一次请求都不许发出", 0, server.requestCount.get())
    }

    @Test
    fun nonHttpEndpointNeverConnects() = runBlocking {
        val binding = bindingFor("ftp://127.0.0.1:" + server.port + "/mcp")
        assertFalse(binding.isEnabled())

        val report = binding.refresh()
        assertEquals("invalid_endpoint", report.status)
        assertEquals("invalid_endpoint", report.errorKind)
        assertTrue("拒绝理由要说清是协议不允许：" + report.error, report.error.contains("ftp"))

        val payload = json(binding.toolResult("call_5", "mcp_echo", "{}").output)
        assertEquals("mcp_invalid_endpoint", field(payload, "error_type"))
        assertEquals(0, server.requestCount.get())
    }

    @Test
    fun refusedConnectionDegradesWithoutHanging() = runBlocking {
        val deadPort = freePort()
        val binding = bindingFor("http://127.0.0.1:" + deadPort + "/mcp")

        val started = System.currentTimeMillis()
        val report = binding.refresh()
        val refreshMs = System.currentTimeMillis() - started
        assertEquals("failed", report.status)
        assertEquals("connect", report.errorKind)
        assertTrue("连接被拒必须立刻返回，实际 " + refreshMs + "ms", refreshMs < 3000)

        val payload = json(binding.toolResult("call_6", "mcp_echo", "{}").output)
        assertEquals("mcp_connect", field(payload, "error_type"))
        assertEquals(true, payload.field("degraded")?.boolValue())
    }

    @Test
    fun readTimeoutIsBoundedInsideTheBinding() = runBlocking {
        // 假服务器睡 1200ms，被测读超时是 250ms —— 两者**故意不同值**：
        // 旧写法是 callDelayMs = 900 且断言 elapsed < 900，阈值与假服务器睡眠重合，
        // 一旦有人把睡眠调小，超时没生效也能过（0.0.0.90 审查点名）。
        server.callDelayMs = 1200
        val binding = McpToolBinding(
            endpointSource = { server.endpointUrl },
            enabledSource = { true },
            timeouts = McpTimeouts(connectMs = 1500, readMs = 250, requestMs = 4000)
        )
        this@McpToolBindingTest.binding = binding
        binding.refresh()

        val started = System.currentTimeMillis()
        val payload = json(binding.toolResult("call_7", "mcp_echo", "{\"text\":\"slow\"}").output)
        val elapsed = System.currentTimeMillis() - started
        assertEquals("mcp_timeout", field(payload, "error_type"))
        // 700ms = 读超时 250ms + 450ms 余量；仍远小于假服务器的 1200ms，
        // 所以"没在 250ms 档截断"一定会被抓到。
        assertTrue("读超时必须在 250ms 档截断（上限 700ms），实际 " + elapsed + "ms", elapsed < 700)
    }

    @Test
    fun endpointSwitchRejectsStaleSchemaCallUntilRefreshed() = runBlocking {
        val serverB = FakeMcpServer()
        serverB.startServer()
        try {
            var activeEndpoint = server.endpointUrl
            val switching = McpToolBinding(
                endpointSource = { activeEndpoint },
                enabledSource = { true },
                timeouts = McpTimeouts(connectMs = 1500, readMs = 2000, requestMs = 5000)
            )
            this@McpToolBindingTest.binding = switching

            val firstRefresh = switching.refresh()
            assertEquals("ok", firstRefresh.status)
            val firstGen = switching.snapshot().generation
            assertTrue(firstGen > 0L)
            assertTrue(switching.snapshot().tools.all { it.endpointUrl == server.endpointUrl })

            // Switch endpoint without refreshing; cached schema belongs to server A.
            activeEndpoint = serverB.endpointUrl
            val serverBRequestsBefore = serverB.requestCount.get()
            assertTrue(
                "切换端点后未刷新前不得暴露旧端点的工具 schema",
                switching.toolDefinitions(emptySet(), refreshWhenStale = false).isEmpty()
            )
            val mismatch = json(switching.toolResult("call_mismatch", "mcp_echo", "{\"text\":\"stale\"}").output)
            assertEquals("error", field(mismatch, "status"))
            assertEquals("mcp_endpoint_mismatch", field(mismatch, "error_type"))
            assertTrue("错误消息须提示刷新", field(mismatch, "message")!!.contains("刷新"))
            assertEquals("绝不能拿着旧 schema 直接调用新端点", serverBRequestsBefore, serverB.requestCount.get())

            // After explicit refresh, tools rebind to server B with a new generation.
            val secondRefresh = switching.refresh()
            assertEquals("ok", secondRefresh.status)
            assertTrue(switching.snapshot().generation > firstGen)
            assertTrue(switching.snapshot().tools.all { it.endpointUrl == serverB.endpointUrl })
            val rebound = json(switching.toolResult("call_rebound", "mcp_echo", "{\"text\":\"fresh\"}").output)
            assertEquals("success", field(rebound, "status"))
            assertEquals("echo:fresh", field(rebound, "text"))
            assertEquals("127.0.0.1:" + serverB.port, field(rebound, "server"))
        } finally {
            serverB.stop()
        }
    }
}
