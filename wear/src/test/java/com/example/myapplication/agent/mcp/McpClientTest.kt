package com.example.myapplication.agent.mcp

import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * MCP 客户端端到端：真实本地 HTTP 服务器 + 真实 JSON-RPC 收发，
 * 握手、清单、调用、SSE、错误降级、超时全部走真链路。
 */
class McpClientTest {

    private lateinit var server: FakeMcpServer

    @Before
    fun setUp() {
        server = FakeMcpServer()
        server.startServer()
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun client(timeouts: McpTimeouts = McpTimeouts(connectMs = 1500, readMs = 2000, requestMs = 5000)): McpClient {
        val verdict = McpEndpointPolicy.parse(server.endpointUrl)
        assertTrue(verdict is McpEndpointVerdict.Accept)
        return McpClient((verdict as McpEndpointVerdict.Accept).endpoint, timeouts)
    }

    @Test
    fun initializeReportsKronoIdentity() = runBlocking {
        client().ensureInitialized()
        assertEquals("KRONO", server.clientName)
        assertEquals("KRONO-MCP/1.0 (Android Wear OS)", server.clientAgent)
    }

    @Test
    fun handshakeAndToolDiscovery() = runBlocking {
        val client = client()
        val info = client.ensureInitialized()
        assertEquals("fake-mcp", info.name)
        assertEquals("2024-11-05", info.protocolVersion)

        val tools = client.listTools()
        assertEquals(listOf("echo", "add", "fail-now"), tools.map { tool -> tool.name })
        assertEquals("回显传入的文本", tools.first().description)
        assertNotNull("远端 inputSchema 必须被解析出来", tools.first().inputSchema)
        assertEquals(
            listOf("initialize", "notifications/initialized", "tools/list"),
            server.methods.toList()
        )
    }

    @Test
    fun handshakeAndDiscoveryWorkOverSse() = runBlocking {
        server.useSse = true
        val client = client()
        assertEquals("fake-mcp", client.ensureInitialized().name)
        assertEquals(listOf("echo", "add", "fail-now"), client.listTools().map { tool -> tool.name })
    }

    @Test
    fun handshakeWorksWithChunkedHttpResponses() = runBlocking {
        server.useChunkedResponse = true
        val client = client()
        assertEquals("fake-mcp", client.ensureInitialized().name)
        assertEquals(listOf("echo", "add", "fail-now"), client.listTools().map { tool -> tool.name })
    }

    @Test
    fun transportUsesResolvedAddressAndPreservesConfiguredHost() = runBlocking {
        val resolutions = mutableListOf<String>()
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val timeouts = McpTimeouts(connectMs = 1500, readMs = 2000, requestMs = 5000)
        val transport = McpHttpTransport(timeouts) { host ->
            resolutions.add(host)
            listOf(loopback)
        }
        val endpoint = McpEndpoint("http", "localhost", server.port, "/mcp", null)
        val client = McpClient(endpoint, timeouts, transport)

        assertEquals("fake-mcp", client.ensureInitialized().name)
        assertEquals("localhost:${server.port}", server.lastHostHeader)
        assertTrue("每次请求都必须使用受策略检查的解析器", resolutions.isNotEmpty())
        assertTrue("DNS 查询必须针对配置主机", resolutions.all { it == "localhost" })
    }

    @Test
    fun transportRefusesPrivateDnsAnswerBeforeConnecting() = runBlocking {
        val privateAddress = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        val timeouts = McpTimeouts(connectMs = 1500, readMs = 2000, requestMs = 5000)
        val transport = McpHttpTransport(timeouts) { listOf(privateAddress) }
        val endpoint = McpEndpoint("http", "mcp.example", server.port, "/mcp", null)
        val client = McpClient(endpoint, timeouts, transport)

        try {
            client.ensureInitialized()
            fail("DNS 解析到私网地址时必须拒绝发送请求")
        } catch (error: McpTransportException) {
            assertEquals("private_network", error.kind)
        }
        assertEquals("被拒绝的私网目标不能收到任何请求", 0, server.requestCount.get())
    }

    @Test
    fun requestDeadlineBoundsSlowDripResponsesEvenWhenReadTimeoutDoesNotFire() = runBlocking {
        val listener = ServerSocket(0)
        val responseBody = """{"jsonrpc":"2.0","id":1,"result":{"serverInfo":{"name":"slow"}}}"""
            .toByteArray(Charsets.UTF_8)
        val serverThread = Thread {
            try {
                listener.accept().use { socket ->
                    socket.soTimeout = 1500
                    val input = socket.getInputStream()
                    var matched = 0
                    while (matched < 4) {
                        val value = input.read()
                        if (value < 0) return@Thread
                        matched = when {
                            matched == 0 && value == '\r'.code -> 1
                            matched == 1 && value == '\n'.code -> 2
                            matched == 2 && value == '\r'.code -> 3
                            matched == 3 && value == '\n'.code -> 4
                            value == '\r'.code -> 1
                            else -> 0
                        }
                    }
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${responseBody.size}\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().apply {
                        write(headers.toByteArray(Charsets.ISO_8859_1))
                        flush()
                        for (byte in responseBody) {
                            write(byte.toInt())
                            flush()
                            Thread.sleep(60)
                        }
                    }
                }
            } catch (_: Exception) {
                // 请求预算到期时客户端关闭 socket，测试只关心客户端的返回时限。
            } finally {
                runCatching { listener.close() }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val timeouts = McpTimeouts(connectMs = 500, readMs = 250, requestMs = 400)
        val endpoint = McpEndpoint("http", "127.0.0.1", listener.localPort, "/mcp", null)
        val client = McpClient(endpoint, timeouts)
        val started = System.currentTimeMillis()
        try {
            client.ensureInitialized()
            fail("连续慢速响应必须受整次请求预算限制")
        } catch (error: McpTransportException) {
            assertEquals("timeout", error.kind)
        } finally {
            client.close()
            runCatching { listener.close() }
        }
        val elapsed = System.currentTimeMillis() - started
        assertTrue("整次请求预算 400ms 必须阻止逐字节慢传输拖延，实际 ${elapsed}ms", elapsed < 1200)
        serverThread.join(1500)
    }

    @Test
    fun transportTruncatesOversizedResponseBodyAtTheByteLimit() {
        server.responseBodyOverride = "x".repeat(70 * 1024)
        val endpoint = (McpEndpointPolicy.parse(server.endpointUrl) as McpEndpointVerdict.Accept).endpoint
        val response = McpHttpTransport().post(endpoint, "{}", emptyMap())

        assertTrue("超大响应必须带截断标记", response.body.endsWith("…[truncated]"))
        assertTrue("响应缓冲必须被限制在约 64 KiB", response.body.length < 66 * 1024)
    }

    @Test
    fun toolCallReturnsServerText() = runBlocking {
        val client = client()
        val result = client.callTool("echo", McpJson.obj("text" to McpJson.Str("你好")))
        assertFalse(result.isError)
        assertEquals("echo:你好", result.text)
        assertEquals(1, result.content.size)

        val sum = client.callTool("add", McpJson.obj("a" to McpJson.Num(1.0), "b" to McpJson.Num(2.0)))
        assertEquals("sum=3", sum.text)
    }

    @Test
    fun serverReportedToolErrorIsReturnedNotThrown() = runBlocking {
        val client = client()
        val result = client.callTool("fail-now", McpJson.obj())
        assertTrue("工具自报失败必须体现在结果里", result.isError)
        assertEquals("tool exploded", result.text)
    }

    @Test
    fun jsonRpcErrorBecomesTransportFailure() = runBlocking {
        server.failCallWithRpcError = true
        val client = client()
        try {
            client.callTool("echo", McpJson.obj("text" to McpJson.Str("x")))
            fail("服务端返回 JSON-RPC error 时必须失败")
        } catch (error: McpTransportException) {
            assertEquals("rpc_error", error.kind)
            assertTrue("错误说明要带服务端原文：" + error.detail, error.detail.contains("fake server boom"))
        }
    }

    @Test
    fun refusedConnectionFailsFast() = runBlocking {
        val deadPort = freePort()
        val endpoint = McpEndpoint("http", "127.0.0.1", deadPort, "/mcp", null)
        val client = McpClient(endpoint, McpTimeouts(connectMs = 1500, readMs = 2000, requestMs = 4000))
        val started = System.currentTimeMillis()
        try {
            client.ensureInitialized()
            fail("端口没人监听时必须失败")
        } catch (error: McpTransportException) {
            assertEquals("connect", error.kind)
        }
        val elapsed = System.currentTimeMillis() - started
        assertTrue("连接被拒必须立刻返回，实际 " + elapsed + "ms", elapsed < 3000)
    }

    @Test
    fun readTimeoutIsBounded() = runBlocking {
        server.callDelayMs = 900
        val client = client(McpTimeouts(connectMs = 1500, readMs = 250, requestMs = 4000))
        client.ensureInitialized()
        val started = System.currentTimeMillis()
        try {
            client.callTool("echo", McpJson.obj("text" to McpJson.Str("slow")))
            fail("服务端拖过读超时后必须失败")
        } catch (error: McpTransportException) {
            assertEquals("timeout", error.kind)
        }
        val elapsed = System.currentTimeMillis() - started
        assertTrue("超时必须被 250ms 读超时截断，实际 " + elapsed + "ms", elapsed < 900)
    }

    @Test
    fun crossHostRedirectIsRefusedWithoutFollowingIt() = runBlocking {
        server.redirectLocation = "http://evil.example:" + server.port + "/mcp"
        val client = client()
        try {
            client.ensureInitialized()
            fail("跨主机重定向必须被拒绝")
        } catch (error: McpTransportException) {
            assertEquals("redirect_refused", error.kind)
            assertTrue("理由要记下两端主机：" + error.detail, error.detail.contains("evil.example"))
        }
        assertEquals("重定向不能被跟随：只该有原始那一次请求", 1, server.requestCount.get())
    }
}
