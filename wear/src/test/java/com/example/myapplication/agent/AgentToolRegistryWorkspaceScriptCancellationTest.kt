package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.toolbox.WorkspaceScriptRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentToolRegistryWorkspaceScriptCancellationTest {
    @get:Rule val temp = TemporaryFolder()

    private class BlockingProcess : Process() {
        private val alive = AtomicBoolean(true)
        private val waits = AtomicInteger()
        private val completion = CountDownLatch(1)
        val waitStarted = CountDownLatch(1)
        val forciblyDestroyed = CountDownLatch(1)
        val destroyForciblyCalls = AtomicInteger()

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int {
            completion.await()
            alive.set(false)
            return 0
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (waits.incrementAndGet() > 1) return false
            waitStarted.countDown()
            val finished = completion.await(timeout, unit)
            if (finished) alive.set(false)
            return finished
        }

        override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 0
        override fun isAlive(): Boolean = alive.get()

        override fun destroy() {
            alive.set(false)
            completion.countDown()
        }

        override fun destroyForcibly(): Process {
            destroyForciblyCalls.incrementAndGet()
            alive.set(false)
            completion.countDown()
            forciblyDestroyed.countDown()
            return this
        }

        fun finishNormally() {
            alive.set(false)
            completion.countDown()
        }
    }

    @Test
    fun cancellingWorkspaceScriptToolInterruptsAndTerminatesItsProcess() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val workspace = temp.newFolder("workspace")
        val script = File(workspace, "scripts/cancel.sh").apply {
            parentFile?.mkdirs()
            writeText("echo cancellation-check\n")
        }
        val process = BlockingProcess()
        val scriptRegistry = WorkspaceScriptRegistry(
            workspaceRoot = workspace,
            processStarter = { _, _, _ -> process },
        )
        val registration = scriptRegistry.register(
            id = "cancel_job",
            relativePath = "scripts/${script.name}",
            description = "Cancellation regression fixture",
            timeoutMs = WorkspaceScriptRegistry.MAX_TIMEOUT_MS,
        )
        assertEquals("success", registration.getString("status"))

        val registry = AgentToolRegistry(
            app,
            AgentPreferences(FakeSharedPreferences()),
            scriptRegistry,
        )
        val execution = async(Dispatchers.Default) {
            registry.executeTool(
                ToolCall("cancel-call", "workspace_script", """{"action":"run","id":"cancel_job"}"""),
            )
        }

        val started = process.waitStarted.await(2, TimeUnit.SECONDS)
        if (!started) {
            val result = withTimeoutOrNull(1_000) { execution.await() }
            assertTrue("script process should start; tool result=${result?.output}", started)
        }
        execution.cancel()
        val stopped = withTimeoutOrNull(2_000) {
            process.forciblyDestroyed.await(2, TimeUnit.SECONDS)
        } == true
        if (!stopped) process.finishNormally()
        execution.join()

        assertTrue("cancellation must terminate the running process", stopped)
        assertTrue("the process must be forcibly stopped after interruption", process.destroyForciblyCalls.get() > 0)
    }
}
