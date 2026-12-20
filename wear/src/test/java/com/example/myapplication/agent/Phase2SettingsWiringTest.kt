package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.remote.AgentPreferencesSettingsPort
import com.example.myapplication.agent.remote.ConsoleApi
import com.example.myapplication.agent.remote.ConsoleJson
import com.example.myapplication.agent.remote.ConsoleRequest
import com.example.myapplication.presentation.ui.settings.DiagnosticLogBuffer
import com.example.myapplication.presentation.ui.settings.SettingsStore
import com.example.myapplication.readProjectFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Phase2SettingsWiringTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        AgentPreferences(app).resetAll()
    }

    @Test
    fun mcpHeadersJsonForwardsCustomHeadersOnMcpRequests() = runBlocking {
        val capturedHeaders = mutableMapOf<String, String>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val prefs = AgentPreferences(app).apply {
                isMcpEnabled = true
                mcpEndpoint = "http://127.0.0.1:${server.localPort}/mcp"
                mcpHeadersJson = """{"X-Mcp-Auth":"secret-42","X-Tenant":"watch"}"""
            }
            val registry = AgentToolRegistry(app, prefs)
            val refreshJob = async(Dispatchers.IO) { registry.mcpTools.refresh() }

            server.accept().use { socket ->
                val (_, headers, body) = readRequest(socket)
                capturedHeaders.putAll(headers)
                val id = org.json.JSONObject(body).optLong("id", 1L)
                writeJsonResponse(
                    socket,
                    """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2024-11-05","serverInfo":{"name":"test","version":"1"}}}"""
                )
            }
            // notifications/initialized (best effort) + tools/list
            repeat(2) {
                runCatching {
                    server.soTimeout = 1_000
                    server.accept().use { socket ->
                        val (_, _, body) = readRequest(socket)
                        val json = org.json.JSONObject(body)
                        if (json.has("id")) {
                            writeJsonResponse(socket, """{"jsonrpc":"2.0","id":${json.getLong("id")},"result":{"tools":[]}}""")
                        } else {
                            writeJsonResponse(socket, "{}")
                        }
                    }
                }
            }

            refreshJob.await()
            assertEquals("secret-42", capturedHeaders["x-mcp-auth"])
            assertEquals("watch", capturedHeaders["x-tenant"])
        }
    }

    @Test
    fun promptPresetIsInjectedIntoSystemPromptAndTracksSelectionChanges() {
        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            promptPresetsJson = """[{"id":"concise","name":"极简","prompt":"STRICT_PRESET_TOKEN_99"}]"""
            activePromptPresetId = "concise"
        }
        val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
        dispatcher.resetConversation()
        val withPreset = dispatcher.getConversationHistory().first().content.orEmpty()
        assertTrue("激活预设文案必须进入系统提示词", withPreset.contains("STRICT_PRESET_TOKEN_99"))

        prefs.activePromptPresetId = ""
        dispatcher.syncSystemPromptNowForTest()
        val cleared = dispatcher.getConversationHistory().first().content.orEmpty()
        assertFalse("关闭预设后 sync 必须移除预设文案", cleared.contains("STRICT_PRESET_TOKEN_99"))
    }

    @Test
    fun subagentUsesSubagentIdleSpinLimitInsteadOfMainLoopLimit() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-test"
                modelName = "deepseek-chat"
                modelConfigsJson = ModelConfigCodec.encode(
                    ModelConfigBook(listOf(ModelConfig(id = "deepseek-chat", supportsToolCall = true)))
                )
                subAgentEnabled = true
                securityMode = com.example.myapplication.agent.contract.SecurityMode.EXPERT
                subagentMaxDepth = 1
                idleSpinStopAfter = 8
                subagentIdleSpinLimit = 2
                streamMode = false
                requestRetries = 0
                toolDeviceStatusEnabled = true
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            var serverCalls = 0
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("委派子代理") {}
            }

            // Main turn 1 -> calls run_subagent
            server.accept().use { socket ->
                readRequest(socket)
                serverCalls++
                writeJsonResponse(
                    socket,
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"mc1","type":"function","function":{"name":"run_subagent","arguments":"{\"task\":\"查电量\"}"}}]},"finish_reason":"tool_calls"}]}"""
                )
            }
            // Subagent turns: keep returning identical get_device_status call; must stop at 2!
            var subagentCalls = 0
            while (true) {
                val sock = try {
                    server.soTimeout = 1_500
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                sock.use { s ->
                    val (_, _, body) = readRequest(s)
                    val parsed = org.json.JSONObject(body)
                    val sys = parsed.getJSONArray("messages").getJSONObject(0).getString("content")
                    if (sys.contains("[Sub-agent]") || sys.contains("子代理")) {
                        subagentCalls++
                        writeJsonResponse(
                            s,
                            """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"sc_$subagentCalls","type":"function","function":{"name":"get_device_status","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
                        )
                    } else {
                        // Main final turn
                        writeJsonResponse(
                            s,
                            """{"choices":[{"message":{"role":"assistant","content":"已完成"},"finish_reason":"stop"}]}"""
                        )
                    }
                }
                if (subagentCalls >= 5) break
            }

            job.await()
            assertEquals("子代理必须按 subagentIdleSpinLimit=2 停机，而非主循环的 8", 2, subagentCalls)
        }
    }

    @Test
    fun subagentHonorsPerToolAskWhenGlobalPolicyIsNever() = runBlocking {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-subagent-ask"
                modelName = "deepseek-chat"
                modelConfigsJson = ModelConfigCodec.encode(
                    ModelConfigBook(listOf(ModelConfig(id = "deepseek-chat", supportsToolCall = true)))
                )
                subAgentEnabled = true
                securityMode = com.example.myapplication.agent.contract.SecurityMode.EXPERT
                subagentMaxDepth = 1
                idleSpinStopAfter = 8
                toolApprovalPolicy = ToolApprovalPolicy.NEVER
                toolRulesJson = """{"get_device_status":"ask"}"""
                streamMode = false
                requestRetries = 0
                toolDeviceStatusEnabled = true
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            val approvals = mutableListOf<String>()
            dispatcher.onRequireConfirmation = { toolName, _, _ ->
                approvals += toolName
                true
            }
            val job = async(Dispatchers.IO) { dispatcher.executeUserPrompt("委派查设备状态") {} }

            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(
                    socket,
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"mc-ask","type":"function","function":{"name":"run_subagent","arguments":"{\"task\":\"查设备状态\"}"}}]},"finish_reason":"tool_calls"}]}"""
                )
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(
                    socket,
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"sc-ask","type":"function","function":{"name":"get_device_status","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
                )
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, """{"choices":[{"message":{"role":"assistant","content":"子代理结果"},"finish_reason":"stop"}]}""")
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, """{"choices":[{"message":{"role":"assistant","content":"完成"},"finish_reason":"stop"}]}""")
            }

            job.await()
            assertEquals("子代理必须遵守显式 ASK", listOf("get_device_status"), approvals)
        }
    }

    @Test
    fun perModelContextWindowTokensDrivesAutoCompaction() = runBlocking {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-test"
                modelName = "tight-model"
                modelConfigsJson = ModelConfigCodec.encode(
                    ModelConfigBook(listOf(ModelConfig(id = "tight-model", contextWindowTokens = 4096, supportsToolCall = true)))
                )
                contextWindowTokens = 1_000_000
                historyCompressThreshold = 0.5f
                autoCompressContext = true
                keepLastTurns = 1
                maxContextTurns = 50
                streamMode = false
                requestRetries = 0
                toolDeviceStatusEnabled = true
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            // Seed older turns so dialog > 2
            dispatcher.loadConversationHistory(
                listOf(
                    ChatMessage(AgentRole.SYSTEM, "sys"),
                    ChatMessage(AgentRole.USER, "old user 1"),
                    ChatMessage(AgentRole.ASSISTANT, "old assistant 1"),
                    ChatMessage(AgentRole.USER, "old user 2"),
                    ChatMessage(AgentRole.ASSISTANT, "old assistant 2"),
                    ChatMessage(AgentRole.USER, "old user 3"),
                    ChatMessage(AgentRole.ASSISTANT, "old assistant 3"),
                )
            )

            var turn2MsgCount = -1
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("新问题") {}
            }

            // Round 1: report prompt_tokens=3000 (> 50% of 4096, < 50% of 1M global) and ask tool call
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(
                    socket,
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"t1","type":"function","function":{"name":"get_device_status","arguments":"{}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":3000,"completion_tokens":10,"total_tokens":3010}}"""
                )
            }
            // Round 2: inspect compacted message count (after compaction runs before Round 2)
            // Note: compactStrategy="summary" may call requestNarration; respond deterministically
            repeat(2) {
                server.accept().use { socket ->
                    val (_, _, body) = readRequest(socket)
                    val req = org.json.JSONObject(body)
                    val msgs = req.getJSONArray("messages")
                    val firstContent = msgs.getJSONObject(0).getString("content")
                    if (req.optDouble("temperature", -1.0) == 0.0 && msgs.length() == 1 && firstContent.contains("摘要")) {
                        writeJsonResponse(socket, """{"choices":[{"message":{"role":"assistant","content":"摘要：已省略早期三轮"}}]}""")
                    } else {
                        turn2MsgCount = msgs.length()
                        writeJsonResponse(socket, """{"choices":[{"message":{"role":"assistant","content":"完成"},"finish_reason":"stop"}]}""")
                    }
                }
            }

            job.await()
            assertTrue("单模型 4096 窗口达到阈值后第 2 轮必须已被压缩 (msgs=$turn2MsgCount)", turn2MsgCount in 1..6)
        }
    }

    @Test
    fun applyProviderProfileMapsWebProtocolsAndRuntimeSendsGlobalAndProfileHeadersAndRotatesKeys() = runBlocking {
        val prefs = AgentPreferences(app)
        prefs.saveProviderProfiles(
            ProviderProfileBook(
                profiles = listOf(
                    ProviderProfile(
                        id = "p_ant",
                        name = "ClaudeSite",
                        baseUrl = "https://claude.example.com",
                        apiKey = "sk-ant",
                        modelName = "claude-sonnet-4",
                        apiProtocol = "ANTHROPIC",
                    )
                ),
                activeProfileId = "p_ant"
            )
        )
        assertTrue(SettingsStore(app).applyProviderProfile("p_ant"))
        val mapped = ModelConfigCodec.decode(prefs.modelConfigsJson).findById("claude-sonnet-4")?.protocol
        assertEquals("网页短名称 ANTHROPIC 必须映射为 ANTHROPIC_MESSAGES", ApiProtocol.ANTHROPIC_MESSAGES, mapped)

        // Test runtime customHeaders (global + profile) and multi-key rotation on 401
        val seenAuths = mutableListOf<String>()
        val seenHeaders = mutableMapOf<String, String>()
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val pPrefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-key-1"
                modelName = "gpt-4o"
                customHeadersJson = """{"X-Global":"g-val"}"""
                streamMode = false
                requestRetries = 1
                retryBackoffMs = 0
                saveProviderProfiles(
                    ProviderProfileBook(
                        profiles = listOf(
                            ProviderProfile(
                                id = "p1",
                                name = "MultiKey",
                                baseUrl = "http://127.0.0.1:${server.localPort}/v1",
                                apiKey = "sk-key-1",
                                modelName = "gpt-4o",
                                apiProtocol = "OPENAI",
                                apiKeys = listOf("sk-key-1", "sk-key-2"),
                                customHeadersJson = """{"X-Profile":"p-val"}""",
                            )
                        ),
                        activeProfileId = "p1"
                    )
                )
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, pPrefs), pPrefs)
            val states = mutableListOf<AgentExecutionState>()
            val job = async(Dispatchers.IO) { dispatcher.executeUserPrompt("hi") { states += it } }

            // Attempt 1 -> 401
            server.accept().use { socket ->
                val (_, headers, _) = readRequest(socket)
                seenHeaders.putAll(headers)
                seenAuths += headers["authorization"].orEmpty()
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray())
                out.flush()
            }
            // Attempt 2 -> rotated to sk-key-2 -> 200
            server.accept().use { socket ->
                val (_, headers, _) = readRequest(socket)
                seenAuths += headers["authorization"].orEmpty()
                writeJsonResponse(socket, """{"choices":[{"message":{"role":"assistant","content":"已换备钥成功"}}]}""")
            }

            job.await()
            assertEquals("g-val", seenHeaders["x-global"])
            assertEquals("p-val", seenHeaders["x-profile"])
            assertEquals(listOf("Bearer sk-key-1", "Bearer sk-key-2"), seenAuths)
            assertEquals("已换备钥成功", states.last().finalResponse)
        }
    }

    @Test
    fun consoleExposesGlobalHeadersAndProxyAndAppJsUsesRealToolNamesAndDiagnosticBufferWorks() {
        val prefs = AgentPreferences(FakeSharedPreferences())
        val api = ConsoleApi(
            settings = AgentPreferencesSettingsPort(prefs),
            capabilities = { emptyMap() },
            actions = { "" },
            assets = { null },
            token = { "1234" },
            serverPort = { 8080 },
            uptime = { 0L },
        )
        val post = api.handle(
            ConsoleRequest(
                method = "POST",
                path = "/api/settings",
                query = mapOf("t" to "1234"),
                body = """{"customHeaders":{"Authorization":"Bearer sec-hdr-123456","X-Tag":"v1"},"proxyUrl":"http://127.0.0.1:7890"}""",
                bodyBytes = 100,
            )
        )
        assertEquals(200, post.status)
        val parsed = ConsoleJson.parseObject(post.text())!!
        val ignored = (parsed["ignored"] as? List<*>).orEmpty()
        assertFalse("customHeaders 不得进 ignored", "customHeaders" in ignored)
        assertFalse("proxyUrl 不得进 ignored", "proxyUrl" in ignored)
        val echoedSettings = parsed["settings"] as Map<*, *>
        assertFalse("customHeaders 中的敏感头必须脱敏", echoedSettings["customHeaders"].toString().contains("sec-hdr-123456"))
        assertEquals("http://127.0.0.1:7890", prefs.proxyUrl)

        val js = readProjectFile("src/main/assets/console/app.js")
        assertFalse("KNOWN_TOOLS 不得保留虚假工具 ID shell_exec", js.contains("'shell_exec'"))
        assertTrue("KNOWN_TOOLS 必须包含真实工具 run_shell", js.contains("'run_shell'"))
        assertTrue("KNOWN_TOOLS 必须包含真实工具 get_device_status", js.contains("'get_device_status'"))

        val prefsSrc = readProjectFile("src/main/java/com/example/myapplication/agent/AgentPreferences.kt")
        assertFalse("重复废弃字段 baiduAsrApiKey 应已移除", prefsSrc.contains("baiduAsrApiKey"))

        DiagnosticLogBuffer.clear()
        DiagnosticLogBuffer.record("W", "AgentDispatcher", "auth failed with Bearer sk-secret-99887766")
        val exported = File(SettingsStore(app).exportDiagnostics())
        assertTrue(exported.exists())
        val report = exported.readText()
        assertFalse("有真实缓冲日志时不应再输出占位符 [placeholder]", report.contains("[placeholder]"))
        assertFalse("诊断日志必须脱敏密钥", report.contains("sk-secret-99887766"))
    }

    private fun readRequest(socket: java.net.Socket): Triple<String, Map<String, String>, String> {
        socket.soTimeout = 5_000
        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val reqLine = reader.readLine() ?: ""
        val path = reqLine.split(' ').getOrNull(1).orEmpty()
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val buf = CharArray(len)
        var off = 0
        while (off < len) {
            val n = reader.read(buf, off, len - off)
            if (n < 0) break
            off += n
        }
        return Triple(path, headers, String(buf, 0, off))
    }

    private fun writeJsonResponse(socket: java.net.Socket, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val out = socket.getOutputStream()
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.ISO_8859_1)
        )
        out.write(bytes)
        out.flush()
    }
}
