package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.runtime.HarnessEventKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherBoundsAndStreamingFixTest {

    // ==================== K-03: Bounded line / body / error / fallback readers ====================

    @Test
    fun boundedLineReaderRejectsSingleGiantLineAndCumulativeFlood() {
        val giant = "x".repeat(AgentDispatcher.MAX_RESPONSE_CHARS + 16)
        BoundedLineReader(
            reader = StringReader(giant),
            maxLineChars = AgentDispatcher.MAX_RESPONSE_CHARS,
            maxTotalChars = AgentDispatcher.MAX_RESPONSE_CHARS,
        ).use { reader ->
            val line = reader.readLine()
            assertTrue("单条超长无换行响应必须返回 TooLarge: $line", line is BoundedLine.TooLarge)
        }

        // Exact limit succeeds
        BoundedLineReader(
            reader = StringReader("abcde\nfghij"),
            maxLineChars = 5,
            maxTotalChars = 11,
        ).use { reader ->
            assertEquals(BoundedLine.Line("abcde"), reader.readLine())
            assertEquals(BoundedLine.Line("fghij"), reader.readLine())
            assertEquals(BoundedLine.Eof, reader.readLine())
        }

        // Cumulative limit catches heartbeat-only flood
        BoundedLineReader(
            reader = StringReader(": hb\n".repeat(10)),
            maxLineChars = 16,
            maxTotalChars = 15,
        ).use { reader ->
            assertEquals(BoundedLine.Line(": hb"), reader.readLine())
            assertEquals(BoundedLine.Line(": hb"), reader.readLine())
            assertEquals(BoundedLine.Line(": hb"), reader.readLine())
            val overflow = reader.readLine()
            assertTrue(overflow is BoundedLine.TooLarge && overflow.cumulative)
        }

        // Handles CRLF and lone CR cleanly
        BoundedLineReader(
            reader = StringReader("one\r\ntwo\rthree"),
            maxLineChars = 16,
            maxTotalChars = 64,
        ).use { reader ->
            assertEquals(BoundedLine.Line("one"), reader.readLine())
            assertEquals(BoundedLine.Line("two"), reader.readLine())
            assertEquals(BoundedLine.Line("three"), reader.readLine())
            assertEquals(BoundedLine.Eof, reader.readLine())
        }
    }

    @Test
    fun readBoundedTextAndErrorStreamEnforceStrictCaps() {
        val exact = readBoundedText(StringReader("12345"), maxChars = 5)
        assertFalse(exact.truncated)
        assertEquals("12345", exact.text)

        val over = readBoundedText(StringReader("123456"), maxChars = 5)
        assertTrue(over.truncated)
        assertEquals("", over.text)

        val giantError = ("a".repeat(AgentDispatcher.MAX_ERROR_CHARS - 20) + "😀" + "z".repeat(2048))
            .toByteArray(Charsets.UTF_8)
        val capped = readBoundedErrorStream(ByteArrayInputStream(giantError))
        assertTrue("错误体必须被截断在上限以内: ${capped.length}", capped.length <= AgentDispatcher.MAX_ERROR_CHARS)
        assertTrue("错误体截断后必须包含明确标记", capped.contains("truncated"))
        val hasLoneHighSurrogate = capped.indices.any { idx ->
            capped[idx].isHighSurrogate() && (idx + 1 >= capped.length || !capped[idx + 1].isLowSurrogate())
        }
        assertFalse("截断不得留下孤立高位代理", hasLoneHighSurrogate)
    }

    @Test
    fun appendFallbackLineNeverExceedsLimitEvenForGiantLine() {
        val sb = StringBuilder()
        val limit = AgentDispatcher.FALLBACK_RAW_LIMIT
        appendFallbackLine(sb, "short", limit)
        val giant = "g".repeat(limit + 50_000)
        appendFallbackLine(sb, giant, limit)
        assertEquals("单条巨行不得突破 FALLBACK_RAW_LIMIT", limit, sb.length)
        appendFallbackLine(sb, "ignored", limit)
        assertEquals(limit, sb.length)
    }

    @Test
    fun dispatcherAbortsOnGiantSingleLineNonStreamingAndGiantErrorStream() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        // 1. Giant single-line 200 non-streaming body
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-giant"
                streamMode = false
                requestRetries = 0
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            var finalState: AgentExecutionState? = null
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("big") { finalState = it }
            }
            server.accept().use { socket ->
                drainHttpRequest(socket)
                val out = socket.getOutputStream()
                val header = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n"
                out.write(header.toByteArray(Charsets.ISO_8859_1))
                val chunk = "x".repeat(64 * 1024).toByteArray(Charsets.UTF_8)
                runCatching {
                    repeat(70) {
                        out.write(chunk)
                        out.flush()
                    }
                }
            }
            job.await()
            assertNotNull("超长单行非流式响应必须报错中止", finalState?.errorMessage)
            assertTrue(finalState!!.errorMessage!!.contains("超过"))
        }

        // 2. Giant HTTP 500 errorStream is bounded with truncation marker
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-err"
                streamMode = false
                requestRetries = 0
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            var finalState: AgentExecutionState? = null
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("err") { finalState = it }
            }
            server.accept().use { socket ->
                drainHttpRequest(socket)
                val body = ("E".repeat(AgentDispatcher.MAX_ERROR_CHARS + 32 * 1024)).toByteArray(Charsets.UTF_8)
                val out = socket.getOutputStream()
                out.write(
                    ("HTTP/1.1 500 Internal Server Error\r\nContent-Type: text/plain\r\n" +
                        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                )
                out.write(body)
                out.flush()
            }
            job.await()
            val errMsg = finalState?.errorMessage.orEmpty()
            assertEquals("HTTP 500 超长 errorStream 不得挂起、OOM 或泄露巨量正文", "HTTP 500", errMsg)
            assertEquals(HarnessEventKind.TASK_FAILED, finalState?.terminalEvent?.kind)
        }

        // 3. Giant single-line SSE stream aborts cleanly
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-giant-sse"
                streamMode = true
                requestRetries = 0
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            var finalState: AgentExecutionState? = null
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("big-sse") { finalState = it }
            }
            server.accept().use { socket ->
                drainHttpRequest(socket)
                val out = socket.getOutputStream()
                val header = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\ndata: "
                out.write(header.toByteArray(Charsets.ISO_8859_1))
                val chunk = "s".repeat(64 * 1024).toByteArray(Charsets.UTF_8)
                runCatching {
                    repeat(70) {
                        out.write(chunk)
                        out.flush()
                    }
                }
            }
            job.await()
            assertNotNull("超长单行 SSE 响应必须报错中止", finalState?.errorMessage)
            assertTrue(finalState!!.errorMessage!!.contains("超过"))
            assertEquals(HarnessEventKind.TASK_FAILED, finalState?.terminalEvent?.kind)
        }
    }

    // ==================== K-09 & K-13: Protocol failure terminals & SSE deadline ====================

    @Test
    fun dispatcherTurnsAnthropicSseErrorAndGeminiSafetyBlockIntoTaskFailure() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val cases = listOf(
            Triple(
                ApiProtocol.ANTHROPIC_MESSAGES,
                true,
                "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n" +
                    """data: {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""" + "\n\n",
            ),
            Triple(
                ApiProtocol.OPENAI_RESPONSES,
                true,
                "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n" +
                    """data: {"type":"response.failed","response":{"error":{"code":"server_error","message":"Responses failed"}}}""" + "\n\n",
            ),
            Triple(
                ApiProtocol.GEMINI_NATIVE,
                true,
                "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n" +
                    """data: {"promptFeedback":{"blockReason":"SAFETY"}}""" + "\n\n",
            ),
        )
        for ((protocol, stream, rawResponse) in cases) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val book = ModelConfigBook(listOf(ModelConfig(id = "m-$protocol", protocol = protocol)))
                val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                    baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                    apiKey = "sk-test"
                    modelName = "m-$protocol"
                    modelConfigsJson = ModelConfigCodec.encode(book)
                    streamMode = stream
                    requestRetries = 0
                }
                val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
                var finalState: AgentExecutionState? = null
                val job = async(Dispatchers.IO) {
                    dispatcher.executeUserPrompt("hi") { finalState = it }
                }
                server.accept().use { socket ->
                    drainHttpRequest(socket)
                    socket.getOutputStream().write(rawResponse.toByteArray(Charsets.UTF_8))
                    socket.getOutputStream().flush()
                }
                job.await()
                assertNotNull("$protocol 非文本终态必须产生 errorMessage，不能空白成功", finalState?.errorMessage)
                assertEquals(
                    "$protocol 非文本终态必须记录 TASK_FAILED",
                    HarnessEventKind.TASK_FAILED,
                    finalState?.terminalEvent?.kind,
                )
            }
        }
    }

    @Test
    fun sseHeartbeatStreamAbortsOnceMainModelDeadlineExpires() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-hb"
                streamMode = true
                requestRetries = 0
                requestTimeoutSeconds = 40
                modelRunTimeoutSeconds = 30
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            var finalState: AgentExecutionState? = null
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("heartbeat") { finalState = it }
            }
            val sent = AtomicInteger(0)
            server.accept().use { socket ->
                drainHttpRequest(socket)
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                // First heartbeat arrives before deadline, then advance clock past 30s
                out.write(": heartbeat 1\n\n".toByteArray(Charsets.UTF_8))
                out.flush()
                sent.incrementAndGet()
                Thread.sleep(50)
                ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
                runCatching {
                    repeat(50) { i ->
                        out.write(": heartbeat ${i + 2}\n\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                        sent.incrementAndGet()
                        Thread.sleep(20)
                    }
                }
            }
            job.await()
            assertTrue("持续心跳流超过主模型 deadline 后必须立即中止", finalState?.errorMessage?.contains("时限") == true)
            assertEquals(HarnessEventKind.TASK_FAILED, finalState?.terminalEvent?.kind)
        }
    }

    @Test
    fun subAgentTreatsIncompleteProviderTerminalAsStructuredError() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-sub"
                streamMode = false
                requestRetries = 0
                securityMode = com.example.myapplication.agent.contract.SecurityMode.EXPERT
                toolApprovalPolicy = ToolApprovalPolicy.NEVER
                subAgentEnabled = true
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("delegate") {}
            }
            // 1. Main loop calls run_subagent
            server.accept().use { socket ->
                drainHttpRequest(socket)
                val body = """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"sub_1","type":"function","function":{"name":"run_subagent","arguments":"{\"task\":\"check\"}"}}]},"finish_reason":"tool_calls"}]}"""
                    .toByteArray(Charsets.UTF_8)
                socket.getOutputStream().apply {
                    write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                    write(body)
                    flush()
                }
            }
            // 2. Sub-agent receives finish_reason=incomplete with empty content
            server.accept().use { socket ->
                drainHttpRequest(socket)
                val body = """{"choices":[{"message":{"role":"assistant","content":""},"finish_reason":"incomplete"}]}"""
                    .toByteArray(Charsets.UTF_8)
                socket.getOutputStream().apply {
                    write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                    write(body)
                    flush()
                }
            }
            // 3. Main loop receives sub-agent error report and finishes
            server.accept().use { socket ->
                drainHttpRequest(socket)
                val body = """{"choices":[{"message":{"role":"assistant","content":"sub failed"},"finish_reason":"stop"}]}"""
                    .toByteArray(Charsets.UTF_8)
                socket.getOutputStream().apply {
                    write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                    write(body)
                    flush()
                }
            }
            job.await()
            val subReceipt = dispatcher.getConversationHistory().firstOrNull { it.role == AgentRole.TOOL && it.name == SubAgentPolicy.TOOL_NAME }
            assertNotNull("主循环必须收到子代理回执", subReceipt)
            val json = org.json.JSONObject(subReceipt!!.content!!)
            assertEquals("子代理 incomplete 终态不得作为空白成功返回", SubAgentReport.STATUS_ERROR, json.optString("status"))
            assertEquals(SubAgentReport.ERROR_REQUEST, json.optString("error_type"))
            assertTrue(subReceipt.toolError)
        }
    }

    // ==================== K-21: Streaming payload fingerprint & includeBody=false ====================

    @Test
    fun streamPayloadMetaMatchesModelCallBudgetFingerprintExactly() {
        val budget = ModelCallBudget(4, 3)
        val endpoint = "https://api.example.com/v1/chat/completions"
        val samples = listOf(
            "",
            "{\"msg\":\"hello\"}",
            "a".repeat(2047) + "😀" + "中文测试" + "z".repeat(3000),
            "lone-\uD83D-high-and-\uDE00-low",
        )
        for (payload in samples) {
            val meta = streamPayloadMeta(endpoint, payload)
            val expectedBytes = payload.toByteArray(Charsets.UTF_8)
            assertEquals("UTF-8 字节长度必须精确一致", expectedBytes.size.toLong(), meta.byteLength)
            assertArrayEquals(
                "SHA-256 指纹必须与 ModelCallBudget.fingerprint 字节级一致",
                budget.fingerprint(endpoint, expectedBytes),
                meta.fingerprint,
            )
        }
    }

    @Test
    fun buildProtocolRequestSpecWithoutBodyReusesEndpointAndHeaders() {
        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            baseUrl = "https://api.example.com/v1"
            apiKey = "sk-meta"
            modelName = "gpt-4o"
        }
        val history = listOf(ChatMessage(AgentRole.USER, "hello"))
        val full = buildProtocolRequestSpec(prefs, history, emptyList(), protocol = ApiProtocol.OPENAI_CHAT, includeBody = true)
        val metaOnly = buildProtocolRequestSpec(prefs, history, emptyList(), protocol = ApiProtocol.OPENAI_CHAT, includeBody = false)
        assertEquals(full.endpoint, metaOnly.endpoint)
        assertEquals(full.headers, metaOnly.headers)
        assertTrue(metaOnly.body.isEmpty())
    }

    private fun drainHttpRequest(socket: Socket) {
        socket.soTimeout = 5_000
        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        var contentLength = 0L
        while (true) {
            val line = input.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(':').trim().toLong()
            }
        }
        var remaining = contentLength
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped <= 0L) break
            remaining -= skipped
        }
    }
}
