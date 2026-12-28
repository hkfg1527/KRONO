package com.example.myapplication.agent

import android.app.Application
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale

/** Stage 3 evidence for the system prompt and tool schemas on non-OpenAI wire protocols. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentSystemPromptProtocolOutboundTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        AgentPreferences(app).resetAll()
    }

    @Test
    fun anthropicAndGeminiRequestsCarryLocalizedPromptAndEnabledToolSchema() = runBlocking {
        val cases = listOf(
            ProtocolCase(ApiProtocol.ANTHROPIC_MESSAGES, "anthropic-model", "anthropic"),
            ProtocolCase(ApiProtocol.GEMINI_NATIVE, "gemini-model", "gemini")
        )
        val locales = listOf(Locale.US, Locale.SIMPLIFIED_CHINESE)

        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            for (protocolCase in cases) {
                for (locale in locales) {
                    val localizedContext = app.createConfigurationContext(
                        Configuration(app.resources.configuration).apply { setLocale(locale) }
                    )
                    val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                        baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                        apiKey = "stage3-protocol-test-key"
                        modelName = protocolCase.modelName
                        modelConfigsJson = ModelConfigCodec.encode(
                            ModelConfigBook(
                                listOf(
                                    ModelConfig(
                                        id = protocolCase.modelName,
                                        protocol = protocolCase.protocol,
                                        supportsToolCall = true
                                    )
                                )
                            )
                        )
                        streamMode = false
                        requestRetries = 0
                        customSystemPrompt = "CUSTOM_PROTOCOL_STAGE3_TOKEN"
                        promptPresetsJson = """[{"id":"stage3-protocol","name":"阶段3协议","prompt":"PRESET_PROTOCOL_STAGE3_TOKEN"}]"""
                        activePromptPresetId = "stage3-protocol"
                        replyStyle = ReplyStyle.DETAILED.storageKey
                        toolWebSearchEnabled = true
                        providerManagedSearchEnabled = false
                    }
                    val dispatcher = AgentDispatcher(
                        localizedContext,
                        AgentToolRegistry(localizedContext, prefs),
                        prefs
                    )
                    val expectedSections = AgentSystemPrompt.SECTION_RES_IDS.map(localizedContext::getString)
                    val requestJob = async(Dispatchers.IO) {
                        dispatcher.executeUserPrompt("stage3 protocol outbound") {}
                    }

                    val request = server.accept().use { socket ->
                        val (requestLine, headers, requestBody) = readRequest(socket)
                        writeJsonResponse(
                            socket,
                            when (protocolCase.protocol) {
                                ApiProtocol.ANTHROPIC_MESSAGES ->
                                    """{"content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn"}"""
                                ApiProtocol.GEMINI_NATIVE ->
                                    """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""
                                else -> error("Unexpected protocol")
                            }
                        )
                        CapturedRequest(requestLine, headers, JSONObject(requestBody))
                    }
                    requestJob.await()

                    assertEquals(
                        "${protocolCase.protocol} must use its native endpoint",
                        when (protocolCase.protocol) {
                            ApiProtocol.ANTHROPIC_MESSAGES -> "POST /v1/messages HTTP/1.1"
                            ApiProtocol.GEMINI_NATIVE -> "POST /v1/models/${protocolCase.modelName}:generateContent HTTP/1.1"
                            else -> error("Unexpected protocol")
                        },
                        request.requestLine
                    )
                    assertEquals("application/json", request.headers["content-type"]?.substringBefore(';'))

                    val systemPrompt = when (protocolCase.protocol) {
                        ApiProtocol.ANTHROPIC_MESSAGES -> request.body.getString("system")
                        ApiProtocol.GEMINI_NATIVE -> request.body
                            .getJSONObject("systemInstruction")
                            .getJSONArray("parts")
                            .getJSONObject(0)
                            .getString("text")
                        else -> error("Unexpected protocol")
                    }
                    expectedSections.forEachIndexed { index, section ->
                        assertTrue("${protocolCase.label} locale=$locale missing prompt section #$index", systemPrompt.contains(section))
                    }
                    expectedSections.zipWithNext().forEach { (before, after) ->
                        assertTrue(
                            "${protocolCase.label} locale=$locale prompt section order changed",
                            systemPrompt.indexOf(before) < systemPrompt.indexOf(after)
                        )
                    }
                    assertTrue(systemPrompt.contains("CUSTOM_PROTOCOL_STAGE3_TOKEN"))
                    assertTrue(systemPrompt.contains("PRESET_PROTOCOL_STAGE3_TOKEN"))
                    val style = localizedContext.getString(com.example.myapplication.R.string.agent_reply_style_detailed)
                    assertTrue("${protocolCase.label} locale=$locale reply style missing", systemPrompt.contains(style))
                    assertTrue(systemPrompt.indexOf(expectedSections.last()) < systemPrompt.indexOf("CUSTOM_PROTOCOL_STAGE3_TOKEN"))
                    assertTrue(systemPrompt.indexOf("CUSTOM_PROTOCOL_STAGE3_TOKEN") < systemPrompt.indexOf("PRESET_PROTOCOL_STAGE3_TOKEN"))

                    val webSearchSchema = when (protocolCase.protocol) {
                        ApiProtocol.ANTHROPIC_MESSAGES -> {
                            val tools = request.body.optJSONArray("tools")
                            assertTrue("Anthropic request must include enabled tool definitions", tools != null && tools.length() > 0)
                            val declaration = (0 until tools!!.length())
                                .map(tools::getJSONObject)
                                .firstOrNull { it.optString("name") == "web_search" }
                            assertTrue("Anthropic request must expose the enabled web_search definition", declaration != null)
                            declaration!!.getJSONObject("input_schema")
                        }
                        ApiProtocol.GEMINI_NATIVE -> {
                            val declarations = request.body.optJSONArray("tools")
                                ?.optJSONObject(0)
                                ?.optJSONArray("functionDeclarations")
                            assertTrue("Gemini request must include enabled function declarations", declarations != null && declarations.length() > 0)
                            val declaration = (0 until declarations!!.length())
                                .map(declarations::getJSONObject)
                                .firstOrNull { it.optString("name") == "web_search" }
                            assertTrue("Gemini request must expose the enabled web_search function", declaration != null)
                            declaration!!.getJSONObject("parameters")
                        }
                        else -> error("Unexpected protocol")
                    }
                    assertEquals("object", webSearchSchema.getString("type"))
                    assertEquals(
                        "string",
                        webSearchSchema.getJSONObject("properties").getJSONObject("query").getString("type")
                    )
                }
            }
        }
    }

    private fun readRequest(socket: Socket): Triple<String, Map<String, String>, String> {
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
        val body = CharArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(body, offset, length - offset)
            if (count < 0) error("incomplete body")
            offset += count
        }
        val requestBody = String(body).toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8)
        return Triple(requestLine, headers, requestBody)
    }

    private fun writeJsonResponse(socket: Socket, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val response = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().use { output ->
            output.write(response.toByteArray(Charsets.ISO_8859_1))
            output.write(bytes)
            output.flush()
        }
    }

    private data class ProtocolCase(val protocol: ApiProtocol, val modelName: String, val label: String)

    private data class CapturedRequest(
        val requestLine: String,
        val headers: Map<String, String>,
        val body: JSONObject
    )
}
