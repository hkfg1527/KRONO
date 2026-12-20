package com.example.myapplication.agent.broker

import java.io.Closeable
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

/**
 * Test-only workspace for trusted in-process broker fixtures. This is an API-level boundary,
 * not a sandbox against arbitrary code with the app UID. No executable or credential is stored.
 */
internal class FixtureTaskWorkspace(root: Path) {
    private val root = root.toAbsolutePath().normalize().apply {
        Files.createDirectories(this)
        require(Files.isDirectory(this, NOFOLLOW_LINKS))
    }

    fun acquire(): Lease = locked {
        val dir = Files.createDirectory(root.resolve("task-${UUID.randomUUID()}"))
        try {
            val channel = FileChannel.open(dir.resolve(".live"), CREATE_NEW, WRITE, NOFOLLOW_LINKS)
            try {
                val lock = channel.lock()
                Lease(dir, channel) { lock.release() }
            } catch (e: Exception) {
                channel.close()
                throw e
            }
        } catch (e: Exception) {
            erase(dir)
            throw e
        }
    }

    fun clearStale() = locked {
        Files.newDirectoryStream(root, "task-*").use { children ->
            for (dir in children) {
                if (!managedName.matches(dir.fileName.toString()) ||
                    !Files.isDirectory(dir, NOFOLLOW_LINKS)) continue
                val marker = dir.resolve(".live")
                if (!Files.exists(marker, NOFOLLOW_LINKS)) {
                    erase(dir) // process died between mkdir and lease creation
                    continue
                }
                if (!Files.isRegularFile(marker, NOFOLLOW_LINKS)) continue
                val stale = FileChannel.open(marker, WRITE, NOFOLLOW_LINKS).use { channel ->
                    val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                    lock?.use { true } ?: false
                }
                // Hold the root lock while removing a recovered directory, but close the file
                // handle first so this also works on Windows.
                if (stale) erase(dir)
            }
        }
    }

    inner class Lease internal constructor(
        private val dir: Path,
        private val channel: FileChannel,
        private val unlock: () -> Unit,
    ) : Closeable {
        private var open = true

        @Synchronized fun writeArtifact(name: String, bytes: ByteArray) {
            require(bytes.size <= MaxBytes)
            Files.newOutputStream(resolve(name), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { it.write(bytes) }
        }

        @Synchronized fun readArtifact(name: String): ByteArray {
            val file = resolve(name)
            check(Files.isRegularFile(file, NOFOLLOW_LINKS))
            return Files.newInputStream(file, NOFOLLOW_LINKS).use { stream ->
                stream.readNBytes(MaxBytes + 1).also { check(it.size <= MaxBytes) }
            }
        }

        private fun resolve(name: String): Path {
            check(open) { "fixture lease closed" }
            require(artifactName.matches(name))
            return dir.resolve(name)
        }

        @Synchronized override fun close() = finish(remove = true)

        // The test simulates kernel release of the file lock after a killed worker. Production
        // never has an entry point allowing a task to leave behind a live workspace.
        @Synchronized fun simulateOwnerDeath() = finish(remove = false)

        private fun finish(remove: Boolean) {
            if (!open) return
            open = false
            locked {
                try { unlock() } finally { channel.close() }
                if (remove) erase(dir)
            }
        }
    }

    private fun <T> locked(action: () -> T): T = synchronized(processLock) {
        val file = root.resolve(".workspace-lock")
        FileChannel.open(file, java.nio.file.StandardOpenOption.CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use { action() }
        }
    }

    private fun erase(dir: Path) {
        Files.walk(dir).use { entries ->
            entries.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private companion object {
        const val MaxBytes = 64 * 1024
        val managedName = Regex("task-[0-9a-f-]{36}")
        val artifactName = Regex("[a-z][a-z0-9_-]{0,31}\\.json")
        val processLock = Any()
    }
}
