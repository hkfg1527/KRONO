package com.example.myapplication.agent.remote

import fi.iki.elonen.NanoHTTPD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets

class ConsoleServerTest {

    private val token = "0123456789abcdef0123456789abcdef"

    private fun api(
        actions: (String) -> String = { "done" },
        tasks: ConsoleTaskPort? = null,
    ): ConsoleApi = ConsoleApi(
        settings = object : ConsoleSettingsPort {
            override fun snapshot(): Map<String, Any?> = linkedMapOf<String, Any?>("modelName" to "deepseek-chat")
            override fun write(key: String, value: Any): ConsoleWriteResult = ConsoleWriteResult.OK
        },
        capabilities = { emptyMap() },
        actions = actions,
        assets = { "<html>console</html>".toByteArray() },
        token = { token },
        serverPort = { -1 },
        uptime = { 0L },
        tasks = tasks,
    )

    /** 固定段内找空闲端口：避开系统临时端口段，避免与测试自身连接的 TIME_WAIT 端口相撞。 */
    private fun freePort(): Int {
        for (candidate in 18080..18120) {
            val socket = runCatching { ServerSocket().apply { bind(InetSocketAddress(candidate)) } }.getOrNull()
            if (socket != null) {
                socket.close()
                return candidate
            }
        }
        return 18990
    }

    private fun acceptsConnection(port: Int): Boolean = try {
        Socket().use { socket -> socket.connect(InetSocketAddress("127.0.0.1", port), 500) }
        true
    } catch (_: IOException) {
        false
    }

