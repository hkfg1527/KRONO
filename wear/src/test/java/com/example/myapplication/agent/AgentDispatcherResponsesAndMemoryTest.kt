package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.AgentMemory
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.remote.ConsoleJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherResponsesAndMemoryTest {

    @Test
    fun openaiResponsesNonStreamingSendsInputAndParsesFunctionCallAndOutputText() = runBlocking {
        val requests = mutableListOf<Pair<String, JSONObject>>()
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val configBook = ModelConfigBook(
                listOf(
                    ModelConfig(
                        id = "gpt-5-resp",
                        protocol = ApiProtocol.OPENAI_RESPONSES,
                        supportsToolCall = true,
                        supportsThinking = true,
                    )
                )
            )
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-resp"
                modelName = "gpt-5-resp"
                modelConfigsJson = ModelConfigCodec.encode(configBook)
                streamMode = false
                showThoughtChain = true
                requestRetries = 0
                toolDeviceStatusEnabled = true
            }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            val states = mutableListOf<AgentExecutionState>()
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("看看电量") { states += it }
            }

            // Round 1: reasoning + function_call
            server.accept().use { socket ->
                val (path, body) = readHttpRequest(socket)
                requests += path to body
                val resp1 = """
                    {
                      "id": "resp_1",
                      "output": [
                        {"type": "reasoning", "summary": [{"type": "summary_text", "text": "先查设备状态"}]},
                        {"type": "function_call", "id": "fc_1", "call_id": "call_r1", "name": "get_device_status", "arguments": "{}"}
                      ],
                      "usage": {"input_tokens": 12, "output_tokens": 4, "total_tokens": 16}
                    }
                """.trimIndent()
                writeJsonResponse(socket, resp1)
            }

            // Round 2: message output_text
            server.accept().use { socket ->
                val (path, body) = readHttpRequest(socket)
                requests += path to body
                val resp2 = """
                    {
                      "id": "resp_2",
                      "output": [
                        {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "电量查询完毕"}]}
                      ],
                      "usage": {"input_tokens": 20, "output_tokens": 6, "total_tokens": 26}
                    }
                """.trimIndent()
                writeJsonResponse(socket, resp2)
            }

            job.await()
            val finalState = states.last()
            assertEquals(2, requests.size)
            val (path1, req1) = requests[0]
            assertTrue("Responses 协议必须打向 /responses: $path1", path1.endsWith("/v1/responses"))
            assertTrue("Responses 请求必须使用 input 而非 messages", req1.has("input") && !req1.has("messages"))
            assertTrue("Responses 请求必须使用 max_output_tokens", req1.has("max_output_tokens") && !req1.has("max_tokens"))
            assertTrue("Responses 工具结果必须携带 call_r1", requests[1].second.getJSONArray("input").toString().contains("call_r1"))
            assertEquals("电量查询完毕", finalState.finalResponse)
            assertEquals(null, finalState.errorMessage)
        }
    }

    @Test
    fun openaiResponsesStreamingParsesToolCallAndTextThroughDispatcher() = runBlocking {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val configBook = ModelConfigBook(
                listOf(
                    ModelConfig(
                        id = "gpt-5-resp-stream",
                        protocol = ApiProtocol.OPENAI_RESPONSES,
                        supportsToolCall = true,
                        supportsThinking = true,
                    )
                )
            )
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-resp"
                modelName = "gpt-5-resp-stream"
                modelConfigsJson = ModelConfigCodec.encode(configBook)
                streamMode = true
                showThoughtChain = true
                requestRetries = 0
                toolDeviceStatusEnabled = true
            }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            val states = LinkedBlockingQueue<AgentExecutionState>()
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("流式测") { states.offer(it) }
            }

            server.accept().use { socket ->
                val (_, body) = readHttpRequest(socket)
                assertTrue(body.has("input"))
                val out = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
                out.write("""data: {"type":"response.reasoning_summary_text.delta","delta":"思索中"}""" + "\n\n")
                out.write("""data: {"type":"response.output_item.added","output_index":1,"item":{"id":"fc_1","type":"function_call","call_id":"call_s1","name":"get_device_status","arguments":""}}""" + "\n\n")
                out.write("""data: {"type":"response.function_call_arguments.delta","output_index":1,"delta":"{}"}""" + "\n\n")
                out.write("""data: {"type":"response.completed","response":{"usage":{"input_tokens":10,"output_tokens":3,"total_tokens":13}}}""" + "\n\n")
                out.flush()
            }

            server.accept().use { socket ->
                val (_, body) = readHttpRequest(socket)
                assertTrue("工具回执必须带回 call_s1", body.getJSONArray("input").toString().contains("call_s1"))
                val out = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
                out.write("""data: {"type":"response.output_text.delta","delta":"一切正常"}""" + "\n\n")
                out.write("""data: {"type":"response.completed"}""" + "\n\n")
                out.flush()
            }

            job.await()
            val finalState = states.last()
            assertEquals("一切正常", finalState.finalResponse)
            assertEquals(null, finalState.errorMessage)
        }
    }

    @Test
    fun nonStreamingThinkTagFlushPublishesTrailingPrefixToConversationBlocks() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "test"
                streamMode = false
                showThoughtChain = true
                requestRetries = 0
            }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            val states = mutableListOf<AgentExecutionState>()
            val job = async(Dispatchers.IO) { dispatcher.executeUserPrompt("hi") { states += it } }

            server.accept().use { socket ->
                readHttpRequest(socket)
                writeJsonResponse(
                    socket,
                    """{"choices":[{"message":{"role":"assistant","content":"<"},"finish_reason":"stop"}]}"""
                )
            }

            job.await()
            val finalState = states.last()
            assertEquals("<", finalState.finalResponse)
            val lastText = finalState.conversationBlocks.lastOrNull() as? ConversationBlock.Text
            assertEquals("非流式 thinkExtractor.flush 出来的尾部字符也必须进入正文块", "<", lastText?.content)
        }
    }

    @Test
    fun structuredMemoryEntriesTriggerSystemPromptSyncCountAndClear() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val memory = AgentMemory(app)
        memory.clearLongTermMemory()

        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            memoryEnabled = true
        }
        val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
        dispatcher.resetConversation()

        memory.addEntry("用户住在杭州且喜欢简洁回答")
        dispatcher.syncSystemPromptNowForTest()

        val systemMsg = dispatcher.getConversationHistory().first().content.orEmpty()
        assertTrue(
            "结构化记忆写入后 syncSystemPromptNowForTest 必须立即重建系统提示词",
            systemMsg.contains("用户住在杭州且喜欢简洁回答")
        )
        assertTrue("getMemoryFactCount 必须计入结构化记忆条目", dispatcher.getMemoryFactCount() >= 1)
        assertEquals(1, dispatcher.getMemoryFactCount())
        memory.rememberFact("偏好公制单位", AgentPreferences.MAX_MEMORY_FACTS)
        memory.addEntry("城市：上海\n语言：中文")
        assertEquals(3, dispatcher.getMemoryFactCount())
        dispatcher.syncSystemPromptNowForTest()
        val updated = dispatcher.getConversationHistory().first().content.orEmpty()
        for (text in listOf("偏好公制单位", "城市：上海\n语言：中文")) {
            assertEquals(1, Regex(Regex.escape(text)).findAll(updated).count())
        }
        assertEquals(3, memory.listEntries().size)

        dispatcher.clearLongTermMemory()
        assertTrue("clearLongTermMemory 必须同时清空结构化记忆条目", memory.listEntries().isEmpty())
        assertEquals(0, dispatcher.getMemoryFactCount())
    }

    @Test
    fun perToolAskRuleRequiresConfirmationEvenWhenGlobalPolicyIsNever() = runBlocking {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-ask-rule"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.EXPERT
                toolApprovalPolicy = ToolApprovalPolicy.NEVER
                toolRulesJson = """{"get_device_status":"ask"}"""
                toolDeviceStatusEnabled = true
            }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            val approvals = mutableListOf<String>()
            dispatcher.onRequireConfirmation = { toolName, _, _ ->
                approvals += toolName
                true
            }
            val job = async(Dispatchers.IO) { dispatcher.executeUserPrompt("查设备状态") {} }

            server.accept().use { socket ->
                readHttpRequest(socket)
                writeJsonResponse(
                    socket,
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"ask-1","type":"function","function":{"name":"get_device_status","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
                )
            }
            server.accept().use { socket ->
                readHttpRequest(socket)
                writeJsonResponse(
                    socket,
                    """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
                )
            }

            job.await()
            assertEquals("ASK 必须覆盖全局 NEVER 自动放行", listOf("get_device_status"), approvals)
        }
    }

    @Test fun modelGetsPortableNamesAndAliasWritesStillAskAndAuditRejection() = runBlocking {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 8000
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "test-wire"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.EXPERT
                toolApprovalPolicy = ToolApprovalPolicy.RISKY
            }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            val requests = mutableListOf<String>()
            val descriptions = mutableListOf<String>()
            dispatcher.onRequireConfirmation = { name, _, risk ->
                requests += name
                descriptions += risk.whatItDoes
                false
            }
            val job = async(Dispatchers.IO) { dispatcher.executeUserPrompt("保存文件") {} }
            val tools = server.accept().use { socket ->
                val payload = readHttpRequest(socket).second
                writeJsonResponse(socket,
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"write","type":"function","function":{"name":"fs_write","arguments":"{\"path\":\"private.txt\",\"content\":\"sensitive\"}"}}]},"finish_reason":"tool_calls"}]}""")
                payload.getJSONArray("tools")
            }
            server.accept().use { socket ->
                readHttpRequest(socket)
                writeJsonResponse(socket, """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""")
            }
            job.await()
            val names = (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function").getString("name") }
            assertTrue(names.toString(), "fs_write" in names && "fs.write" !in names)
            val authorizedNames = dispatcher.getRegisteredTools().map { it.name }.toSet()
            assertTrue(
                "工具上下文裁剪只能发送当前授权集合中的 schema: sent=$names authorized=$authorizedNames",
                names.all(authorizedNames::contains),
            )
            assertEquals(listOf("fs_write"), requests)
            assertFalse(java.io.File(app.filesDir, "workspace/private.txt").exists())
            val entries = RuntimeDependencies.from(app).auditLogStore.readAll().getOrThrow()
            assertTrue(entries.any { it.toolName == "fs_write" && it.outcome == AuditOutcome.DENIED })
            assertTrue("审批卡必须展示将写入的文件", descriptions.single().contains("private.txt"))
            assertFalse(descriptions.single().contains("sensitive"))
        }
    }

    private fun readHttpRequest(socket: java.net.Socket): Pair<String, JSONObject> {
        socket.soTimeout = 5_000
        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val requestLine = reader.readLine() ?: ""
        val path = requestLine.split(' ').getOrNull(1).orEmpty()
        val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val length = headers.first { it.startsWith("Content-Length:", true) }.substringAfter(':').trim().toInt()
        val buf = CharArray(length)
        var off = 0
        while (off < length) {
            val n = reader.read(buf, off, length - off)
            if (n < 0) break
            off += n
        }
        return path to JSONObject(String(buf, 0, off))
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
