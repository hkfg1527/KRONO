package com.example.myapplication.agent.extensions

import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/** Only a confirmed APK-bundled release may open an HTTPS connection. Never accepts a free-form URL. */
internal class TrustedExtensionDownloader(
    private val installer: ExtensionInstaller,
    private val connect: (URI) -> HttpsURLConnection = {
        it.toURL().openConnection(Proxy.NO_PROXY) as HttpsURLConnection
    },
) {
    suspend fun download(release: TrustedExtensionRelease): InstallResult {
        if (installer.trustedRelease(release.kind) != release) return InstallResult.UNAVAILABLE
        return withTimeoutOrNull(DeadlineMs) {
            val context = currentCoroutineContext()
            val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DeadlineMs)
            fun checkpoint() {
                context.ensureActive()
                if (Thread.currentThread().isInterrupted || System.nanoTime() - end >= 0) {
                    throw IOException("Extension transfer expired")
                }
            }
            val connection = try { connect(release.source) }
            catch (_: IOException) { return@withTimeoutOrNull InstallResult.IO_ERROR }
            try {
                coroutineScope {
                    // A blocked read has both a short socket timeout and an overall disconnect deadline.
                    val watchdog = launch(Dispatchers.Default) {
                        delay(DeadlineMs)
                        runCatching { connection.disconnect() }
                    }
                    try {
                        runInterruptible(Dispatchers.IO) {
                            checkpoint()
                            connection.instanceFollowRedirects = false
                            connection.useCaches = false
                            connection.connectTimeout = 8_000
                            connection.readTimeout = 8_000
                            connection.requestMethod = "GET"
                            connection.setRequestProperty("Accept-Encoding", "identity")
                            if (connection.responseCode != 200) return@runInterruptible InstallResult.IO_ERROR
                            val encoding = connection.contentEncoding
                            if (encoding != null && !encoding.equals("identity", ignoreCase = true))
                                return@runInterruptible InstallResult.INVALID
                            val length = connection.contentLengthLong
                            if (length != -1L && length != release.bytes) return@runInterruptible InstallResult.INVALID
                            connection.inputStream.use { installer.importRelease(release, it, ::checkpoint) }
                        }
                    } finally { watchdog.cancel() }
                }
            } catch (_: IOException) {
                InstallResult.IO_ERROR
            } catch (_: SecurityException) {
                InstallResult.IO_ERROR
            } finally {
                runCatching { connection.disconnect() }
            }
        } ?: InstallResult.IO_ERROR
    }

    private companion object { const val DeadlineMs = 45_000L }
}
