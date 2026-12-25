package com.example.myapplication.agent

import android.app.Application
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.R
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
import java.util.Locale

/** Stage 3 evidence that the assembled prompt reaches the real model request body. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentSystemPromptOutboundTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        AgentPreferences(app).resetAll()
    }

    @Test
    fun openAiRequestCarriesAllFiveSectionsAndCustomPresetStyleInOrder() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val locales = listOf(Locale.US, Locale.SIMPLIFIED_CHINESE)
            for (locale in locales) {
                val localizedContext = app.createConfigurationContext(
                    Configuration(app.resources.configuration).apply { setLocale(locale) }
                )
                val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                    baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                    apiKey = "sk-stage3-test"
                    modelName = "stage3-model"
                    modelConfigsJson = ModelConfigCodec.encode(
                        ModelConfigBook(listOf(ModelConfig(id = "stage3-model", supportsToolCall = false)))
                    )
                    streamMode = false
                    requestRetries = 0
                    customSystemPrompt = "CUSTOM_STAGE3_TOKEN"
                    promptPresetsJson = """[{"id":"stage3","name":"阶段3","prompt":"PRESET_STAGE3_TOKEN"}]"""
                    activePromptPresetId = "stage3"
                    replyStyle = ReplyStyle.DETAILED.storageKey
                }
                val dispatcher = AgentDispatcher(localizedContext, AgentToolRegistry(localizedContext, prefs), prefs)
                val expectedSections = AgentSystemPrompt.SECTION_RES_IDS.map(localizedContext::getString)
                val job = async(Dispatchers.IO) { dispatcher.executeUserPrompt("stage3 outbound") {} }

                val body = server.accept().use { socket ->
                    val (_, _, requestBody) = readRequest(socket)
                    writeJsonResponse(socket, """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""")
                    JSONObject(requestBody)
                }
                job.await()

                val messages = body.getJSONArray("messages")
                assertTrue("实际 OpenAI 请求必须包含 system 消息", messages.length() >= 2)
                assertEquals("system", messages.getJSONObject(0).getString("role"))
                val system = messages.getJSONObject(0).getString("content")
                expectedSections.forEachIndexed { index, section ->
                    assertTrue("locale=$locale 缺少系统提示词段落 #$index", system.contains(section))
                }
                expectedSections.zipWithNext().forEach { (before, after) ->
                    assertTrue("locale=$locale 五段系统提示词顺序必须稳定", system.indexOf(before) < system.indexOf(after))
                }
                assertTrue(system.contains("CUSTOM_STAGE3_TOKEN"))
                assertTrue(system.contains("PRESET_STAGE3_TOKEN"))
                val style = localizedContext.getString(R.string.agent_reply_style_detailed)
                assertTrue("locale=$locale 回答风格必须进入实际出站 system 请求", system.contains(style))
                assertTrue(system.indexOf(expectedSections.last()) < system.indexOf("CUSTOM_STAGE3_TOKEN"))
                assertTrue(system.indexOf("CUSTOM_STAGE3_TOKEN") < system.indexOf("PRESET_STAGE3_TOKEN"))
            }
        }
    }

    private fun readRequest(socket: java.net.Socket): Triple<String, Map<String, String>, String> {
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

    private fun writeJsonResponse(socket: java.net.Socket, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val response = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().use { output ->
            output.write(response.toByteArray(Charsets.ISO_8859_1))
            output.write(bytes)
            output.flush()
        }
    }
}
