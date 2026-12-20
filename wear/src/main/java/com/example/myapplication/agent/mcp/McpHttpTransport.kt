package com.example.myapplication.agent.mcp

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** MCP 传输层失败：kind 是机器可判定的错误码，detail 是给人看的一句话。 */
class McpTransportException(
    val kind: String,
    val detail: String,
    val status: Int = -1
) : Exception(detail)

data class McpHttpResponse(
    val status: Int,
    val contentType: String?,
    val body: String,
    val sessionId: String?
)

/** 三档超时：连接、读、以及整次请求的整体预算。任一档到点都必须返回，绝不允许无限等。 */
data class McpTimeouts(
    val connectMs: Int = 3_000,
    val readMs: Int = 6_000,
    val requestMs: Long = 12_000
)

/**
 * MCP HTTP 传输。
 *
 * 使用已校验的 InetAddress 直接建立 Socket 连接，避免校验 DNS 后再由 URLConnection 二次解析。
 * HTTP 与 TLS 都保留配置的 Host 身份，TLS 握手校验证书主机名。重定向逐跳回到端点策略检查。
 */
class McpHttpTransport(
    private val timeouts: McpTimeouts = McpTimeouts(),
    private val addressResolver: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() }
) {

    /** 同一 client 会并发发请求，取消时需要关闭全部底层 socket。 */
    private val activeSockets = Collections.newSetFromMap(
        ConcurrentHashMap<Socket, Boolean>()
    )

    fun abort() {
        for (socket in activeSockets.toList()) {
            runCatching { socket.close() }
        }
        activeSockets.clear()
    }

    fun post(endpoint: McpEndpoint, body: String, headers: Map<String, String>): McpHttpResponse {
        var current = endpoint
        var redirects = 0
        val deadline = RequestDeadline(timeouts.requestMs)
        while (true) {
            val response = exchange(current, body, headers, deadline)
            if (response.status in REDIRECT_CODES) {
                when (val decision = McpEndpointPolicy.redirect(current, response.status, response.location)) {
                    is McpRedirect.Follow -> {
                        redirects += 1
                        if (redirects > McpEndpointPolicy.MAX_REDIRECTS) {
                            throw McpTransportException(
                                "redirect_limit",
                                "MCP 端点重定向超过 " + McpEndpointPolicy.MAX_REDIRECTS + " 次：" + endpoint.url,
                                response.status
                            )
                        }
                        current = decision.endpoint
                    }

                    is McpRedirect.Refuse -> throw McpTransportException("redirect_refused", decision.reason, response.status)
                }
                continue
            }
            if (response.status !in 200..299) {
                throw McpTransportException(
                    "http_" + response.status,
                    "MCP 服务端返回 HTTP " + response.status + snippetOf(response.body),
                    response.status
                )
            }
            return McpHttpResponse(
                status = response.status,
                contentType = response.contentType,
                body = response.body,
                sessionId = response.sessionId
            )
        }
    }

    /** Public pages never inherit MCP headers or its explicit localhost exception. No redirects. */
    internal fun readPublicPage(endpoint: McpEndpoint): McpHttpResponse {
        require(endpoint.scheme == "https" && endpoint.port == 443 && !endpoint.isLoopback)
        val response = exchange(endpoint, null, mapOf("Accept" to "text/html, text/plain, application/json"),
            RequestDeadline(timeouts.requestMs))
        return McpHttpResponse(response.status, response.contentType, response.body, null)
    }

    private fun exchange(endpoint: McpEndpoint, body: String?, headers: Map<String, String>, deadline: RequestDeadline): WireResponse {
        val host = endpoint.host.removePrefix("[").removeSuffix("]")
        val addresses = try {
            addressResolver(host)
        } catch (error: Exception) {
            throw McpTransportException("dns", "MCP 端点主机名无法解析：" + endpoint.host)
        }
        if (body == null && addresses.any { it.isLoopbackAddress }) {
            throw McpTransportException("private_network", "网页工具禁止访问回环地址")
        }
        val rejection = McpEndpointPolicy.resolvedAddressRejection(endpoint.host, addresses)
        if (rejection != null) {
            val kind = if (rejection.contains("内网")) "private_network" else "dns"
            throw McpTransportException(kind, rejection)
        }

        val rawSocket = connect(endpoint, addresses, deadline)
        var requestSocket: Socket = rawSocket
        try {
            if (endpoint.scheme == "https") {
                requestSocket = tlsSocket(rawSocket, endpoint, host, deadline)
            }
            requestSocket.soTimeout = deadline.socketTimeoutMillis(timeouts.readMs)
            val output = BufferedOutputStream(requestSocket.getOutputStream())
            writeRequest(output, endpoint, body, headers)
            output.flush()
            val input = DeadlineInputStream(requestSocket.getInputStream(), requestSocket, deadline)
            return readResponse(BufferedInputStream(input))
        } catch (error: SocketTimeoutException) {
            throw McpTransportException("timeout", "MCP 端点超时（" + endpoint.url + "）")
        } catch (error: SSLException) {
            throw McpTransportException("tls", "MCP TLS 校验或握手失败（" + endpoint.host + "）")
        } catch (error: McpTransportException) {
            throw error
        } catch (error: IOException) {
            throw McpTransportException(
                "connect",
                "MCP 端点不可达（" + endpoint.url + "）:" + (error.message ?: error.javaClass.simpleName)
            )
        } finally {
            activeSockets.remove(rawSocket)
            runCatching { requestSocket.close() }
            if (requestSocket !== rawSocket) runCatching { rawSocket.close() }
        }
    }

    private fun connect(endpoint: McpEndpoint, addresses: List<InetAddress>, deadline: RequestDeadline): Socket {
        var lastError: IOException? = null
        for (address in addresses) {
            val socket = Socket()
            activeSockets.add(socket)
            try {
                socket.connect(
                    InetSocketAddress(address, endpoint.port),
                    minOf(timeouts.connectMs.coerceAtLeast(1), deadline.remainingMillis())
                )
                socket.soTimeout = deadline.socketTimeoutMillis(timeouts.readMs)
                return socket
            } catch (error: IOException) {
                lastError = error
                activeSockets.remove(socket)
                runCatching { socket.close() }
                if (error is SocketTimeoutException && runCatching { deadline.remainingMillis() }.isFailure) break
            }
        }
        if (lastError is SocketTimeoutException) {
            throw McpTransportException("timeout", "MCP 端点连接超时（" + endpoint.url + "）")
        }
        throw McpTransportException(
            "connect",
            "MCP 端点不可达（" + endpoint.url + "）:" + (lastError?.message ?: "没有可连接的地址")
        )
    }

    private fun tlsSocket(rawSocket: Socket, endpoint: McpEndpoint, host: String, deadline: RequestDeadline): SSLSocket {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val sslSocket = factory.createSocket(rawSocket, host, endpoint.port, true) as SSLSocket
        try {
            val parameters = sslSocket.sslParameters
            parameters.endpointIdentificationAlgorithm = "HTTPS"
            if (!isIpLiteral(host)) parameters.serverNames = listOf(SNIHostName(host))
            sslSocket.sslParameters = parameters
            sslSocket.soTimeout = deadline.socketTimeoutMillis(timeouts.readMs)
            sslSocket.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, sslSocket.session)) {
                throw SSLPeerUnverifiedException("MCP 服务器证书主机名不匹配")
            }
            return sslSocket
        } catch (error: Exception) {
            runCatching { sslSocket.close() }
            throw error
        }
    }

    private fun writeRequest(
        output: BufferedOutputStream,
        endpoint: McpEndpoint,
        body: String?,
        suppliedHeaders: Map<String, String>
    ) {
        // The deadline is checked by the socket read path and around connection setup. Request bodies
        // are bounded by the small tool payloads, and socket write buffers remain non-blocking in normal use.
        val bytes = body.orEmpty().toByteArray(StandardCharsets.UTF_8)
        val requestTarget = (endpoint.path.ifEmpty { "/" }) + (endpoint.query?.let { "?" + it } ?: "")
        val method = if (body == null) "GET" else "POST"
        output.write(("$method " + requestTarget + " HTTP/1.1\r\n").toByteArray(StandardCharsets.ISO_8859_1))

        val outgoing = linkedMapOf<String, Pair<String, String>>()
        fun setHeader(name: String, value: String) {
            outgoing[name.lowercase()] = name to value
        }
        setHeader("Host", authorityForHeader(endpoint))
        if (body != null) setHeader("Content-Type", "application/json; charset=utf-8")
        setHeader("Accept", "application/json, text/event-stream")
        setHeader("User-Agent", USER_AGENT)
        for ((name, value) in suppliedHeaders) {
            if (name.equals("host", true) || name.equals("content-length", true) ||
                name.equals("connection", true) || name.equals("transfer-encoding", true)
            ) continue
            validateHeader(name, value)
            setHeader(name, value)
        }
        setHeader("Host", authorityForHeader(endpoint))
        setHeader("Connection", "close")
        setHeader("Content-Length", bytes.size.toString())

        for ((name, value) in outgoing.values) {
            output.write((name + ": " + value + "\r\n").toByteArray(StandardCharsets.ISO_8859_1))
        }
        output.write("\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.write(bytes)
    }

    private fun validateHeader(name: String, value: String) {
        if (name.isEmpty() || name.any { !isHeaderNameChar(it) }) {
            throw McpTransportException("bad_header", "MCP 请求包含无效的 HTTP 头名称")
        }
        if (value.any { it == '\r' || it == '\n' || it == '\u007f' || (it < ' ' && it != '\t') }) {
            throw McpTransportException("bad_header", "MCP 请求包含无效的 HTTP 头值")
        }
    }

    private fun isHeaderNameChar(char: Char): Boolean =
        char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' ||
            char in "!#$%&'*+-.^_`|~"

    private fun authorityForHeader(endpoint: McpEndpoint): String {
        val host = endpoint.host
        val displayHost = if (':' in host && !host.startsWith("[")) "[" + host + "]" else host
        return if (endpoint.isDefaultPort) displayHost else displayHost + ":" + endpoint.port
    }

    private fun isIpLiteral(host: String): Boolean =
        ':' in host || host.all { it in '0'..'9' || it == '.' }

    private fun readResponse(input: BufferedInputStream): WireResponse {
        val statusLine = readLine(input, MAX_HEADER_LINE_BYTES)
            ?: throw EOFException("MCP 服务端没有返回 HTTP 状态行")
        val statusParts = statusLine.split(' ', limit = 3)
        if (statusParts.size < 2 || !statusParts[0].startsWith("HTTP/")) {
            throw IOException("MCP 服务端返回无效 HTTP 状态行")
        }
        val status = statusParts[1].toIntOrNull()
            ?: throw IOException("MCP 服务端返回无效 HTTP 状态码")

        val headers = linkedMapOf<String, String>()
        var headerBytes = statusLine.length
        var headerCount = 0
        while (true) {
            val line = readLine(input, MAX_HEADER_LINE_BYTES)
                ?: throw EOFException("MCP HTTP 响应头意外结束")
            headerBytes += line.length + 2
            headerCount += 1
            if (headerBytes > MAX_HEADER_BYTES || headerCount > MAX_HEADER_COUNT) {
                throw IOException("MCP HTTP 响应头超过安全上限")
            }
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator <= 0) throw IOException("MCP 服务端返回无效 HTTP 响应头")
            val name = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            val old = headers[name]
            headers[name] = if (old == null) value else old + ", " + value
        }

        val bodyRead = if (status in 100..199 || status == 204 || status == 304) {
            BodyRead(ByteArray(0), false)
        } else {
            readBody(input, headers)
        }
        val text = String(bodyRead.bytes, charsetOf(headers["content-type"])) +
            if (bodyRead.truncated) "\n…[truncated]" else ""
        return WireResponse(
            status = status,
            contentType = headers["content-type"],
            body = text,
            sessionId = headers[SESSION_HEADER.lowercase()],
            location = headers["location"]
        )
    }

    private fun readBody(input: BufferedInputStream, headers: Map<String, String>): BodyRead {
        val transferEncoding = headers["transfer-encoding"]?.lowercase()
        if (transferEncoding != null && transferEncoding != "identity") {
            if (transferEncoding != "chunked") throw IOException("MCP 服务端使用不支持的 Transfer-Encoding")
            return readChunkedBody(input)
        }
        val lengthHeader = headers["content-length"]
        if (lengthHeader != null) {
            val length = lengthHeader.toLongOrNull() ?: throw IOException("MCP Content-Length 无效")
            if (length < 0) throw IOException("MCP Content-Length 小于零")
            val wanted = minOf(length, MAX_BODY_BYTES.toLong()).toInt()
            val bytes = readExactly(input, wanted)
            return BodyRead(bytes, length > MAX_BODY_BYTES)
        }
        return readUntilEof(input)
    }

    private fun readChunkedBody(input: BufferedInputStream): BodyRead {
        val output = ByteArrayOutputStream()
        while (true) {
            val line = readLine(input, MAX_HEADER_LINE_BYTES)
                ?: throw EOFException("MCP 分块响应缺少块长度")
            val lengthToken = line.substringBefore(';').trim()
            val length = lengthToken.toLongOrNull(16)
                ?: throw IOException("MCP 分块响应长度无效")
            if (length < 0) throw IOException("MCP 分块响应长度无效")
            if (length == 0L) {
                while (true) {
                    val trailer = readLine(input, MAX_HEADER_LINE_BYTES)
                        ?: throw EOFException("MCP 分块响应 trailer 未结束")
                    if (trailer.isEmpty()) break
                }
                return BodyRead(output.toByteArray(), false)
            }

            val available = MAX_BODY_BYTES - output.size()
            if (length > available.toLong()) {
                if (available > 0) output.write(readExactly(input, available))
                return BodyRead(output.toByteArray(), true)
            }
            output.write(readExactly(input, length.toInt()))
            if (readLine(input, 2) != "") throw IOException("MCP 分块响应缺少块结束符")
        }
    }

    private fun readExactly(input: BufferedInputStream, count: Int): ByteArray {
        val output = ByteArrayOutputStream(count.coerceAtMost(MAX_BODY_BYTES))
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var remaining = count
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read < 0) throw EOFException("MCP HTTP 响应体比声明长度短")
            output.write(buffer, 0, read)
            remaining -= read
        }
        return output.toByteArray()
    }

    private fun readUntilEof(input: BufferedInputStream): BodyRead {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var truncated = false
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            val available = MAX_BODY_BYTES - output.size()
            if (read > available) {
                if (available > 0) output.write(buffer, 0, available)
                truncated = true
                break
            }
            output.write(buffer, 0, read)
            if (output.size() == MAX_BODY_BYTES) {
                truncated = input.read() >= 0
                break
            }
        }
        return BodyRead(output.toByteArray(), truncated)
    }

    private fun readLine(input: BufferedInputStream, maxBytes: Int): String? {
        val output = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) {
                if (output.size() == 0) return null
                break
            }
            if (value == '\n'.code) break
            if (output.size() >= maxBytes) throw IOException("MCP HTTP 响应行超过安全上限")
            output.write(value)
        }
        val bytes = output.toByteArray()
        val length = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
        return String(bytes, 0, length, StandardCharsets.ISO_8859_1)
    }

    private fun charsetOf(contentType: String?): Charset {
        val raw = contentType ?: return Charsets.UTF_8
        for (part in raw.split(';')) {
            val trimmed = part.trim()
            if (!trimmed.startsWith("charset=", ignoreCase = true)) continue
            val name = trimmed.substringAfter('=').trim().trim('"')
            val charset = runCatching { Charset.forName(name) }.getOrNull()
            if (charset != null) return charset
        }
        return Charsets.UTF_8
    }

    private fun snippetOf(body: String): String {
        val trimmed = body.trim()
        return if (trimmed.isEmpty()) "" else "：" + trimmed.take(200)
    }

    private data class WireResponse(
        val status: Int,
        val contentType: String?,
        val body: String,
        val sessionId: String?,
        val location: String?
    )

    private data class BodyRead(val bytes: ByteArray, val truncated: Boolean)

    private inner class DeadlineInputStream(
        input: InputStream,
        private val socket: Socket,
        private val deadline: RequestDeadline
    ) : FilterInputStream(input) {
        private fun updateReadTimeout() {
            socket.soTimeout = deadline.socketTimeoutMillis(timeouts.readMs)
        }

        override fun read(): Int {
            updateReadTimeout()
            return super.read()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            updateReadTimeout()
            return super.read(buffer, offset, length)
        }
    }

    private class RequestDeadline(timeoutMs: Long) {
        private val endNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1))

        fun remainingMillis(): Int {
            val remainingNanos = endNanos - System.nanoTime()
            if (remainingNanos <= 0) throw SocketTimeoutException("MCP request budget expired")
            val roundedUpMs = (remainingNanos + 999_999L) / 1_000_000L
            return roundedUpMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
        }

        fun socketTimeoutMillis(readTimeoutMs: Int): Int =
            minOf(readTimeoutMs.coerceAtLeast(1), remainingMillis())
    }

    companion object {
        const val SESSION_HEADER = "Mcp-Session-Id"

        private const val USER_AGENT = "KRONO-MCP/1.0 (Android Wear OS)"
        private const val MAX_BODY_BYTES = 64 * 1024
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val MAX_HEADER_COUNT = 100
        private const val MAX_HEADER_LINE_BYTES = 8 * 1024
        private const val READ_CHUNK_BYTES = 8 * 1024
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
