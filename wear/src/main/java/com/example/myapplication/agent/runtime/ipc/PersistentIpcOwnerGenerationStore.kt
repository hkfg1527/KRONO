package com.example.myapplication.agent.runtime.ipc

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable owner-generation counter for the IPC receipt journal.
 *
 * The short-lived [RuntimeIpcGate] lease generation must not be persisted as a
 * journal owner.  The owner that already holds [RuntimeOwnerLock] may call
 * [current] to resume its generation, or [advance] exactly once when taking
 * over after the previous owner released the lock.  Runtime wiring is
 * responsible for ordering that call while it owns the lock; this class only
 * provides an atomic, checksummed storage primitive and never grants ownership.
 */
internal class PersistentIpcOwnerGenerationStore(private val file: File) {
    private val lockFile = File(file.parentFile ?: File("."), file.name + ".lock")
    private val tempFile = File(file.parentFile ?: File("."), file.name + ".tmp")

    /** Returns the persisted generation, or null on first boot. Corruption throws and fails closed. */
    fun current(): String? = withFileLock { readState()?.let(::generationFor) }

    /**
     * Advances the durable epoch and returns its new opaque generation token.
     * This must be called only by the process that already owns RuntimeOwnerLock.
     */
    fun advance(): String = withFileLock {
        val previous = readState()?.epoch ?: 0L
        if (previous == Long.MAX_VALUE) throw IOException("owner generation exhausted")
        val next = previous + 1L
        writeState(State(next))
        generationFor(State(next))
    }

    private data class State(val epoch: Long)

    private fun generationFor(state: State): String = "owner-${state.epoch}"

    private fun readState(): State? {
        if (!file.exists()) return null
        if (!file.isFile) throw IOException("owner generation path is not a regular file")
        if (file.length() > MAX_FILE_BYTES) throw IOException("owner generation file exceeds read limit")
        val bytes = Files.readAllBytes(file.toPath())
        if (bytes.size <= CHECKSUM_BYTES || bytes.size > MAX_FILE_BYTES) {
            throw IOException("owner generation checksum is missing")
        }
        val bodySize = bytes.size - CHECKSUM_BYTES
        val body = bytes.copyOfRange(0, bodySize)
        val storedChecksum = bytes.copyOfRange(bodySize, bytes.size)
        val actualChecksum = MessageDigest.getInstance("SHA-256").digest(body)
        if (!MessageDigest.isEqual(storedChecksum, actualChecksum)) {
            throw IOException("owner generation checksum mismatch")
        }
        val input = DataInputStream(ByteArrayInputStream(body))
        if (input.readUTF() != MAGIC || input.readInt() != VERSION) {
            throw IOException("unsupported owner generation file")
        }
        val epoch = input.readLong()
        val token = input.readUTF()
        if (epoch <= 0L || token != generationFor(State(epoch)) || input.available() != 0) {
            throw IOException("invalid owner generation state")
        }
        return State(epoch)
    }

    private fun writeState(state: State) {
        val body = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { output ->
                output.writeUTF(MAGIC)
                output.writeInt(VERSION)
                output.writeLong(state.epoch)
                output.writeUTF(generationFor(state))
            }
            buffer.toByteArray()
        }
        val checksum = MessageDigest.getInstance("SHA-256").digest(body)
        val bytes = ByteArray(body.size + checksum.size).also { output ->
            System.arraycopy(body, 0, output, 0, body.size)
            System.arraycopy(checksum, 0, output, body.size, checksum.size)
        }
        if (bytes.size > MAX_FILE_BYTES) throw IOException("owner generation file exceeds write limit")
        FileOutputStream(tempFile).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        try {
            Files.move(
                tempFile.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tempFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private inline fun <T> withFileLock(block: () -> T): T = synchronized(processLocks.computeIfAbsent(file.absoluteFile.path) { Any() }) {
        val parent = file.absoluteFile.parentFile ?: throw IOException("owner generation parent missing")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("owner generation parent missing")
        }
        RandomAccessFile(lockFile, "rw").use { handle ->
            handle.channel.lock().use { block() }
        }
    }

    private companion object {
        const val MAGIC = "krono-ipc-owner-generation"
        const val VERSION = 1
        const val CHECKSUM_BYTES = 32
        const val MAX_FILE_BYTES = 4 * 1024
        val processLocks = ConcurrentHashMap<String, Any>()
    }
}
