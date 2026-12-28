package com.example.myapplication.agent.privilege

import com.example.myapplication.agent.ShellRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShellJobManagerTest {

    private lateinit var workspace: File

    @Before
    fun setUp() {
        workspace = Files.createTempDirectory("wa-shell-jobs").toFile()
    }

    @After
    fun tearDown() {
        workspace.deleteRecursively()
    }

    private class ScriptedProcess(
        outText: String = "",
        errText: String = "",
        private val blockUntilDestroyed: Boolean = false,
        private val exit: Int = 0
    ) : Process() {
        private val alive = AtomicBoolean(true)
        private val latch = CountDownLatch(1)
        val destroyed = AtomicBoolean(false)
        private val outStream = ByteArrayInputStream(outText.toByteArray(Charsets.UTF_8))
        private val errStream = ByteArrayInputStream(errText.toByteArray(Charsets.UTF_8))

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = outStream
        override fun getErrorStream(): InputStream = errStream
        override fun waitFor(): Int {
            if (blockUntilDestroyed) latch.await()
            alive.set(false)
            return exit
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (!blockUntilDestroyed) {
                alive.set(false)
                return true
            }
            val done = latch.await(timeout, unit)
            if (done) alive.set(false)
            return done
        }
        override fun exitValue(): Int = exit
        override fun isAlive(): Boolean = alive.get()
        override fun destroy() {
            destroyed.set(true)
            alive.set(false)
            latch.countDown()
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
    }

    @Test
    fun splitsStdoutAndStderrWithIncrementalOffsetsAndTruncation() = runBlocking {
        val manager = ShellJobManager(
            workspaceRoot = workspace,
            processStarter = { _, _, _ -> ScriptedProcess(outText = "OUT-123456", errText = "ERR-ABCDEF", exit = 3) },
            maxOutputChars = 8
        )
        val started = manager.runToCompletion("echo both") as ShellJobStartResult.Started
        val full = started.snapshot
        assertEquals(ShellJobState.FAILED, full.state)
        assertEquals(3, full.exitCode)
        assertEquals("OUT-1234", full.stdout)
        assertEquals("ERR-ABCD", full.stderr)
        assertTrue(full.stdoutTruncated)
        assertTrue(full.stderrTruncated)

        val delta = manager.poll(full.id, stdoutOffset = 4, stderrOffset = 4)!!
        assertEquals("1234", delta.stdout)
        assertEquals("ABCD", delta.stderr)
        assertEquals(8, delta.nextStdoutOffset)
        assertEquals(8, delta.nextStderrOffset)
    }

    @Test
    fun stoppingOrTimingOutOneJobLeavesSiblingJobRunningAndNextCommandWorks() {
        val p1 = ScriptedProcess(blockUntilDestroyed = true)
        val p2 = ScriptedProcess(blockUntilDestroyed = true)
        val p3 = ScriptedProcess(outText = "next-ok", exit = 0)
        val seq = AtomicInteger(0)
        val manager = ShellJobManager(
            workspaceRoot = workspace,
            processStarter = { _, _, _ ->
                when (seq.incrementAndGet()) {
                    1 -> p1
                    2 -> p2
                    else -> p3
                }
            }
        )

        val j1 = (manager.start("sleep 10", timeoutMs = 5_000) as ShellJobStartResult.Started).snapshot
        val j2 = (manager.start("sleep 20", timeoutMs = 5_000) as ShellJobStartResult.Started).snapshot

        // Concurrency cap enforced
        val jOver = manager.start("echo blocked")
        assertTrue(jOver is ShellJobStartResult.Rejected)
        assertEquals("job_limit_reached", (jOver as ShellJobStartResult.Rejected).errorType)

        val stopResp = manager.stop(j1.id)
        assertEquals("stopped", stopResp.getString("status"))
        assertTrue(p1.destroyed.get())
        assertFalse("Sibling process must stay alive", p2.destroyed.get())
        assertEquals(ShellJobState.STOPPED, manager.poll(j1.id)!!.state)
        assertEquals(ShellJobState.RUNNING, manager.poll(j2.id)!!.state)

        // Next command succeeds once a slot opens
        val j3 = runBlocking { manager.runToCompletion("echo next-ok") as ShellJobStartResult.Started }.snapshot
        assertEquals(ShellJobState.COMPLETED, j3.state)
        assertEquals("next-ok", j3.stdout)
        manager.stop(j2.id)
    }

    @Test
    fun sessionsShareCapacityButCannotSeeOrStopEachOthersJobs() {
        val leftProcess = ScriptedProcess(outText = "left", blockUntilDestroyed = true)
        val rightProcess = ScriptedProcess(outText = "right", blockUntilDestroyed = true)
        val calls = AtomicInteger()
        val manager = ShellJobManager(
            workspaceRoot = workspace,
            processStarter = { argv, _, _ ->
                calls.incrementAndGet()
                if (argv.last() == "echo left") leftProcess else rightProcess
            }
        )
        val left = manager.openSession()
        val right = manager.openSession()
        try {
            val a = (left.start("echo left") as ShellJobStartResult.Started).snapshot
            val b = (right.start("echo right") as ShellJobStartResult.Started).snapshot
            assertEquals("job_limit_reached", (manager.start("echo blocked") as ShellJobStartResult.Rejected).errorType)
            assertEquals(0, manager.list().getInt("count"))
            assertNull(manager.poll(a.id))
            assertNull(left.poll(b.id))
            assertEquals("job_not_found", right.stop(a.id).getString("error_type"))
            assertEquals("job_not_found", manager.stop(b.id).getString("error_type"))
            assertEquals(1, right.list().getInt("count"))
            assertEquals(b.id, right.list().getJSONArray("jobs").getJSONObject(0).getString("job_id"))
            assertFalse(leftProcess.destroyed.get())
            assertFalse(rightProcess.destroyed.get())

            left.close()
            left.close()
            assertTrue(leftProcess.destroyed.get())
            assertNull(left.poll(a.id))
            assertEquals(0, left.list().getInt("count"))
            assertEquals("session_closed", (left.start("echo stale") as ShellJobStartResult.Rejected).errorType)
            assertEquals(2, calls.get())
            assertEquals(ShellJobState.RUNNING, right.poll(b.id)!!.state)
            assertFalse(rightProcess.destroyed.get())
            right.stopAll()
            assertTrue(rightProcess.destroyed.get())
            assertEquals(ShellJobState.STOPPED, right.poll(b.id)!!.state)
        } finally {
            left.close()
            right.close()
        }
    }

    @Test
    fun rootLeaseIsSharedUntilThePreviousStopHookHasReturned() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val manager = ShellJobManager(
            workspaceRoot = workspace,
            scope = CoroutineScope(Dispatchers.Unconfined),
            rootAvailable = { true },
            rootExecutor = { command, _ ->
                calls.incrementAndGet()
                if (command.endsWith("sleep 1")) kotlinx.coroutines.awaitCancellation()
                ShellRun(command, 0, "ok", "", "ROOT")
            },
            onStopRoot = {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        )
        val left = manager.openSession()
        val right = manager.openSession()
        val running = (left.start("sleep 1", requireRoot = true) as ShellJobStartResult.Started).snapshot
        val stop = Thread { left.stop(running.id) }
        stop.start()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val busy = right.start("id", requireRoot = true) as ShellJobStartResult.Rejected
            assertEquals("root_job_busy", busy.errorType)
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            stop.join(3_000)
        }
        val next = right.start("id", requireRoot = true) as ShellJobStartResult.Started
        assertEquals(ShellJobState.COMPLETED, next.snapshot.state)
        assertEquals(2, calls.get())
        left.close()
        right.close()
    }

    @Test
    fun directTimeoutReleasesTheSlotAndLeavesSiblingAlone() = runBlocking {
        val timed = ScriptedProcess(blockUntilDestroyed = true)
        val sibling = ScriptedProcess(blockUntilDestroyed = true)
        val manager = ShellJobManager(
            workspaceRoot = workspace,
            processStarter = { argv, _, _ ->
                when (argv.last()) {
                    "sleep 20" -> sibling
                    "sleep 10" -> timed
                    else -> ScriptedProcess(outText = "ok")
                }
            }
        )
        val live = (manager.start("sleep 20") as ShellJobStartResult.Started).snapshot
        try {
            val result = manager.runToCompletion("sleep 10", timeoutMs = 100) as ShellJobStartResult.Started
            assertEquals(ShellJobState.TIMED_OUT, result.snapshot.state)
            assertTrue(timed.destroyed.get())
            assertFalse(sibling.destroyed.get())
            assertEquals(ShellJobState.RUNNING, manager.poll(live.id)!!.state)
            val next = manager.runToCompletion("echo ok") as ShellJobStartResult.Started
            assertEquals("ok", next.snapshot.stdout)
        } finally {
            manager.stop(live.id)
        }
    }

    @Test
    fun cancellingForegroundWaitStopsOnlyItsCommandAndReleasesTheSlot() = runBlocking {
        val background = ScriptedProcess(blockUntilDestroyed = true)
        val foreground = ScriptedProcess(blockUntilDestroyed = true)
        val manager = ShellJobManager(
            workspaceRoot = workspace,
            processStarter = { argv, _, _ ->
                when (argv.last()) {
                    "sleep 20" -> background
                    "sleep 10" -> foreground
                    else -> ScriptedProcess(outText = "next")
                }
            }
        )
        val sibling = (manager.start("sleep 20") as ShellJobStartResult.Started).snapshot
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { manager.runToCompletion("sleep 10") }
        try {
            waiting.cancelAndJoin()
            assertTrue("Cancelling the caller must destroy the foreground process", foreground.destroyed.get())
            assertFalse(background.destroyed.get())
            assertEquals(ShellJobState.RUNNING, manager.poll(sibling.id)!!.state)
            val next = manager.runToCompletion("echo next") as ShellJobStartResult.Started
            assertEquals("next", next.snapshot.stdout)
        } finally {
            manager.stop(sibling.id)
            foreground.destroy()
        }
    }

    @Test
    fun cancelledRootExecutorDoesNotLeaveAPermanentRunningJob() {
        val manager = ShellJobManager(
            workspaceRoot = workspace,
            scope = CoroutineScope(Dispatchers.Unconfined),
            rootAvailable = { true },
            rootExecutor = { command, _ ->
                if (command.endsWith("sleep 1")) throw CancellationException("cancelled")
                ShellRun(command, 0, "ok", "", "ROOT")
            }
        )
        val first = manager.start("sleep 1", requireRoot = true) as ShellJobStartResult.Started
        val stopped = manager.poll(first.snapshot.id)!!
        assertEquals(ShellJobState.STOPPED, stopped.state)
        assertNotNull(stopped.finishedAtMs)
        val next = manager.start("echo ok", requireRoot = true) as ShellJobStartResult.Started
        assertEquals(ShellJobState.COMPLETED, next.snapshot.state)
    }

    @Test
    fun stoppingRootFreezesOutputEvenIfBackendReturnsLate() {
        lateinit var complete: () -> Unit
        val manager = ShellJobManager(
            workspaceRoot = workspace,
            scope = CoroutineScope(Dispatchers.Unconfined),
            rootAvailable = { true },
            rootExecutor = { command, _ ->
                // A blocking backend may finish after cancellation without checking its coroutine.
                suspendCoroutine { continuation ->
                    complete = { continuation.resume(ShellRun(command, 0, "late", "late-error", "ROOT")) }
                }
            }
        )
        val job = (manager.start("echo late", requireRoot = true) as ShellJobStartResult.Started).snapshot
        manager.stop(job.id)
        val stopped = manager.poll(job.id)!!
        assertEquals(ShellJobState.STOPPED, stopped.state)
        complete()
        assertEquals(stopped, manager.poll(job.id))
    }

    @Test
    fun requireRootExecutesZeroTimesWhenRootUnavailable() = runBlocking {
        val rootCalls = AtomicInteger(0)
        val directCalls = AtomicInteger(0)
        val manager = ShellJobManager(
            workspaceRoot = workspace,
            rootAvailable = { false },
            rootExecutor = { cmd, _ ->
                rootCalls.incrementAndGet()
                ShellRun(cmd, 0, "unexpected", "", "ROOT")
            },
            processStarter = { _, _, _ ->
                directCalls.incrementAndGet()
                ScriptedProcess(outText = "wrong")
            }
        )
        val result = manager.start("id", requireRoot = true)
        assertTrue(result is ShellJobStartResult.Rejected)
        assertEquals("root_unavailable", (result as ShellJobStartResult.Rejected).errorType)
        assertEquals(0, rootCalls.get())
        assertEquals(0, directCalls.get())
    }

    @Test
    fun scrubsSecretsFromEnvAndConfinesCwdToWorkspaceAndInvalidatesOnRestart() {
        val capturedEnv = mutableMapOf<String, String>()
        val capturedCwd = arrayOfNulls<File>(1)
        val sub = File(workspace, "sub").apply { mkdirs() }
        val manager = ShellJobManager(
            workspaceRoot = workspace,
            baseEnvProvider = {
                mapOf(
                    "PATH" to "/system/bin",
                    "HOME" to "/data/user/0",
                    "OPENAI_API_KEY" to "sk-secret",
                    "HTTP_PROXY" to "http://user:pass@proxy",
                    "APP_AUTH_TOKEN" to "tok-123"
                )
            },
            processStarter = { _, cwd, env ->
                capturedCwd[0] = cwd
                capturedEnv.putAll(env)
                ScriptedProcess(outText = "ok")
            }
        )

        val escape = manager.start("pwd", cwd = "../outside")
        assertTrue(escape is ShellJobStartResult.Rejected)
        assertEquals("invalid_cwd", (escape as ShellJobStartResult.Rejected).errorType)

        val started = manager.start("pwd", cwd = "sub") as ShellJobStartResult.Started
        assertEquals(sub.canonicalFile, capturedCwd[0]?.canonicalFile)
        assertEquals("/system/bin", capturedEnv["PATH"])
        assertFalse(capturedEnv.containsKey("OPENAI_API_KEY"))
        assertFalse(capturedEnv.containsKey("HTTP_PROXY"))
        assertFalse(capturedEnv.containsKey("APP_AUTH_TOKEN"))

        // Simulated app restart: new manager has no memory of old job IDs
        val restarted = ShellJobManager(workspaceRoot = workspace)
        assertNull(restarted.poll(started.snapshot.id))
        assertEquals("job_not_found", restarted.stop(started.snapshot.id).getString("error_type"))
    }

    @Test
    fun secondConcurrentRootJobIsRejectedAndStoppingRootDoesNotStopDirectSibling() {
        val directProc = ScriptedProcess(blockUntilDestroyed = true)
        val rootStops = AtomicInteger(0)
        val rootGate = CountDownLatch(1)
        val manager = ShellJobManager(
            workspaceRoot = workspace,
            rootAvailable = { true },
            rootExecutor = { cmd, _ ->
                rootGate.await(5, TimeUnit.SECONDS)
                ShellRun(cmd, 0, "root-done", "", "ROOT")
            },
            onStopRoot = {
                rootStops.incrementAndGet()
                rootGate.countDown()
            },
            processStarter = { _, _, _ -> directProc }
        )

        val rootJob = (manager.start("sleep 30", timeoutMs = 5_000, requireRoot = true) as ShellJobStartResult.Started).snapshot
        // Check while activeCount == 1 (< maxConcurrentJobs) so rejection is driven by Root isolation, not the global cap.
        val secondRoot = manager.start("id", timeoutMs = 5_000, requireRoot = true)
        assertTrue("Second concurrent Root job must be rejected to preserve stop isolation", secondRoot is ShellJobStartResult.Rejected)
        assertEquals("root_job_busy", (secondRoot as ShellJobStartResult.Rejected).errorType)

        val directJob = (manager.start("sleep 30", timeoutMs = 5_000, requireRoot = false) as ShellJobStartResult.Started).snapshot

        val stopRootFirst = manager.stop(rootJob.id)
        assertEquals("stopped", stopRootFirst.getString("status"))
        assertEquals(1, rootStops.get())
        assertEquals(ShellJobState.STOPPED, manager.poll(rootJob.id)!!.state)
        assertFalse("Stopping Root job must leave Direct sibling running", directProc.destroyed.get())
        assertEquals(ShellJobState.RUNNING, manager.poll(directJob.id)!!.state)

        // Stopping direct job afterward must NOT call onStopRoot again
        assertEquals("stopped", manager.stop(directJob.id).getString("status"))
        assertEquals(1, rootStops.get())
    }
}
