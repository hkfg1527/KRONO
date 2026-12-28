package com.example.myapplication.agent.broker

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

internal class BrokerHttpRequest(val bearer: String, val body: String) {
    companion object {
        const val PATH = "/runtime/v1/chat/completions"
        private const val MAX_LINE = 1024
        private const val MAX_HEADERS = 16
        private val HEADER_NAME = Regex("[a-zA-Z0-9_-]{1,64}")

        /** Small, one-shot HTTP/1.1 text endpoint; no chunking, connection reuse or browser origins. */
        fun read(
            input: InputStream, port: Int, accepts: (String) -> Boolean = { true }
        ): BrokerHttpRequest? {
            if (line(input) != "POST " + PATH + " HTTP/1.1") return null
            val headers = mutableMapOf<String, String>()
            var terminated = false
            repeat(MAX_HEADERS + 1) {
                if (!terminated) {
                    val line = line(input) ?: return null
                    if (line.isEmpty()) {
                        terminated = true
                    } else {
                        val separator = line.indexOf(':')
                        if (separator < 1 || headers.size == MAX_HEADERS) return null
                        val name = line.substring(0, separator)
                        if (!HEADER_NAME.matches(name) ||
                            headers.put(name.lowercase(java.util.Locale.ROOT), line.substring(separator + 1).trim()) != null
                        ) return null
                    }
                }
            }
            if (!terminated || headers["host"] != "127.0.0.1:" + port ||
                headers.keys.any { it in setOf("origin", "transfer-encoding", "upgrade", "expect") }
            ) return null
            val auth = headers["authorization"] ?: return null
            if (!auth.startsWith("Bearer ")) return null
            val token = auth.removePrefix("Bearer ")
            if (!accepts(token)) return null
            val size = headers["content-length"]?.takeIf { it.matches(Regex("[0-9]{1,6}")) }
                ?.toIntOrNull() ?: return null
            if (size !in 2..TaskModelAccess.MAX_BODY_BYTES) return null
            val bytes = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val read = input.read(bytes, offset, size - offset)
                if (read <= 0) return null
                offset += read
            }
            val body = runCatching {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString()
            }.getOrNull() ?: return null
            return BrokerHttpRequest(token, body)
        }

        private fun line(input: InputStream): String? {
            val s = StringBuilder()
            while (s.length <= MAX_LINE) {
                val c = input.read()
                if (c == 13) return if (input.read() == 10) s.toString() else null
                if (c !in 32..126) return null
                s.append(c.toChar())
            }
            return null
        }
    }
}

/** Private listener, separate from the LAN console, with bounded per-lease resources. */
internal class LoopbackModelServer(private val api: TaskModelAccess) : Closeable {
    private val listener = ServerSocket()
    private val closed = AtomicBoolean(false)
    @Volatile private var acceptThread: Thread? = null
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val executor = ThreadPoolExecutor(0, 2, 10L, TimeUnit.SECONDS, SynchronousQueue()) { task ->
        Thread(task, "krono-model-request").apply { isDaemon = true }
    }
    val endpoint: String get() = "http://127.0.0.1:" + listener.localPort + BrokerHttpRequest.PATH

    fun start() {
        try {
            listener.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 2)
            Thread(::accept, "krono-model-loopback").apply {
                isDaemon = true
                acceptThread = this
                start()
            }
        } catch (e: Exception) {
            close()
            throw ModelAccessFailure("listener_unavailable", 503)
        }
    }

    private fun accept() {
        while (!closed.get()) {
            val client = try { listener.accept() } catch (_: Exception) { return }
            if (!client.inetAddress.isLoopbackAddress || closed.get()) {
                runCatching { client.close() }
                continue
            }
            clients.add(client)
            if (closed.get()) {
                release(client)
                continue
            }
            try {
                executor.execute {
                    try { serve(client) } catch (_: Exception) {
                        // Generic disconnect. Never log caller bytes, credentials or provider errors.
                    } finally { release(client) }
                }
            } catch (_: RejectedExecutionException) {
                release(client)
            }
        }
    }

    private fun serve(client: Socket) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        val stream = client.getInputStream()
        val input = BufferedInputStream(object : InputStream() {
            private fun applyRemaining() {
                val remaining = end - System.nanoTime()
                if (remaining <= 0L) throw java.net.SocketTimeoutException()
                client.soTimeout = TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L).toInt()
            }

            override fun read(): Int { applyRemaining(); return stream.read() }
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                applyRemaining()
                return stream.read(bytes, offset, count)
            }
        })
        val request = BrokerHttpRequest.read(input, listener.localPort, api::matchesBearer)
        val reply = if (request != null) waitForConnectedReply(client, stream, input, request)
            else BrokerReply(400, """{"error":{"code":"invalid_request"}}""")
        val bytes = reply.json.toByteArray(Charsets.UTF_8)
        val headers = ("HTTP/1.1 " + reply.status + " KRONO\r\nContent-Type: application/json; charset=utf-8\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\nContent-Length: " + bytes.size + "\r\n\r\n")
        client.getOutputStream().also {
            it.write(headers.toByteArray(Charsets.US_ASCII))
            it.write(bytes)
            it.flush()
        }
    }

    /** The one-shot fixture has no streaming output or pipelining. If the
     * client disappears while waiting, cancel the upstream request instead of
     * retaining it until its deadline. The short polling wait exists only
     * while a validated invocation is outstanding; no idle network polling. */
    private fun waitForConnectedReply(client: Socket, stream: InputStream,
        bufferedInput: BufferedInputStream, request: BrokerHttpRequest): BrokerReply = runBlocking {
        val upstream = async { api.respond(request.bearer, request.body) }
        val disconnect = launch(Dispatchers.IO) {
            client.soTimeout = 100
            while (true) {
                currentCoroutineContext().ensureActive()
                if (bufferedInput.available() > 0) {
                    upstream.cancel()
                    break
                }
                try {
                    stream.read() // EOF or extra body bytes both end this one-shot exchange
                    upstream.cancel()
                    break
                } catch (_: java.net.SocketTimeoutException) {
                    // No traffic while the client waits for its one permitted reply.
                } catch (_: java.io.IOException) {
                    upstream.cancel()
                    break
                }
            }
        }
        try { upstream.await() } finally { disconnect.cancelAndJoin() }
    }

    private fun release(client: Socket) {
        clients.remove(client)
        runCatching { client.close() }
    }

    internal fun stopAccepting() { runCatching { listener.close() } }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            stopAccepting()
            // Concurrent set size can change before Kotlin's one-element
            // toList fast path calls next(). Use the weakly consistent iterator.
            val iterator = clients.iterator()
            while (iterator.hasNext()) release(iterator.next())
            executor.shutdownNow()
        }
        // On hosts where closing an accepting socket defers descriptor close,
        // wait for accept to unwind before returning the port to the caller.
        val accepting = acceptThread
        if (accepting != null && accepting !== Thread.currentThread()) {
            try { accepting.join(1_000L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }
}
