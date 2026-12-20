package com.example.myapplication.agent.runtime.ipc

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeOwnerProcessTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun killedWorkerReleasesOnlyOsLockNotAnotherWritersSnapshot() {
        val folder = temp.root
        val snapshot = File(folder, "last-durable")
        snapshot.writeText("last committed")
        val ready = File(folder, "ready")
        val cp = listOf(RuntimeOwnerLockPeer::class.java, RuntimeOwnerLock::class.java, Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).path }
            .distinct().joinToString(File.pathSeparator)
        val child = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
            "-cp", cp, RuntimeOwnerLockPeer::class.java.name, folder.path)
            .redirectErrorStream(true).redirectOutput(File(folder, "worker-output")).start()
        try {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (!ready.isFile && child.isAlive && System.nanoTime() < end) Thread.sleep(20)
            assertTrue("worker must actually acquire OS lock", ready.isFile)
            assertNull(RuntimeOwnerLock.acquire(folder))
            child.destroyForcibly()
            assertTrue(child.waitFor(8, TimeUnit.SECONDS))
            RuntimeOwnerLock.acquire(folder)!!.use {
                assertEquals("last committed", snapshot.readText())
                assertNull(RuntimeOwnerLock.acquire(folder))
            }
        } finally {
            child.destroyForcibly()
            child.waitFor(8, TimeUnit.SECONDS)
        }
    }
}

object RuntimeOwnerLockPeer {
    @JvmStatic fun main(args: Array<String>) {
        val folder = File(args.single())
        RuntimeOwnerLock.acquire(folder)!!.use {
            File(folder, "ready").writeText("locked")
            Thread.sleep(30_000)
        }
    }
}
