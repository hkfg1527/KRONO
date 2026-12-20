package com.example.myapplication.agent.workspace

import com.example.myapplication.agent.extensions.DirectorySync
import com.example.myapplication.agent.extensions.DirectorySyncPoint
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Blocking artifact I/O for one admitted, trusted task. Not an OS sandbox or a raw file handle. */
internal interface TaskWorkspaceLease : Closeable {
    @Throws(IOException::class) fun writeArtifact(name: String, bytes: ByteArray)
    @Throws(IOException::class) fun readArtifact(name: String): ByteArray
}

internal data class TaskWorkspaceLimits(
    val maxFileBytes: Int = 256 * 1024,
    val maxTotalBytes: Int = 1024 * 1024,
    val maxFiles: Int = 16,
    val maxActiveTasks: Int = 8,
    val minFreeBytes: Long = 8L * 1024 * 1024,
) {
    init {
        require(maxFileBytes in 1..1024 * 1024 && maxTotalBytes in maxFileBytes..8 * 1024 * 1024)
        require(maxFiles in 1..64 && maxActiveTasks in 1..16 && minFreeBytes in 0..1024L * 1024 * 1024)
    }
}

/**
 * A strict, app-private namespace. Only a live in-process lease can read its own flat, write-once
 * artifacts. No code here launches a process, creates a listener, resolves an untrusted path, or
 * persists a model/broker credential. Arbitrary code already running as the app UID is outside this
 * boundary; this is not a replacement for an OS sandbox or isolated process.
 */
