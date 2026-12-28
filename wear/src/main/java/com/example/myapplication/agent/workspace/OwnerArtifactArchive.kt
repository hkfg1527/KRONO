package com.example.myapplication.agent.workspace

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException

/** Private, bounded, local owner archive. Nothing is retained until explicitly saved. */
internal class OwnerArtifactArchive(
    private val root: File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class Item(val id: String, val name: String, val bytes: Int, val mime: String, val createdAt: Long) {
        val expiresAt: Long get() = createdAt + MAX_AGE_MS
    }
    val capacity: Int get() = MAX_ITEMS
    internal class Entry(val item: Item, val data: ByteArray) : AutoCloseable {
        override fun close() = data.fill(0)
    }

    fun retain(name: String, bytes: ByteArray, publishWhileAuthorized: (() -> Unit) -> Boolean): Item {
        val mime = textMime(name, bytes) ?: throw IOException("Unsupported artifact type")
        return locked(create = true) {
            val timestamp = now()
            sweepExpired(timestamp)
            if (managedFiles().size >= MAX_ITEMS) throw IOException("Local artifact archive is full")
            val id = UUID.randomUUID().toString()
            val target = File(root, "$id.artifact")
            val pending = Files.createTempFile(root.toPath(), ".pending-artifact-", ".tmp")
            try {
                val meta = Item(id, name, bytes.size, mime, timestamp)
                FileOutputStream(pending.toFile()).use { stream ->
                    val out = DataOutputStream(stream)
                    out.writeInt(FORMAT)
                    out.writeLong(timestamp)
                    out.writeUTF(name)
                    out.writeInt(bytes.size)
                    out.write(digest(bytes))
                    out.write(bytes)
                    out.flush()
                    stream.fd.sync()
                }
                if (!publishWhileAuthorized { Files.move(pending, target.toPath(), ATOMIC_MOVE) })
                    throw CancellationException("Artifact lease changed before publication")
                meta
            } finally { Files.deleteIfExists(pending) }
        } ?: throw IOException("Unable to create the local artifact archive")
    }

    fun items(query: String = ""): List<Item> = locked(create = false) {
        val nowMs = now()
        managedFiles().mapNotNull { path ->
            runCatching {
                read(path)?.use { entry ->
                    entry.item.takeIf {
                        !expired(it.createdAt, nowMs) && (it.name.contains(query, ignoreCase = true) ||
                            entry.data.decodeToString().contains(query, ignoreCase = true))
                    }
                }
            }
                .getOrNull()
        }.sortedByDescending(Item::createdAt)
    }.orEmpty()

    fun open(id: String): Entry? = if (!idPattern.matches(id)) null else locked(create = false) {
        read(File(root, "$id.artifact"))?.let {
            if (expired(it.item.createdAt, now())) { it.close(); null } else it
        }
    }

    fun remove(expected: Item): Boolean {
        if (!idPattern.matches(expected.id)) return false
        return locked(create = false) {
            val file = File(root, "${expected.id}.artifact")
            read(file)?.use { it.item == expected } == true && Files.deleteIfExists(file.toPath())
        } ?: false
    }

    fun clearExpired(): Int = locked(create = false) { sweepExpired(now()) } ?: 0

    private fun sweepExpired(nowMs: Long): Int {
        var removed = 0
        for (path in managedFiles()) {
            val expired = runCatching { read(path)?.use { expired(it.item.createdAt, nowMs) } }.getOrNull()
            if (expired == true && Files.deleteIfExists(path.toPath())) removed++
        }
        // Crash debris can only be produced by this writer. All writers own the same lock.
        Files.newDirectoryStream(root.toPath(), ".pending-artifact-*.tmp").use { paths ->
            paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.forEach { Files.deleteIfExists(it) }
        }
        return removed
    }

    private fun managedFiles(): List<File> =
        Files.newDirectoryStream(root.toPath(), "*.artifact").use { stream ->
            stream.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) &&
                idPattern.matches(it.fileName.toString().removeSuffix(".artifact")) }
                .map { it.toFile() }.take(MAX_ITEMS + 1).toList()
        }

    private fun read(path: File): Entry? {
        if (!Files.isRegularFile(path.toPath(), NOFOLLOW_LINKS) ||
            path.length() !in 1..(MAX_BYTES + 256L)) return null
        return DataInputStream(path.inputStream().buffered()).use { input ->
            if (input.readInt() != FORMAT) return null
            val createdAt = input.readLong()
            val name = input.readUTF()
            val size = input.readInt()
            if (size !in 1..MAX_BYTES) return null
            val expected = ByteArray(32).also(input::readFully)
            val data = ByteArray(size)
            try {
                input.readFully(data)
                val mime = textMime(name, data)
                if (mime == null || input.read() != -1 || !MessageDigest.isEqual(expected, digest(data))) {
                    data.fill(0)
                    return null
                }
                Entry(Item(path.nameWithoutExtension, name, size, mime, createdAt), data)
            } catch (failure: IOException) {
                data.fill(0)
                throw failure
            }
        }
    }

    private fun <T> locked(create: Boolean, run: () -> T): T? = synchronized(processLock) {
        if (!Files.exists(root.toPath(), NOFOLLOW_LINKS)) {
            if (!create) return@synchronized null
            try { Files.createDirectory(root.toPath()) }
            catch (_: java.nio.file.FileAlreadyExistsException) { /* another host won creation */ }
        }
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) throw IOException("Invalid archive directory")
        FileChannel.open(File(root, ".lock").toPath(), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use { run() }
        }
    }

    private fun expired(created: Long, current: Long) =
        created < 0 || (current >= created && current - created >= MAX_AGE_MS)

    private companion object {
        const val FORMAT = 0x4b524131
        const val MAX_BYTES = 256 * 1024
        const val MAX_ITEMS = 8
        const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        val processLock = Any()
        val namePattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")
        val idPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        fun digest(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
        fun textMime(name: String, bytes: ByteArray): String? {
            if (!namePattern.matches(name) || bytes.size !in 1..MAX_BYTES || 0.toByte() in bytes) return null
            try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)) }
            catch (_: java.nio.charset.CharacterCodingException) { return null }
            return when (name.substringAfterLast('.', "").lowercase()) {
                "txt", "md" -> "text/plain"
                "csv" -> "text/csv"
                else -> null
            }
        }
    }
}
