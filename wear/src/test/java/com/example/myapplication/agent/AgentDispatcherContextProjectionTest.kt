package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** Captures provider-facing payloads to verify the dispatcher uses a bounded scoped context view. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherContextProjectionTest {
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        AgentPreferences(app).resetAll()
    }

    @Test
    fun everyMainProtocolUsesRelevantEvidenceAndOnlyAuthorizedToolSchemas() = runBlocking {
        val cases = listOf(
            ProtocolCase(ApiProtocol.OPENAI_CHAT, "openai-context"),
            ProtocolCase(ApiProtocol.AZURE_OPENAI, "azure-context"),
            ProtocolCase(ApiProtocol.OPENAI_RESPONSES, "responses-context"),
            ProtocolCase(ApiProtocol.ANTHROPIC_MESSAGES, "anthropic-context"),
            ProtocolCase(ApiProtocol.GEMINI_NATIVE, "gemini-context"),
        )
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            for (case in cases) {
                val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                    baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                    apiKey = "context-projection-test-key"
                    modelName = case.model
                    modelConfigsJson = ModelConfigCodec.encode(
                        ModelConfigBook(listOf(ModelConfig(
                            id = case.model,
                            protocol = case.protocol,
                            supportsToolCall = true,
                        )))
                    )
                    streamMode = false
                    requestRetries = 0
                    maxContextTurns = 2
                    autoCompressContext = false
                    toolWebSearchEnabled = true
                    providerManagedSearchEnabled = false
                }
                val registry = AgentToolRegistry(app, prefs)
                val dispatcher = AgentDispatcher(app, registry, prefs)
                val activeNames = dispatcher.getRegisteredTools().map { it.name }.toSet()
                assertTrue("test fixture must authorize web_search for ${case.protocol}", "web_search" in activeNames)
                dispatcher.loadConversationHistory(longHistory())
                val requestJob = async(Dispatchers.IO) {
                    dispatcher.executeUserPrompt("search cedar") {}
                }

                val captured = server.accept().use { socket ->
                    val request = readRequest(socket)
                    writeResponse(socket, responseFor(case.protocol))
                    request
                }
                requestJob.await()

                val body = JSONObject(captured.body)
                val encoded = body.toString()
                assertTrue("${case.protocol}: relevant old evidence must be retrieved", encoded.contains("projection-old-cedar-marker"))
                assertTrue("${case.protocol}: recent context must remain in the hot window", encoded.contains("projection-recent-tail-marker"))
                assertFalse("${case.protocol}: unrelated older history must be omitted", encoded.contains("projection-distant-filler-0"))
                assertTrue("${case.protocol}: model must be told that old history was selectively omitted",
                    encoded.contains("中间省略的历史不表示没有发生") && encoded.contains("UNKNOWN、NOT_RUN、待确认回执不得视为成功"))

                val outboundNames = declaredToolNames(body, case.protocol)
                assertTrue("${case.protocol}: selected schemas must be a subset of authorized active tools",
                    activeNames.containsAll(outboundNames))
                assertTrue("${case.protocol}: the relevant active search schema must reach the provider",
                    "web_search" in outboundNames)
            }
        }
    }

    private fun longHistory(): List<ChatMessage> = buildList {
        add(ChatMessage(AgentRole.SYSTEM, "projection-system-marker"))
        repeat(100) { index ->
            val userText = when (index) {
                0 -> "projection-distant-filler-0"
                40 -> "projection-old-cedar-marker"
                else -> "projection-filler-$index"
            }
            add(ChatMessage(AgentRole.USER, userText))
            add(ChatMessage(AgentRole.ASSISTANT, "projection-reply-$index"))
        }
        add(ChatMessage(AgentRole.USER, "projection-recent-tail-marker"))
    }

    private fun declaredToolNames(body: JSONObject, protocol: ApiProtocol): Set<String> = when (protocol) {
        ApiProtocol.GEMINI_NATIVE -> body.optJSONArray("tools")
            ?.optJSONObject(0)?.optJSONArray("functionDeclarations")
            .namesFromObjects("name")
        ApiProtocol.ANTHROPIC_MESSAGES -> body.optJSONArray("tools").namesFromObjects("name")
        ApiProtocol.OPENAI_RESPONSES -> body.optJSONArray("tools").namesFromObjects("name")
        ApiProtocol.OPENAI_CHAT, ApiProtocol.AZURE_OPENAI -> body.optJSONArray("tools")
            .namesFromObjects("function.name")
    }

    private fun JSONArray?.namesFromObjects(path: String): Set<String> {
        if (this == null) return emptySet()
        return (0 until length()).mapNotNull { index ->
            val item = optJSONObject(index) ?: return@mapNotNull null
            if (path == "function.name") item.optJSONObject("function")?.optString("name")
            else item.optString(path)
        }.filter(String::isNotBlank).toSet()
    }

    private fun responseFor(protocol: ApiProtocol): String = when (protocol) {
        ApiProtocol.ANTHROPIC_MESSAGES -> """{"content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn"}"""
        ApiProtocol.GEMINI_NATIVE -> """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""
        ApiProtocol.OPENAI_RESPONSES -> """{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]}"""
        ApiProtocol.OPENAI_CHAT, ApiProtocol.AZURE_OPENAI -> """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
    }

    private fun readRequest(socket: Socket): CapturedRequest {
        socket.soTimeout = 5_000
        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val requestLine = input.readLine() ?: error("missing request line")
        val headers = linkedMapOf<String, String>()
        while (true) {
            val line = input.readLine() ?: error("incomplete headers")
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator > 0) headers[line.substring(0, separator).lowercase()] = line.substring(separator + 1).trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: error("missing content length")
        val chars = CharArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(chars, offset, length - offset)
            if (count < 0) error("incomplete request body")
            offset += count
        }
        val body = String(chars).toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8)
        return CapturedRequest(requestLine, body)
    }

    private fun writeResponse(socket: Socket, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val response = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(response.toByteArray(Charsets.ISO_8859_1))
            write(bytes)
            flush()
        }
    }

    private data class ProtocolCase(val protocol: ApiProtocol, val model: String)
    private data class CapturedRequest(val requestLine: String, val body: String)
}
