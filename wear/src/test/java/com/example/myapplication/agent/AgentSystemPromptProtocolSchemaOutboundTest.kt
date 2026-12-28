package com.example.myapplication.agent

import android.app.Application
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

/** Stronger wire-contract assertions for enabled and disabled tools on native protocols. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentSystemPromptProtocolSchemaOutboundTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        AgentPreferences(app).resetAll()
    }

    @Test
    fun nativeProtocolPayloadsKeepCorePromptAndOnlyExposeEnabledToolSchemas() = runBlocking {
        val cases = listOf(
            ProtocolCase(ApiProtocol.ANTHROPIC_MESSAGES, "anthropic-schema-model"),
            ProtocolCase(ApiProtocol.GEMINI_NATIVE, "gemini-schema-model")
        )
        val localizedContext = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        )

        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            for (protocolCase in cases) {
                for (localSearchEnabled in listOf(true, false)) {
                    val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                        baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                        apiKey = "local-wire-contract-test-key"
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
                        customSystemPrompt = "CUSTOM_SCHEMA_WIRE_TOKEN"
                        toolWebSearchEnabled = localSearchEnabled
                        providerManagedSearchEnabled = false
                        toolWorkspaceEnabled = false
                    }
                    val dispatcher = AgentDispatcher(
                        localizedContext,
                        AgentToolRegistry(localizedContext, prefs),
                        prefs
                    )
                    val requestJob = async(Dispatchers.IO) {
                        dispatcher.executeUserPrompt("schema wire contract") {}
                    }
                    val request = server.accept().use { socket ->
                        val captured = readRequest(socket)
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
                        captured
                    }
                    requestJob.await()

                    assertEquals(
                        "${protocolCase.protocol} must use its native endpoint",
                        when (protocolCase.protocol) {
                            ApiProtocol.ANTHROPIC_MESSAGES -> "POST /v1/messages HTTP/1.1"
                            ApiProtocol.GEMINI_NATIVE ->
                                "POST /v1/models/${protocolCase.modelName}:generateContent HTTP/1.1"
                            else -> error("Unexpected protocol")
                        },
                        request.requestLine
                    )
                    val systemPrompt = when (protocolCase.protocol) {
                        ApiProtocol.ANTHROPIC_MESSAGES -> request.body.getString("system")
                        ApiProtocol.GEMINI_NATIVE -> request.body
                            .getJSONObject("systemInstruction")
                            .getJSONArray("parts")
                            .getJSONObject(0)
                            .getString("text")
                        else -> error("Unexpected protocol")
                    }
                    AgentSystemPrompt.SECTION_RES_IDS
                        .map(localizedContext::getString)
                        .forEachIndexed { index, section ->
                            assertTrue("${protocolCase.protocol} missing core prompt section #$index", systemPrompt.contains(section))
                        }
                    assertTrue("custom instructions must reach the actual protocol payload", systemPrompt.contains("CUSTOM_SCHEMA_WIRE_TOKEN"))

                    val declarations = declarations(request.body, protocolCase.protocol)
                    val webSearch = (0 until declarations.length())
                        .map(declarations::getJSONObject)
                        .firstOrNull { it.optString("name") == "web_search" }
                    if (!localSearchEnabled) {
                        assertEquals("disabled web_search must not be sent to the provider", null, webSearch)
                        val device = (0 until declarations.length())
                            .map(declarations::getJSONObject)
                            .firstOrNull { it.optString("name") == "device" }
                        assertNotNull("disabling search must retain the enabled device tool", device)
                        val deviceSchema = when (protocolCase.protocol) {
                            ApiProtocol.ANTHROPIC_MESSAGES -> device!!.getJSONObject("input_schema")
                            ApiProtocol.GEMINI_NATIVE -> device!!.getJSONObject("parameters")
                            else -> error("Unexpected protocol")
                        }
                        assertEquals("object", deviceSchema.getString("type"))
                        val statusActions = deviceSchema.getJSONObject("properties")
                            .getJSONObject("action")
                            .getJSONArray("enum")
                            .asStringList()
                        assertTrue("the remaining device schema must retain its authorized status action", "status" in statusActions)
                    } else {
                        assertNotNull("enabled web_search must have a native declaration", webSearch)
                        val schema = when (protocolCase.protocol) {
                            ApiProtocol.ANTHROPIC_MESSAGES -> webSearch!!.getJSONObject("input_schema")
                            ApiProtocol.GEMINI_NATIVE -> webSearch!!.getJSONObject("parameters")
                            else -> error("Unexpected protocol")
                        }
                        assertEquals("object", schema.getString("type"))
                        assertEquals(
                            "string",
                            schema.getJSONObject("properties").getJSONObject("query").getString("type")
                        )
                        assertEquals(listOf("query"), schema.getJSONArray("required").asStringList())
                        assertEquals(
                            "integer",
                            schema.getJSONObject("properties").getJSONObject("fetch_top").getString("type")
                        )
                    }
                    assertFalse(
                        "disabled workspace tools must not leak into the outbound schema",
                        (0 until declarations.length()).map(declarations::getJSONObject)
                            .any { it.optString("name").startsWith("fs_") }
                    )
                }
            }
        }
    }

    private fun declarations(body: JSONObject, protocol: ApiProtocol): JSONArray = when (protocol) {
        ApiProtocol.ANTHROPIC_MESSAGES -> body.optJSONArray("tools")
            ?: error("Anthropic payload omitted enabled tool declarations")
        ApiProtocol.GEMINI_NATIVE -> body.optJSONArray("tools")
            ?.optJSONObject(0)
            ?.optJSONArray("functionDeclarations")
            ?: error("Gemini payload omitted enabled function declarations")
        else -> error("Unexpected protocol")
    }

    private fun JSONArray.asStringList(): List<String> = (0 until length()).map { getString(it) }

    private fun readRequest(socket: Socket): CapturedRequest {
        socket.soTimeout = 5_000
        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val requestLine = input.readLine() ?: error("missing request line")
        val headers = mutableMapOf<String, String>()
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
        return CapturedRequest(requestLine, JSONObject(requestBody))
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

    private data class ProtocolCase(val protocol: ApiProtocol, val modelName: String)
    private data class CapturedRequest(val requestLine: String, val body: JSONObject)
}
