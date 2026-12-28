package com.example.myapplication.agent.terminal

import java.io.Closeable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal interface PtyBackend {
    fun open(directory: String, rows: Int, cols: Int): Long
    fun read(id: Long, buffer: ByteArray, waitMs: Int): Int
    fun write(id: Long, buffer: ByteArray, waitMs: Int): Int
    fun resize(id: Long, rows: Int, cols: Int): Boolean
    fun close(id: Long)
}

/** Bounded file-descriptor ownership. Closing invalidates the handle before native teardown. */
internal class PtyLeasePool(private val backend: PtyBackend, private val capacity: Int = 2) {
    private var inUse = 0

    fun open(confirmedByUser: Boolean, directory: String, rows: Int, cols: Int): PtyLease? {
        if (!confirmedByUser || !dimensionsAllowed(rows, cols)) return null
        synchronized(this) {
            if (inUse >= capacity) return null
            inUse++
        }
        val id = try {
            backend.open(directory, rows, cols)
        } catch (_: LinkageError) {
            release()
            return null
        } catch (e: Exception) {
            release()
            throw e
        }
        if (id == 0L) {
            release()
            return null
        }
        return PtyLease(backend, id, ::release).also { it.limitLifetime() }
    }

    @Synchronized private fun release() { inUse-- }
}

internal suspend fun <T : Any> usingPtyLease(
    worker: CoroutineDispatcher = Dispatchers.IO,
    acquire: () -> PtyLease?,
    run: suspend (PtyLease) -> T,
): T? = withContext(worker) {
    // Changing only Job during acquisition keeps the dispatcher fixed. A promptly
    // cancelled caller cannot lose the newly created lease before the finally block.
    val lease = withContext(NonCancellable) { acquire() } ?: return@withContext null
    try {
        currentCoroutineContext().ensureActive()
        run(lease)
    } finally {
        withContext(NonCancellable) { lease.close() }
    }
}

internal class PtyLease(
    private val backend: PtyBackend,
    private var id: Long,
    private val release: () -> Unit,
) : Closeable {
    private var expiry: ScheduledFuture<*>? = null

    @Synchronized internal fun limitLifetime() {
        expiry = Lifetime.scheduler.schedule({ close() }, 5, TimeUnit.MINUTES)
    }

    /** A scope cancellation is checked both before I/O and after the bounded native wait. */
    suspend fun readFrame(maxBytes: Int = MaxChunk, waitMs: Int = 200): ByteArray? =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            readChunk(maxBytes, waitMs).also { currentCoroutineContext().ensureActive() }
        }

    suspend fun writeFrame(input: ByteArray, waitMs: Int = 200): Int =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            writeChunk(input, waitMs).also { currentCoroutineContext().ensureActive() }
        }

    /** Empty chunk = no data yet. Null = no more output. Use from a worker, not UI. */
    @Synchronized
    internal fun readChunk(maxBytes: Int = MaxChunk, waitMs: Int = 200): ByteArray? {
        if (id == 0L) return null
        val input = ByteArray(maxBytes.coerceIn(1, MaxChunk))
        val read = backend.read(id, input, waitMs.coerceIn(0, MaxWaitMs))
        if (read !in 0..input.size) {
            close()
            return null
        }
        return if (read == input.size) input else input.copyOf(read)
    }

    /** Returns count accepted (possibly short), 0 if paused, -1 if closed. Never queues writes. */
    @Synchronized
    internal fun writeChunk(input: ByteArray, waitMs: Int = 200): Int {
        require(input.size <= MaxChunk)
        if (id == 0L) return -1
        if (input.isEmpty()) return 0
        val written = backend.write(id, input, waitMs.coerceIn(0, MaxWaitMs))
        if (written !in 0..input.size) {
            close()
            return -1
        }
        return written
    }

    @Synchronized
    fun resize(rows: Int, cols: Int): Boolean =
        id != 0L && dimensionsAllowed(rows, cols) && backend.resize(id, rows, cols)

    @Synchronized
    override fun close() {
        val active = id
        if (active == 0L) return
        id = 0L
        expiry?.cancel(false)
        expiry = null
        try { backend.close(active) } finally { release() }
    }

    private object Lifetime {
        val scheduler = ScheduledThreadPoolExecutor(1) { run -> Thread(run, "krono-pty-lease").apply {
            isDaemon = true
        } }.apply {
            removeOnCancelPolicy = true
            setKeepAliveTime(10, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    }
}

private fun dimensionsAllowed(rows: Int, cols: Int): Boolean = rows in 8..160 && cols in 16..320
private const val MaxChunk = 4096
private const val MaxWaitMs = 250
