package com.example.myapplication.agent.workspace

import com.example.myapplication.agent.extensions.DirectorySync
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskWorkspaceStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun opaqueLeasesKeepArtifactsOwnedAndRejectTraversalAndOverwrite() {
        val store = store()
        store.acquire().use { a ->
            store.acquire().use { b ->
                a.writeArtifact("item.json", byteArrayOf(1))
                b.writeArtifact("item.json", byteArrayOf(2))
                assertArrayEquals(byteArrayOf(1), a.readArtifact("item.json"))
                assertArrayEquals(byteArrayOf(2), b.readArtifact("item.json"))
                for (name in listOf("../item.json", "a/b", "a\\b", "/item.json", ".lease", "a:stream", "CON.txt")) {
                    assertThrows(IllegalArgumentException::class.java) { a.readArtifact(name) }
                }
                assertThrows(IOException::class.java) { a.writeArtifact("item.json", byteArrayOf(3)) }
                assertEquals(0, store.reapOrphans())
            }
            assertArrayEquals(byteArrayOf(1), a.readArtifact("item.json"))
        }
        assertTrue(taskDirs().isEmpty())
    }

    @Test fun limitsFailBeforeNewArtifactsAndClosedLeasesCannotReturnData() {
        var free = 30_000L
        val layout = TaskWorkspaceStore(temporary.root, TaskWorkspaceLimits(4, 7, 2, 2, 1_000), freeBytes = { free })
        val lease = layout.acquire()
        try {
            assertThrows(IOException::class.java) { lease.writeArtifact("oversized", ByteArray(5)) }
            lease.writeArtifact("a", ByteArray(4))
            assertThrows(IOException::class.java) { lease.writeArtifact("over-total", ByteArray(4)) }
            free = 1_002L
            assertThrows(IOException::class.java) { lease.writeArtifact("no-space", ByteArray(3)) }
            assertThrows(IOException::class.java) { layout.acquire() }
            free = 30_000L
            lease.writeArtifact("b", ByteArray(3))
            assertThrows(IOException::class.java) { lease.writeArtifact("over-file-count", byteArrayOf()) }
            assertArrayEquals(ByteArray(3), lease.readArtifact("b"))
        } finally {
            lease.close()
        }
        assertThrows(IllegalStateException::class.java) { lease.readArtifact("a") }
        assertTrue(taskDirs().isEmpty())
    }

    @Test fun parallelStoresCoordinateLimitsAndDoNotReapLiveLeases() {
        val limits = TaskWorkspaceLimits(maxActiveTasks = 2)
        val hold = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(6)
        val leases = java.util.concurrent.ConcurrentLinkedQueue<TaskWorkspaceLease>()
        try {
            val attempt = (1..6).map {
                pool.submit<Boolean> {
                    hold.await(5, TimeUnit.SECONDS)
                    try {
                        leases.add(TaskWorkspaceStore(temporary.root, limits).acquire())
                        true
                    } catch (_: IOException) { false }
                }
            }
            hold.countDown()
            assertEquals(2, attempt.count { it.get(5, TimeUnit.SECONDS) })
            assertEquals(0, store().reapOrphans())
            assertEquals(2, taskDirs().size)
        } finally {
            leases.forEach(TaskWorkspaceLease::close)
            pool.shutdownNow()
        }
        assertTrue(taskDirs().isEmpty())
    }

    @Test fun authenticatedRecordCanRecoverIncompleteDirectoryButNeverAnUnmarkedOne() {
        val layout = store()
        layout.acquire().close() // initialize store
        val unknownId = UUID.randomUUID()
        val unknown = Files.createDirectory(namespace().resolve("task-$unknownId"))
        Files.writeString(unknown.resolve("keep"), "unrelated")
        Files.writeString(namespace().resolve("$unknownId.record"), "not a valid marker")
        // Run the real production code in another JVM, release its OS lock via process death.
        withCrashedWorker { _, ready ->
            assertTrue(Files.isRegularFile(ready))
            assertEquals(1, taskDirs().count { it != unknown })
        }
        val orphan = taskDirs().single { it != unknown }
        // Models a crash after authenticating the record and before publishing the live marker.
        Files.delete(orphan.resolve(".lease"))
        Files.delete(orphan.resolve("fixture.json"))
        assertEquals(1, layout.reapOrphans())
        assertTrue(Files.isDirectory(unknown))
        assertEquals("unrelated", Files.readString(unknown.resolve("keep")))
        assertTrue(Files.isRegularFile(namespace().resolve("$unknownId.record")))
    }

    @Test fun killedProcessLeavesReclaimableDirectoryAndLiveWorkerIsNeverReaped() {
        withCrashedWorker { _, _ ->
            assertEquals(0, store().reapOrphans())
            assertEquals(1, taskDirs().size)
        }
        assertEquals(1, store().reapOrphans())
        assertTrue(taskDirs().isEmpty())
        assertEquals(0, store().reapOrphans())
    }

    @Test fun sameJvmSweepDoesNotReleaseLiveKernelFileLock() {
        val layout = store()
        layout.acquire().use { lease ->
            lease.writeArtifact("owned", byteArrayOf(5))
            repeat(2) { assertEquals(0, store().reapOrphans()) }
            val root = temporary.root.toPath()
            val child = startWorker(root, "reap")
            try {
                assertTrue("competing JVM blocked unexpectedly", child.waitFor(8, TimeUnit.SECONDS))
                assertEquals("competing JVM reaped an active task", 0, child.exitValue())
                assertEquals(1, taskDirs().size)
                assertArrayEquals(byteArrayOf(5), lease.readArtifact("owned"))
            } finally { if (child.isAlive) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS) }
        }
        assertTrue(taskDirs().isEmpty())
    }

    @Test fun failedDirectoryFlushKeepsRecordUntilRemovalIsDurable() {
        var injectFailure = false
        val layout = TaskWorkspaceStore(temporary.root, directorySync = DirectorySync { dir, point ->
            if (injectFailure) throw IOException("simulated power-cut barrier failure")
            DirectorySync.host.sync(dir, point)
        })
        val lease = layout.acquire()
        lease.writeArtifact("owned", byteArrayOf(1))
        injectFailure = true
        assertThrows(IOException::class.java) { lease.close() }
        assertTrue(taskDirs().isEmpty())
        assertEquals(1, Files.newDirectoryStream(namespace(), "*.record").use { it.count() })
        assertEquals(0, store().reapOrphans()) // durable unmatched intent, no directory to count
        assertEquals(0, Files.newDirectoryStream(namespace(), "*.record").use { it.count() })
    }

    @Test fun ordinaryStartupDoesNotCreateWorkspaceNamespace() {
        assertEquals(0, store().reapOrphans())
        assertFalse(Files.exists(namespace()))
    }

    @Test fun sameSizedForeignBytesCannotReplaceAnOwnedArtifact() {
        store().acquire().use { lease ->
            lease.writeArtifact("owned", byteArrayOf(1))
            Files.write(taskDirs().single().resolve("owned"), byteArrayOf(9))
            assertThrows(IOException::class.java) { lease.readArtifact("owned") }
        }
    }

    @Test fun filesystemLinksAreNotFollowedWhenProviderSupportsThem() {
        val outside = Files.createFile(temporary.root.toPath().resolve("outside"))
        Files.write(outside, byteArrayOf(9))
        val layout = store()
        layout.acquire().use { lease ->
            // Prove behavior on the test filesystem without assuming Windows developer mode.
            val slot = taskDirs().single()
            lease.writeArtifact("owned", byteArrayOf(1))
            val entry = slot.resolve("owned")
            val probe = slot.resolve("probe")
            val linked = runCatching { Files.createSymbolicLink(probe, outside) }.isSuccess
            if (linked) {
                Files.delete(entry)
                Files.move(probe, entry)
                assertThrows(IOException::class.java) { lease.readArtifact("owned") }
            }
            assertArrayEquals(byteArrayOf(9), Files.readAllBytes(outside))
        }
        assertArrayEquals(byteArrayOf(9), Files.readAllBytes(outside))
    }

    @Test fun threeLeasesShareFreeDiskReservationAndCanReuseSpaceAfterClose() {
        val bytes = ByteArray(64 * 1024) { 7 }
        val cap = bytes.size.toLong() * 2
        val limit = TaskWorkspaceLimits(maxFileBytes = bytes.size, maxTotalBytes = bytes.size,
            maxFiles = 1, maxActiveTasks = 3, minFreeBytes = 0)
        val store = TaskWorkspaceStore(temporary.root, limit, freeBytes = { root ->
            val stored = root.walkTopDown().filter { it.name == "shared.bin" }.sumOf { it.length() }
            cap - stored
        })
        val leases = List(3) { store.acquire() }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        try {
            val results = leases.mapIndexed { i, lease ->
                pool.submit<Pair<Int, Boolean>> { i to runCatching { lease.writeArtifact("shared.bin", bytes) }.isSuccess }
            }.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(2, results.count { it.second })
            val (failed, _) = results.single { !it.second }
            val successful = results.first { it.second }.first
            assertArrayEquals(bytes, leases[successful].readArtifact("shared.bin"))
            leases[successful].close()
            leases[failed].writeArtifact("shared.bin", bytes)
            assertArrayEquals(bytes, leases[failed].readArtifact("shared.bin"))
        } finally {
            pool.shutdownNow()
            leases.forEach { it.close() }
        }
    }

    @Test fun shortWriteDoesNotConsumeQuotaOrOverwritePreviousArtifact() {
        var injected = false
        val store = TaskWorkspaceStore(temporary.root, TaskWorkspaceLimits(minFreeBytes = 0),
            artifactWriteCheckpoint = { name, bytes ->
                if (name == "partial.bin" && bytes == 64 * 1024 && !injected) {
                    injected = true
                    throw java.io.IOException("fixture disk full after first chunk")
                }
            })
        store.acquire().use { lease ->
            val original = byteArrayOf(7, 4)
            lease.writeArtifact("original.bin", original)
            assertTrue(runCatching { lease.writeArtifact("original.bin", byteArrayOf(2)) }.isFailure)
            assertTrue(runCatching { lease.writeArtifact("partial.bin", ByteArray(70_000)) }.isFailure)
            assertTrue(injected)
            assertArrayEquals(original, lease.readArtifact("original.bin"))
            assertTrue(runCatching { lease.readArtifact("partial.bin") }.isFailure)
            assertFalse(taskDirs().single().resolve("partial.bin").toFile().exists())
            lease.writeArtifact("partial.bin", byteArrayOf(1))
            assertArrayEquals(byteArrayOf(1), lease.readArtifact("partial.bin"))
        }
    }

    private fun store() = TaskWorkspaceStore(temporary.root)
    private fun namespace() = temporary.root.toPath().resolve("task-workspaces-v1")
    private fun taskDirs() = Files.newDirectoryStream(namespace(), "task-*").use { it.toList() }

    private fun withCrashedWorker(whileLive: (Path, Path) -> Unit) {
        val root = temporary.root.toPath()
        val child = startWorker(root, "crash")
        try {
            val ready = root.resolve("worker-ready")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (!Files.isRegularFile(ready) && child.isAlive && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue("workspace worker did not signal readiness", Files.isRegularFile(ready))
            whileLive(root, ready)
            assertTrue(child.destroyForcibly().waitFor(5, TimeUnit.SECONDS))
        } finally {
            child.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }
    private fun startWorker(root: Path, mode: String): Process {
        val javaHome = File(System.getProperty("java.home"), "bin")
        val java = File(javaHome, if (System.getProperty("os.name").startsWith("Windows", true)) "java.exe" else "java")
        val cp = listOf(TaskWorkspaceTestWorker::class.java, TaskWorkspaceStore::class.java, Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).path }.distinct().joinToString(File.pathSeparator)
        return ProcessBuilder(java.absolutePath, "-cp", cp, TaskWorkspaceTestWorker::class.java.name, root.toString(), mode)
            .redirectErrorStream(true).redirectOutput(root.resolve("worker-log").toFile()).start()
    }

}

object TaskWorkspaceTestWorker {
    @JvmStatic fun main(args: Array<String>) {
        val root = Path.of(args[0])
        val store = TaskWorkspaceStore(root.toFile())
        if (args[1] == "reap") {
            check(store.reapOrphans() == 0)
            return
        }
        store.acquire().use { lease ->
            lease.writeArtifact("fixture.json", byteArrayOf(1))
            Files.createFile(root.resolve("worker-ready"))
            Thread.sleep(TimeUnit.SECONDS.toMillis(30))
        }
    }
}
