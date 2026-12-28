package com.example.myapplication.agent.terminal

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Only a foreground, local UI gesture can opt into this path; never registered as an agent tool. */
internal object PtyTerminal {
    private val loaded by lazy { runCatching { System.loadLibrary("krono_pty") }.isSuccess }
    private val pool by lazy { PtyLeasePool(NativePty) }

    fun isAvailable(): Boolean = loaded

    /**
     * A local terminal surface keeps the lease for the lifetime of this block. Closing the
     * surface/cancelling its scope tears down its own terminal; there is no detached mode.
     */
    suspend fun <T : Any> withConfirmedTerminal(
        context: Context,
        confirmedByUser: Boolean,
        rows: Int,
        cols: Int,
        run: suspend (PtyLease) -> T,
    ): T? {
        if (!confirmedByUser || !loaded) return null
        return usingPtyLease(acquire = {
            val workspace = File(context.filesDir, "local-terminal")
            if (!Files.isDirectory(workspace.toPath(), NOFOLLOW_LINKS) && !workspace.mkdir()) null
            else pool.open(true, workspace.absolutePath, rows, cols)
        }, run = run)
    }
}

internal object NativePty : PtyBackend {
    private external fun ptyOpen(directory: String, rows: Int, cols: Int): Long
    private external fun ptyRead(id: Long, buffer: ByteArray, waitMs: Int): Int
    private external fun ptyWrite(id: Long, buffer: ByteArray, waitMs: Int): Int
    private external fun ptyResize(id: Long, rows: Int, cols: Int): Boolean
    private external fun ptyClose(id: Long)

    override fun open(directory: String, rows: Int, cols: Int): Long = ptyOpen(directory, rows, cols)
    override fun read(id: Long, buffer: ByteArray, waitMs: Int): Int = ptyRead(id, buffer, waitMs)
    override fun write(id: Long, buffer: ByteArray, waitMs: Int): Int = ptyWrite(id, buffer, waitMs)
    override fun resize(id: Long, rows: Int, cols: Int): Boolean = ptyResize(id, rows, cols)
    override fun close(id: Long) = ptyClose(id)
}
