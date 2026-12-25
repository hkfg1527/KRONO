package com.example.myapplication.agent

import android.app.Application
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
import java.util.Locale

/**
 * Stage 3 wire coverage for the two OpenAI-compatible protocols that were not
 * covered by the prompt-specific outbound tests. This captures the actual
 * HTTP body, including the empty/default prompt path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentSystemPromptAzureResponsesOutboundTest {
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        AgentPreferences(app).resetAll()
    }

    @Test
    fun azureAndResponsesCarryPromptSectionsForCustomAndDefaultModes() = runBlocking {
        val cases = listOf(
            ProtocolCase(ApiProtocol.AZURE_OPENAI, "azure-stage3-wire"),
            ProtocolCase(ApiProtocol.OPENAI_RESPONSES, "responses-stage3-wire"),
        )
        val locales = listOf(Locale.US, Locale.SIMPLIFIED_CHINESE)
        val modes = listOf(
            PromptMode("default", custom = "", presetJson = "[]", activePreset = ""),
            PromptMode(
                "custom",
                custom = "CUSTOM_STAGE3_${System.nanoTime()}",
                presetJson = "[{\"id\":\"wire\",\"name\":\"wire\",\"prompt\":\"PRESET_STAGE3_WIRE\"}]",
                activePreset = "wire",
            ),
        )

        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            for (protocolCase in cases) {
                for (locale in locales) {
                    val localizedContext = app.createConfigurationContext(
                        Configuration(app.resources.configuration).apply { setLocale(locale) }
                    )
                    for (mode in modes) {
                        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                            baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                            apiKey = "stage3-wire-key"
                            modelName = protocolCase.model
                            modelConfigsJson = ModelConfigCodec.encode(
                                ModelConfigBook(
                                    listOf(
                                        ModelConfig(
                                            id = protocolCase.model,
                                            protocol = protocolCase.protocol,
                                            supportsToolCall = false,
                                        )
                                    )
                                )
                            )
                            streamMode = false
                            requestRetries = 0
                            customSystemPrompt = mode.custom
                            promptPresetsJson = mode.presetJson
                            activePromptPresetId = mode.activePreset
                        }
                        val dispatcher = AgentDispatcher(
                            localizedContext,
                            AgentToolRegistry(localizedContext, prefs),
                            prefs,
                        )
                        val requestJob = async(Dispatchers.IO) {
                            dispatcher.executeUserPrompt("stage3 wire ${mode.name}") {}
                        }
                        val request = server.accept().use { socket ->
                            val captured = readRequest(socket)
                            writeJsonResponse(
                                socket,
                                when (protocolCase.protocol) {
                                    ApiProtocol.AZURE_OPENAI ->
                                        """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
                                    ApiProtocol.OPENAI_RESPONSES ->
                                        """{"output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]}"""
                                    else -> error("unexpected protocol")
                                },
                            )
                            captured
                        }
                        requestJob.await()

                        assertEquals(
                            "${protocolCase.protocol} must use the expected endpoint",
                            when (protocolCase.protocol) {
                                ApiProtocol.AZURE_OPENAI -> "POST /v1/chat/completions HTTP/1.1"
                                ApiProtocol.OPENAI_RESPONSES -> "POST /v1/responses HTTP/1.1"
                                else -> error("unexpected protocol")
                            },
                            request.requestLine,
                        )
                        val systemPrompt = when (protocolCase.protocol) {
                            ApiProtocol.AZURE_OPENAI -> request.body.getJSONArray("messages")
                                .getJSONObject(0).getString("content")
                            ApiProtocol.OPENAI_RESPONSES -> request.body.getString("instructions")
                            else -> error("unexpected protocol")
                        }
                        val expectedSections = AgentSystemPrompt.SECTION_RES_IDS.map(localizedContext::getString)
                        expectedSections.forEachIndexed { index, section ->
                            assertTrue(
                                "${protocolCase.protocol} locale=$locale mode=${mode.name} missing section #$index",
                                systemPrompt.contains(section),
                            )
                        }
                        expectedSections.zipWithNext().forEach { (before, after) ->
                            assertTrue(
                                "${protocolCase.protocol} locale=$locale prompt order changed",
                                systemPrompt.indexOf(before) < systemPrompt.indexOf(after),
                            )
                        }
                        if (mode.name == "custom") {
                            assertTrue(systemPrompt.contains(mode.custom))
                            assertTrue(systemPrompt.contains("PRESET_STAGE3_WIRE"))
                            assertTrue(systemPrompt.indexOf(expectedSections.last()) < systemPrompt.indexOf(mode.custom))
                        } else {
                            assertFalse(systemPrompt.contains("CUSTOM_STAGE3_"))
                            assertFalse(systemPrompt.contains("PRESET_STAGE3_WIRE"))
                        }
                    }
                }
            }
        }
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
            if (count < 0) error("incomplete body")
            offset += count
        }
        return CapturedRequest(requestLine, JSONObject(String(chars).toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8)))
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

    private data class ProtocolCase(val protocol: ApiProtocol, val model: String)
    private data class PromptMode(
        val name: String,
        val custom: String,
        val presetJson: String,
        val activePreset: String,
    )
    private data class CapturedRequest(val requestLine: String, val body: JSONObject)
}
