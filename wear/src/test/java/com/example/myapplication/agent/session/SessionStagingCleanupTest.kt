package com.example.myapplication.agent.session

import com.example.myapplication.agent.ChatSession
import java.io.File
import java.io.IOException
import java.nio.file.FileSystemException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionStagingCleanupTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun oldStageIsReclaimedButUnknownAndBackupArePreserved() {
        val f = File(tmp.root, "sessions.txt")
        val a = ChatSession(id = "a", title = "original")
        val store = SessionStore(f)
        store.save(listOf(a), "a").getOrThrow()
        val obsolete = File(tmp.root, "sessions.txt.tmp").apply { writeText("unknown old file") }
        val arbitrary = File(tmp.root, "sessions.txt.tasks/info.task").apply { writeText("unknown task") }
        val payload = File(tmp.root, "sessions.txt.write-stage/payload.tmp").apply { writeText("interrupted") }
        val newer = a.copy(title = "newer")
        assertEquals(a, SessionStore(f).load()!!.sessions.single())
        assertTrue(payload.exists()) // Reading does not delete anything.
        store.save(listOf(newer), "a").getOrThrow()
        assertFalse(payload.exists())
        assertEquals("unknown old file", obsolete.readText())
        assertEquals("unknown task", arbitrary.readText())
        f.writeText("damaged after commit")
        assertEquals(a, SessionStore(f).load()!!.sessions.single())
    }

    @Test fun cleanupConflictAndNoSpaceNeverChangeCommittedIndex() {
        val f = File(tmp.root, "sessions.txt")
        val a = ChatSession(id = "a", title = "before")
        val store = SessionStore(f)
        store.save(listOf(a), "a").getOrThrow()
        val stage = File(tmp.root, "sessions.txt.write-stage/payload.tmp")
        stage.mkdir()
        File(stage, "keep").writeText("unknown directory")
        val before = f.readBytes()
        assertTrue(store.save(listOf(a.copy(title = "not written")), "a").exceptionOrNull() is IOException)
        assertTrue(File(stage, "keep").exists())
        assertArrayEquals(before, f.readBytes())
        stage.deleteRecursively()
        val full = SessionStore(f) { name, phase ->
            if (name.endsWith(".task") && phase == SessionStore.WritePhase.BEFORE_WRITE)
                throw FileSystemException(name, null, "simulated no space")
        }
        full.load()
        assertTrue(full.save(listOf(a.copy(title = "no space")), "a").exceptionOrNull() is FileSystemException)
        assertArrayEquals(before, f.readBytes())
        assertFalse(stage.exists())
    }

    @Test fun anotherWriterCannotCleanPayloadWhileItIsOwned() {
        val f = File(tmp.root, "sessions.txt")
        val a = ChatSession(id = "a", title = "start")
        SessionStore(f).save(listOf(a), "a").getOrThrow()
        val enter = CountDownLatch(1)
        val release = CountDownLatch(1)
        val active = SessionStore(f) { name, phase ->
            if (name == f.name && phase == SessionStore.WritePhase.AFTER_SYNC) {
                enter.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        active.load()
        val worker = CompletableFuture.runAsync {
            active.save(listOf(a.copy(title = "published")), "a").getOrThrow()
        }
        try {
            assertTrue(enter.await(10, TimeUnit.SECONDS))
            val queued = CountDownLatch(1)
            val cleaner = CompletableFuture.supplyAsync {
                queued.countDown()
                SessionStore(f).load()?.sessions?.single()?.title
            }
            assertTrue(queued.await(10, TimeUnit.SECONDS))
            assertFalse(cleaner.isDone)
            assertTrue(File(tmp.root, "sessions.txt.write-stage/payload.tmp").isFile)
            release.countDown()
            worker.get(10, TimeUnit.SECONDS)
            assertEquals("published", cleaner.get(10, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
    }

    @Test fun haltedProcessLeavesOldOrCompleteGenerationAndNextWriterReclaimsItsStage() {
        for (phase in listOf(SessionStore.WritePhase.AFTER_SYNC, SessionStore.WritePhase.AFTER_RENAME)) {
            val f = File(tmp.newFolder(), "sessions.txt")
            val before = ChatSession(id = "before", title = "old")
            val sibling = ChatSession(id = "sibling", title = "sibling")
            val store = SessionStore(f)
            store.save(listOf(before, sibling), "sibling").getOrThrow()
            val windows = System.getProperty("os.name").orEmpty().startsWith("Windows", true)
            val java = File(File(System.getProperty("java.home"), "bin"), if (windows) "java.exe" else "java")
            val cp = listOf(SessionStageCrashPeer::class.java, SessionStore::class.java, Unit::class.java)
                .map { File(it.protectionDomain.codeSource.location.toURI()).path }.distinct().joinToString(File.pathSeparator)
            val log = File(f.parentFile, "peer.log")
            val child = ProcessBuilder(java.absolutePath, "-cp", cp, SessionStageCrashPeer::class.java.name,
                f.absolutePath, phase.name).redirectErrorStream(true).redirectOutput(log).start()
            try {
                assertTrue("child did not halt", child.waitFor(10, TimeUnit.SECONDS))
                assertEquals(log.readText(), 73, child.exitValue())
                val restarted = SessionStore(f)
                val page = restarted.recoveryPage(0, 10)
                val payload = File(f.parentFile, "sessions.txt.write-stage/payload.tmp")
                if (phase == SessionStore.WritePhase.AFTER_SYNC) {
                    assertEquals(listOf("before", "sibling"), page.entries.map { it.id })
                    assertEquals("sibling", page.activeSessionId)
                    assertEquals(before, restarted.loadRecovered(before.id))
                    assertTrue(payload.isFile)
                } else {
                    assertEquals(listOf("before", "new"), page.entries.map { it.id })
                    assertEquals("new", page.activeSessionId)
                    assertEquals("updated", restarted.loadRecovered(before.id)?.title)
                    assertFalse(payload.exists())
                }
                val loaded = checkNotNull(restarted.loadRecovered(before.id))
                restarted.saveRecovered(listOf(loaded.copy(title = "restarted")), before.id).getOrThrow()
                assertFalse(payload.exists())
                assertEquals("restarted", SessionStore(f).loadRecovered(before.id)?.title)
            } finally {
                if (child.isAlive) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
        }
    }
}

object SessionStageCrashPeer {
    @JvmStatic fun main(args: Array<String>) {
        val file = File(args[0])
        val limit = SessionStore.WritePhase.valueOf(args[1])
        val owner = SessionStore(file) { target, phase ->
            if (target == file.name && phase == limit) Runtime.getRuntime().halt(73)
        }
        val snapshot = checkNotNull(owner.load())
        val old = snapshot.sessions.first { it.id == "before" }
        owner.saveRecovered(listOf(old.copy(title = "updated"), ChatSession(id = "new", title = "new")),
            "new", setOf("sibling")).getOrThrow()
        error("fixture missed the target boundary")
    }
}
