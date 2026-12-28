package com.example.myapplication.agent.runtime.ipc

import java.io.File
import java.io.RandomAccessFile

/** File ownership survives UI lifetimes and is released by the OS if an owner dies. */
internal class RuntimeOwnerLock private constructor(private val handle: RandomAccessFile) : AutoCloseable {
    override fun close() = handle.close()
    fun finishThenRelease(finish: () -> Unit) {
        try { finish() } finally { close() }
    }

    companion object {
        fun acquire(folder: File): RuntimeOwnerLock? {
            val handle = RandomAccessFile(File(folder, "task-owner.lock"), "rw")
            return try {
                if (handle.channel.tryLock() == null) {
                    handle.close()
                    null
                } else RuntimeOwnerLock(handle)
            } catch (_: java.nio.channels.OverlappingFileLockException) {
                handle.close()
                null
            } catch (e: Exception) {
                handle.close()
                throw e
            }
        }
    }
}