class TaskWorkspaceStore internal constructor(
    privateRoot: File,
    private val limits: TaskWorkspaceLimits = TaskWorkspaceLimits(),
    private val freeBytes: (File) -> Long = File::getUsableSpace,
    private val directorySync: DirectorySync = DirectorySync.host,
    private val artifactWriteCheckpoint: (String, Int) -> Unit = { _, _ -> },
) {
    private val privateRoot = privateRoot.toPath().toAbsolutePath().normalize()
    private val root = this.privateRoot.resolve("task-workspaces-v1")

    /** Only the runtime's admitted trusted-task path may call this; ordinary chats need no lease. */
    @Throws(IOException::class)
    internal fun acquire(): TaskWorkspaceLease = locked {
        checkFree(minimumCreateBytes)
        cleanMetadataStaging()
        val signingKey = key(create = true) ?: error("workspace ownership key unavailable")
        recover(signingKey)
        if (records().count { authenticated(signingKey, it) } >= limits.maxActiveTasks) {
            throw IOException("Task workspace limit reached")
        }
        val id = UUID.randomUUID().toString()
        val record = record(id)
        val dir = directory(id)
        // The authenticated intent is durable before the directory is created. Even a killed
        // process that never creates .lease leaves a recognizable, recoverable workspace intent.
        commitMetadata(record, marker(signingKey, id))
        var channel: FileChannel? = null
        try {
            Files.createDirectory(dir)
            channel = FileChannel.open(dir.resolve(leaseName), CREATE_NEW, WRITE, NOFOLLOW_LINKS)
            val lease = channel.lock()
            syncRoot()
            val identity = dir.toRealPath()
            activeHere.add(identity)
            Lease(id, dir, identity, channel, lease)
        } catch (failure: Exception) {
            runCatching { channel?.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            runCatching {
                removeOwnedDirectory(dir)
                retireRecords(listOf(record))
            }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    /** Remove only authenticated records with no live kernel file lock. Returns directories removed. */
    @Throws(IOException::class)
    internal fun reapOrphans(): Int {
        if (!Files.exists(root, NOFOLLOW_LINKS)) return 0
        return locked {
            cleanMetadataStaging()
            key(create = false)?.let(::recover) ?: 0
        }
    }

    private data class Artifact(val bytes: Int, val sha256: ByteArray)

    private inner class Lease(
        private val id: String,
        private val directory: Path,
        private val identity: Path,
        private val channel: FileChannel,
        private val lease: FileLock,
    ) : TaskWorkspaceLease {
        private val artifacts = mutableMapOf<String, Artifact>()
        private var usedBytes = 0
        private var active = true

        @Synchronized override fun writeArtifact(name: String, bytes: ByteArray) {
            check(active) { "Workspace lease closed" }
            val child = artifactPath(directory, name)
            if (artifacts.size >= limits.maxFiles || bytes.size > limits.maxFileBytes ||
                bytes.size > limits.maxTotalBytes - usedBytes || name in artifacts
            ) throw IOException("Task workspace artifact limit reached")
            val sha256 = digest(bytes)
            locked {
                checkDirectory(directory)
                checkFree(bytes.size.toLong())
                writeNewSynced(child, bytes) { written -> artifactWriteCheckpoint(name, written) }
                try {
                    directorySync.sync(directory.toFile(), DirectorySyncPoint.RECOVERY)
                } catch (failure: IOException) {
                    runCatching { Files.deleteIfExists(child) }.exceptionOrNull()?.let(failure::addSuppressed)
                    throw failure
                }
            }
            artifacts[name] = Artifact(bytes.size, sha256)
            usedBytes += bytes.size
        }

        @Synchronized override fun readArtifact(name: String): ByteArray {
            check(active) { "Workspace lease closed" }
            val child = artifactPath(directory, name)
            val owned = artifacts[name] ?: throw IOException("Task workspace artifact unavailable")
            checkDirectory(directory)
            val data = readExact(child, owned.bytes) ?: throw IOException("Task workspace artifact changed")
            if (!MessageDigest.isEqual(owned.sha256, digest(data))) throw IOException("Task workspace artifact changed")
            return data
        }

        @Synchronized override fun close() {
            if (!active) return
            active = false
            artifacts.clear()
            try {
                locked {
                    // Close first under the root lock (Windows cannot delete a live file handle).
                    try { lease.release() } finally {
                        try { channel.close() } finally { activeHere.remove(identity) }
                    }
                    val path = record(id)
                    val signingKey = key(create = false)
                        ?: throw IOException("Task workspace ownership marker unavailable")
                    if (!authenticated(signingKey, path)) throw IOException("Task workspace ownership marker changed")
                    removeOwnedDirectory(directory)
                    retireRecords(listOf(path))
                }
            } finally {
                // If the store becomes inaccessible, still release the OS lease. Recovery can
                // clean its recorded orphan in a later process.
                synchronized(processLock) {
                    try { if (channel.isOpen) channel.close() } finally { activeHere.remove(identity) }
                }
            }
        }
    }

    private fun recover(signingKey: ByteArray): Int {
        var removed = 0
        val finished = ArrayList<Path>()
        for (path in records()) {
            val name = path.fileName.toString().removeSuffix(".record")
            if (!authenticated(signingKey, path)) continue
            val dir = directory(name)
            if (!Files.exists(dir, NOFOLLOW_LINKS)) {
                finished.add(path)
                continue
            }
            // Never follow a replaced directory or lock path. Keep evidence if ownership is
            // suspect, rather than treating an unexpected file/symlink as an inactive workspace.
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) continue
            // POSIX record locks are process-scoped. Opening then closing a second
            // descriptor for a lock we own can release it, even if Java rejects tryLock().
            if (dir.toRealPath() in activeHere) continue
            val lockPath = dir.resolve(leaseName)
            if (Files.exists(lockPath, NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(lockPath, NOFOLLOW_LINKS)) continue
                val idle = FileChannel.open(lockPath, WRITE, NOFOLLOW_LINKS).use { channel ->
                    val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                    if (lock == null) false else lock.use { true }
                }
                if (!idle) continue
            }
            removeOwnedDirectory(dir)
            finished.add(path)
            removed++
        }
        retireRecords(finished)
        return removed
    }

    private fun retireRecords(paths: List<Path>) {
        if (paths.isEmpty()) return
        // Never forget the only authenticated recovery reference until deletion of the
        // directory is durable. A failed barrier leaves a recoverable record.
        syncRoot()
        for (record in paths) Files.deleteIfExists(record)
        syncRoot()
    }

    private fun cleanMetadataStaging() {
        val stale = Files.newDirectoryStream(root, ".pending-*").use { paths ->
            val result = ArrayList<Path>()
            for (path in paths) {
                if (result.size >= maxRecordScan) throw IOException("Task workspace recovery scan limit reached")
                val id = path.fileName.toString().removePrefix(".pending-")
                if (idFormat.matches(id) && Files.isRegularFile(path, NOFOLLOW_LINKS)) result.add(path)
            }
            result
        }
        if (stale.isNotEmpty()) {
            for (path in stale) Files.deleteIfExists(path)
            syncRoot()
        }
    }

    private fun records(): List<Path> = Files.newDirectoryStream(root, "*.record").use { paths ->
        val result = ArrayList<Path>()
        for (path in paths) {
            if (result.size >= maxRecordScan) throw IOException("Task workspace recovery scan limit reached")
            result.add(path)
        }
        result
    }

    private fun authenticated(key: ByteArray, path: Path): Boolean {
        val name = path.fileName.toString().removeSuffix(".record")
        if (!idFormat.matches(name)) return false
        val recorded = readExact(path, keySize) ?: return false
        return MessageDigest.isEqual(recorded, marker(key, name))
    }

    private fun record(id: String) = root.resolve("$id.record")
    private fun directory(id: String) = root.resolve("task-$id")

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun marker(signingKey: ByteArray, id: String): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(signingKey, "HmacSHA256"))
            doFinal(("KRONO_WORKSPACE_V1\u0000$id").toByteArray(Charsets.US_ASCII))
        }

    private fun key(create: Boolean): ByteArray? {
        val path = root.resolve(".ownership-key")
        if (Files.exists(path, NOFOLLOW_LINKS)) {
            return readExact(path, keySize) ?: throw IOException("Task workspace ownership key invalid")
        }
        if (!create) return null
        val signingKey = ByteArray(keySize).also(SecureRandom()::nextBytes)
        commitMetadata(path, signingKey)
        return signingKey
    }

    private fun commitMetadata(target: Path, bytes: ByteArray) {
        val staging = root.resolve(".pending-${UUID.randomUUID()}")
        try {
            writeNewSynced(staging, bytes)
            Files.move(staging, target, ATOMIC_MOVE)
            syncRoot()
        } finally { Files.deleteIfExists(staging) }
    }

    private fun writeNewSynced(path: Path, bytes: ByteArray, checkpoint: (Int) -> Unit = {}) {
        val channel = FileChannel.open(path, CREATE_NEW, WRITE, NOFOLLOW_LINKS)
        try {
            channel.use { file ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) {
                    val end = buf.limit()
                    buf.limit(minOf(end, buf.position() + 64 * 1024))
                    if (file.write(buf) <= 0) throw IOException("Task workspace short write")
                    buf.limit(end)
                    checkpoint(buf.position())
                }
                file.force(true)
            }
        } catch (failure: IOException) {
            runCatching { Files.deleteIfExists(path) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun readExact(path: Path, bytes: Int): ByteArray? {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        return FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            if (channel.size() != bytes.toLong()) return@use null
            val data = ByteArray(bytes)
            val target = ByteBuffer.wrap(data)
            while (target.hasRemaining()) {
                if (channel.read(target) <= 0) return@use null
            }
            if (channel.read(ByteBuffer.allocate(1)) != -1) return@use null
            data
        }
    }

    private fun artifactPath(directory: Path, name: String): Path {
        require(artifactFormat.matches(name) && name.substringBefore('.') !in windowsReserved)
        return directory.resolve(name)
    }

    private fun checkFree(additional: Long) {
        if (freeBytes(root.toFile()) < limits.minFreeBytes + additional) {
            throw IOException("Not enough free storage for task workspace")
        }
    }

    private fun syncRoot() = directorySync.sync(root.toFile(), DirectorySyncPoint.RECOVERY)

    private fun checkDirectory(path: Path) {
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw IOException("Task workspace path unavailable")
    }

    private fun removeOwnedDirectory(path: Path) {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return
        checkDirectory(path)
        // Supported workspaces are flat, so recovery never traverses nested folders.
        // Validate the entire bounded listing before deleting anything.
        val leaves = Files.newDirectoryStream(path).use { entries ->
            val result = ArrayList<Path>()
            for (entry in entries) {
                if (result.size >= maxCleanupLeaves || Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                    throw IOException("Task workspace layout invalid")
                }
                result.add(entry)
            }
            result
        }
        for (leaf in leaves) Files.deleteIfExists(leaf) // deleting a link never deletes its target
        Files.delete(path)
    }

    private fun <T> locked(operation: () -> T): T = synchronized(processLock) {
        checkDirectory(privateRoot)
        if (!Files.exists(root, NOFOLLOW_LINKS)) {
            try { Files.createDirectory(root) } catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        checkDirectory(root)
        FileChannel.open(root.resolve(".workspace-lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { file ->
            file.lock().use { operation() }
        }
    }

    private companion object {
        const val keySize = 32
        const val minimumCreateBytes = 16L * 1024
        const val maxRecordScan = 256
        const val maxCleanupLeaves = 65 // 64 artifacts plus the lease file
        const val leaseName = ".lease"
        val artifactFormat = Regex("[a-z][a-z0-9_-]{0,47}(\\.[a-z0-9]{1,12})?")
        val idFormat = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val windowsReserved = setOf("con", "prn", "aux", "nul") + (1..9).flatMap { listOf("com$it", "lpt$it") }
        val processLock = Any()
        val activeHere = mutableSetOf<Path>() // guarded by processLock
    }
}