    @Test
    fun aChunkedBodyWithoutContentLengthIsRejectedBeforeItIsRead() {
        val port = freePort()
        val server = ConsoleServer(api(), preferredPort = port)
        server.start()
        val bound = server.port
        try {
            // 回归（0.0.0.113 审查，高）：没有 Content-Length 时 NanoHTTPD 会先把整段 body
            // 物化成字符串再交给我们，64K 闸门来不及生效 —— 而且这一步发生在 token 校验之前，
            // 局域网里任何未鉴权主机都能让手表把任意大的 body 读进内存。现在直接 411。
            //
            // 用裸 socket 发**只有头、没有 body** 的请求：这样能证明服务端没在等 body，
            // 而是看到 Transfer-Encoding 就立刻回绝。
            val statusLine = Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", bound), 2000)
                socket.soTimeout = 3000
                socket.getOutputStream().apply {
                    write(
                        ("POST /api/settings HTTP/1.1\r\n" +
                            "Host: 127.0.0.1\r\n" +
                            "Transfer-Encoding: chunked\r\n" +
                            "Content-Type: application/json\r\n\r\n").toByteArray()
                    )
                    flush()
                }
                socket.getInputStream().bufferedReader().readLine().orEmpty()
            }
            assertTrue("必须回 411，实际状态行：" + statusLine, statusLine.contains("411"))
        } finally {
            server.stop()
        }
    }

    private fun http(path: String, port: Int): Pair<Int, String> {
        val connection = URI("http://127.0.0.1:" + port + path).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        connection.requestMethod = "GET"
        return try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            code to (stream?.bufferedReader()?.use { it.readText() } ?: "")
        } finally {
            connection.disconnect()
        }
    }

    /** 发一笔纯文本 POST：body 逐字发出（不设 JSON Content-Type，模拟"正文就是个路径"那种请求）。 */
    private fun post(path: String, body: String, port: Int): Pair<Int, String> {
        val connection = URI("http://127.0.0.1:" + port + path).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "text/plain")
        return try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            code to (stream?.bufferedReader()?.use { it.readText() } ?: "")
        } finally {
            connection.disconnect()
        }
    }


    @Test
    fun servesJsonOverRealSocketAndReleasesPortOnStop() {
        val port = freePort()
        val server = ConsoleServer(api(), preferredPort = port)
        try {
            server.start()
            assertEquals(port, server.port)
            val authorized = http("/api/ping?t=" + token, port)
            assertEquals(200, authorized.first)
            assertTrue("unexpected body: " + authorized.second, authorized.second.contains("KRONO"))
            val denied = http("/api/ping", port)
            assertEquals(401, denied.first)
            assertTrue("unexpected body: " + denied.second, denied.second.contains("unauthorized"))
        } finally {
            server.stop()
        }
        assertEquals(-1, server.port)
        assertFalse(server.isRunning)
        assertFalse("stop 后端口不应再接受连接", acceptsConnection(port))
    }

    @Test
    fun fallsBackToNextPortWhenPreferredIsBusy() {
        ServerSocket(0).use { occupied ->
            val busy = occupied.localPort
            val server = ConsoleServer(api(), preferredPort = busy)
            try {
                server.start()
                val chosen = server.port
                assertTrue("chosen=" + chosen + " busy=" + busy, chosen != busy && chosen in (busy + 1)..(busy + 2))
                assertEquals(200, http("/api/ping?t=" + token, chosen).first)
            } finally {
                server.stop()
            }
        }
    }

    @Test
    fun startIsIdempotentAndKeepsOneListener() {
        val port = freePort()
        val server = ConsoleServer(api(), preferredPort = port)
        try {
            server.start()
            assertEquals(port, server.port)
            server.start()
            assertEquals(port, server.port)
            assertTrue(server.isRunning)
            assertEquals(200, http("/api/ping?t=" + token, port).first)
        } finally {
            server.stop()
        }
        assertEquals(-1, server.port)
    }

    @Test
    fun aPostBodyThatLooksLikeAPathIsNeverTouchedOnDisk() {
        // 回归：曾经把 NanoHTTPD 的 postData 当成"临时文件路径"读了一遍再删掉，
        // 而那个字段其实是**正文文本** —— 于是任何无令牌客户端只要 POST 一个存在的路径，
        // 就能让服务端把该文件读进内存并删除（未鉴权任意文件删除）。
        val victim = java.io.File.createTempFile("console-victim", ".txt")
        victim.writeText("不该被删除")
        val port = freePort()
        val server = ConsoleServer(api(), preferredPort = port)
        try {
            server.start()
            assertEquals(port, server.port)
            val (code, _) = post("/api/state", victim.absolutePath, port)
            assertEquals("无令牌 POST 必须是 401", 401, code)
            assertTrue("正文虽然是一个真实路径，服务端也不许碰它", victim.exists())
            assertEquals("不该被删除", victim.readText())
        } finally {
            server.stop()
            victim.delete()
        }
    }

    @Test
    fun stopDoesNotInterruptAHandlerThatIsAlreadyWriting() {
        // 回归：旧顺序是"先 shutdownNow 再关监听" —— 正在执行的 handler 被直接打断，
        // clear-memory 或一次 40 键批量写会停在一半，prefs 里"半套已写、半套没写"。
        // 现在的保证是：**handler 线程不被中断**（它跑完、写落盘）；
        // 至于响应能不能送到客户端，取决于 NanoHTTPD 关连接的时刻，这里不承诺。
        val port = freePort()
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val slow = api(actions = { name ->
            Thread.sleep(120)
            finished.set(true)
            "done:" + name
        })
        val server = ConsoleServer(slow, preferredPort = port)
        server.start()
        val worker = Thread { runCatching { post("/api/action/probe-privilege?t=" + token, "{}", port) } }
        worker.start()
        Thread.sleep(40)
        server.stop()
        worker.join(3000)
        // 给 handler 一点余量收尾（它可能还在写响应）
        val deadline = System.currentTimeMillis() + 2000
        while (!finished.get() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("stop() 不该打断已经开始的 handler；它必须跑到自己结束", finished.get())
    }

    @Test
    fun missingStaticFilesStillAnswerJson404() {
        val port = freePort()
        val server = ConsoleServer(api(), preferredPort = port)
        try {
            server.start()
            assertEquals(port, server.port)
            val response = http("/", port)
            assertEquals(200, response.first)
            assertTrue(response.second.contains("console"))
            val unknown = http("/nope", port)
            assertEquals(404, unknown.first)
            assertTrue(unknown.second.contains("not_found"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun sseStreamServesChunkedFirstFrameCapsAtFourAndReleasesOnStop() {
        val port = freePort()
        val taskPort = object : ConsoleTaskPort {
            @Volatile var status = "RUNNING"
            override fun list(): List<ConsoleTaskSummary> = listOf(
                ConsoleTaskSummary("s1", status, 1, 0, 1L, true)
            )
        }
        val server = ConsoleServer(api(tasks = taskPort), preferredPort = port)
        val sockets = ArrayList<Socket>()
        try {
            server.start()
            repeat(ConsoleServer.MAX_SSE_CLIENTS) {
                val socket = Socket().apply {
                    connect(InetSocketAddress("127.0.0.1", port), 2000)
                    soTimeout = 3000
                }
                sockets += socket
                socket.getOutputStream().apply {
                    write(
                        ("GET /api/tasks/stream HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:$port\r\n" +
                            "X-Console-Token: $token\r\n\r\n").toByteArray()
                    )
                    flush()
                }
                val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                val statusLine = reader.readLine().orEmpty()
                assertTrue("预期 200 OK，实际：$statusLine", statusLine.contains("200"))
                val headerLines = ArrayList<String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    headerLines += line.lowercase()
                }
                assertTrue("须含 text/event-stream：$headerLines", headerLines.any { it.contains("text/event-stream") })
                assertTrue("须含 chunked：$headerLines", headerLines.any { it.contains("transfer-encoding") && it.contains("chunked") })
                assertTrue("须含 X-Accel-Buffering: no：$headerLines", headerLines.any { it.contains("x-accel-buffering: no") })
                val chunkBuf = StringBuilder()
                repeat(4) {
                    val line = reader.readLine() ?: return@repeat
                    chunkBuf.append(line).append('\n')
                }
                val frame = chunkBuf.toString()
                assertTrue("首帧必须含 event: tasks：$frame", frame.contains("event: tasks"))
                assertTrue("首帧必须含任务 ID：$frame", frame.contains("\"id\":\"s1\""))
            }

            val overflow = http("/api/tasks/stream?t=" + token, port)
            assertEquals("超过 4 路 SSE 必须返回 429", 429, overflow.first)
            assertTrue(overflow.second.contains("too_many_streams"))

            val stopStart = System.currentTimeMillis()
            server.stop()
            val stopElapsed = System.currentTimeMillis() - stopStart
            assertTrue("stop() 不应被活跃 SSE 流阻塞，耗时 ${stopElapsed}ms", stopElapsed < 2000L)
            assertEquals(-1, server.port)
            assertFalse(server.isRunning)
        } finally {
            sockets.forEach { runCatching { it.close() } }
            server.stop()
        }
    }

    private class FakeSession(
        private val httpMethod: NanoHTTPD.Method,
        private val path: String,
        private val requestHeaders: MutableMap<String, String>,
        private val params: Map<String, List<String>> = emptyMap(),
        private val bodyProvider: () -> InputStream = { throw AssertionError("inputStream must not be accessed") },
        private val failOnParseBody: Boolean = true,
        private val clientIp: String = "10.0.0.7",
    ) : NanoHTTPD.IHTTPSession {
        override fun execute() = throw AssertionError("execute must not be called")
        override fun getCookies(): NanoHTTPD.CookieHandler = throw AssertionError("getCookies must not be called")
        override fun getHeaders(): MutableMap<String, String> = requestHeaders
        override fun getInputStream(): InputStream = bodyProvider()
        override fun getMethod(): NanoHTTPD.Method = httpMethod
        @Deprecated("Deprecated in Java")
        override fun getParms(): Map<String, String> = params.mapValues { it.value.firstOrNull().orEmpty() }
        override fun getParameters(): Map<String, List<String>> = params
        override fun getQueryParameterString(): String = ""
        override fun getUri(): String = path
        override fun parseBody(files: MutableMap<String, String>?) {
            if (failOnParseBody) throw AssertionError("parseBody must not be called")
        }
        override fun getRemoteIpAddress(): String = clientIp
        override fun getRemoteHostName(): String = clientIp
    }

    @Test
    fun unauthenticatedDraftImageWithTwoMiBContentLengthReturns401WithoutReadingBody() {
        val server = ConsoleServer(api(), preferredPort = freePort())
        val session = FakeSession(
            httpMethod = NanoHTTPD.Method.POST,
            path = "/api/chat/draft-image",
            requestHeaders = mutableMapOf(
                "content-length" to ConsoleApi.MAX_DRAFT_IMAGE_BODY_BYTES.toString(),
                "content-type" to "application/json",
            ),
        )
        val response = server.serve(session)
        assertEquals(401, response.status.requestStatus)
        val text = response.data.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        assertTrue("预期 unauthorized，实际：$text", text.contains("unauthorized"))
    }

    @Test
    fun unauthenticatedTwoMiBPostHeaderOnlyReturns401ImmediatelyOverSocket() {
        val port = freePort()
        val server = ConsoleServer(api(), preferredPort = port)
        server.start()
        val bound = server.port
        try {
            val statusLine = Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", bound), 2000)
                socket.soTimeout = 3000
                socket.getOutputStream().apply {
                    write(
                        ("POST /api/chat/draft-image HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:$bound\r\n" +
                            "Content-Length: ${ConsoleApi.MAX_DRAFT_IMAGE_BODY_BYTES}\r\n" +
                            "Content-Type: application/json\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
                    )
                    flush()
                }
                socket.getInputStream().bufferedReader(StandardCharsets.UTF_8).readLine().orEmpty()
            }
            assertTrue("未鉴权 2 MiB 请求必须在读取正文前立即返回 401，实际：$statusLine", statusLine.contains("401"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun authorizedDraftImageRejectsOversizedContentLengthWithoutReadingBody() {
        val server = ConsoleServer(api(), preferredPort = freePort())
        val session = FakeSession(
            httpMethod = NanoHTTPD.Method.POST,
            path = "/api/chat/draft-image",
            requestHeaders = mutableMapOf(
                "x-console-token" to token,
                "content-length" to (ConsoleApi.MAX_DRAFT_IMAGE_BODY_BYTES + 1).toString(),
                "content-type" to "application/json",
            ),
        )
        val response = server.serve(session)
        assertEquals(413, response.status.requestStatus)
        val text = response.data.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        assertTrue("预期 body_too_large，实际：$text", text.contains("body_too_large"))
    }

    @Test
    fun authorizedDraftImageReadsBoundedUtf8StreamWithoutCallingParseBody() {
        ConsoleChatInbox.clear()
        try {
            val payload = """{"images":["data:image/png;base64,AAAA"],"prompt":"你好世界"}"""
            val bytes = payload.toByteArray(StandardCharsets.UTF_8)
            val server = ConsoleServer(api(), preferredPort = freePort())
            val session = FakeSession(
                httpMethod = NanoHTTPD.Method.POST,
                path = "/api/chat/draft-image",
                requestHeaders = mutableMapOf(
                    "x-console-token" to token,
                    "content-length" to bytes.size.toString(),
                    "content-type" to "application/json",
                ),
                bodyProvider = { ByteArrayInputStream(bytes) },
            )
            val response = server.serve(session)
            assertEquals(200, response.status.requestStatus)
            val text = response.data.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            assertTrue("预期 ok:true，实际：$text", text.contains("\"ok\":true"))
            val packet = ConsoleChatInbox.consumeLatest()
            assertEquals("你好世界", packet?.prompt)
        } finally {
            ConsoleChatInbox.clear()
        }
    }

    @Test
    fun readBoundedBodyHandlesUtf8EmptyTruncatedAndOversizedInputs() {
        val utf8Bytes = "中文-payload".toByteArray(StandardCharsets.UTF_8)
        val ok = ConsoleServer.readBoundedBody(
            ByteArrayInputStream(utf8Bytes),
            utf8Bytes.size.toLong(),
            ConsoleApi.MAX_BODY_BYTES,
        )
        assertEquals("中文-payload", ok?.body)
        assertEquals(utf8Bytes.size, ok?.bodyBytes)

        val empty = ConsoleServer.readBoundedBody(
            ByteArrayInputStream(ByteArray(0)),
            0L,
            ConsoleApi.MAX_BODY_BYTES,
        )
        assertNull(empty?.body)
        assertEquals(0, empty?.bodyBytes)

        val truncated = ConsoleServer.readBoundedBody(
            ByteArrayInputStream(utf8Bytes.copyOf(3)),
            utf8Bytes.size.toLong(),
            ConsoleApi.MAX_BODY_BYTES,
        )
        assertNull(truncated)

        val oversized = ConsoleServer.readBoundedBody(
            object : InputStream() {
                override fun read(): Int = throw AssertionError("oversized body must not be read")
            },
            (ConsoleApi.MAX_BODY_BYTES + 1).toLong(),
            ConsoleApi.MAX_BODY_BYTES,
        )
        assertNull(oversized)
    }
}