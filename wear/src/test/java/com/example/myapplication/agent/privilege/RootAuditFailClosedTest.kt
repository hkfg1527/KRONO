package com.example.myapplication.agent.privilege

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.AgentToolRegistry
import com.example.myapplication.agent.AuditLogStore
import com.example.myapplication.agent.AuditOutcome
import com.example.myapplication.agent.FakeSharedPreferences
import com.example.myapplication.agent.PrivilegeShellRunner
import com.example.myapplication.agent.RootChannel
import com.example.myapplication.agent.ShellRun
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.runtime.ToolOutcomeStage
import com.example.myapplication.agent.runtime.ToolOutcomeVerifier
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RootAuditFailClosedTest {

    private class HookedSuProcess(
        private val onCommandLine: (String) -> String = { "uid=0(root) gid=0(root)" },
    ) : Process() {
        private val lines = LinkedBlockingQueue<String>()
        private val closed = AtomicBoolean(false)
        private val alive = AtomicBoolean(true)
        private val writes = ArrayList<String>()

        val writtenLines: List<String> get() = synchronized(writes) { writes.toList() }

        private val stdin = object : OutputStream() {
            private val pending = StringBuilder()

            override fun write(b: Int) {
                val completed: String?
                synchronized(writes) {
                    pending.append(b.toChar())
                    completed = if (b == '\n'.code) {
                        pending.toString().also {
                            writes += it
                            pending.setLength(0)
                        }
                    } else {
                        null
                    }
                }
                if (completed != null) {
                    val tokenPattern = "(dsh[0-9a-f]+):" + Regex.escape("$" + "__rc")
                    val token = Regex(tokenPattern).find(completed)?.groupValues?.get(1) ?: return
                    val outputLine = onCommandLine(completed)
                    lines.offer(outputLine)
                    lines.offer("$token:0")
                }
            }

            override fun close() {
                closed.set(true)
            }
        }

        private val stdout = object : InputStream() {
            private var buffer = ByteArray(0)
            private var cursor = 0

            override fun read(): Int {
                if (cursor >= buffer.size) {
                    while (true) {
                        val line = try {
                            lines.poll(20, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            continue
                        }
                        if (line != null) {
                            buffer = (line + "\n").toByteArray(Charsets.UTF_8)
                            cursor = 0
                            break
                        }
                        if (closed.get() || !alive.get()) return -1
                    }
                }
                return buffer[cursor++].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val first = read()
                if (first < 0) return -1
                b[off] = first.toByte()
                var count = 1
                while (count < len && cursor < buffer.size) {
                    b[off + count] = buffer[cursor++].toInt().toByte()
                    count++
                }
                return count
            }
        }

        override fun getOutputStream(): OutputStream = stdin
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun isAlive(): Boolean = alive.get()

        override fun destroy() {
            alive.set(false)
            closed.set(true)
        }

        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
    }

    @Test
    fun tighteningFromMaximumToStrictRightBeforeExecuteDeniesWriteCommand() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val tempDir = File(app.cacheDir, "root-race-test-${System.nanoTime()}").apply { mkdirs() }
        val auditFile = File(tempDir, "audit.jsonl")
        val process = HookedSuProcess()
        val root = RootShell(timeoutMs = 1_500L, availableTimeoutMs = 1_500L, opener = { process })
        var channel = RootChannel.MAXIMUM
        var armed = false
        var readsAfterArm = 0
        val manager = PrivilegeManager(
            context = app,
            rootShell = root,
            rootChannelProvider = {
                // First read after arming is guardedRootShell's enabled check (MAXIMUM);
                // second read is executeAuditedRootCommand's post-STARTED re-check right before su.
                if (armed && ++readsAfterArm >= 2) {
                    channel = RootChannel.STRICT
                }
                channel
            },
            auditLogStore = AuditLogStore(auditFile),
        )
        try {
            assertTrue(manager.refresh().rootAvailable)
            val linesAfterProbe = process.writtenLines.size

            armed = true
            val denied = manager.activeShell().run("settings put system screen_brightness 100")

            assertFalse("收紧为 STRICT 后必须拒绝非只读命令", denied.isSuccess)
            assertEquals(-1, denied.exitCode)
            assertTrue("应返回 STRICT 拒绝原因: ${denied.stderr}", denied.stderr.contains("严格"))
            assertEquals("被拒绝的命令不得写入 su 会话", linesAfterProbe, process.writtenLines.size)

            val outcomes = AuditLogStore(auditFile).readAll().getOrThrow().map { it.outcome }
            assertEquals(
                listOf(AuditOutcome.STARTED, AuditOutcome.SUCCEEDED, AuditOutcome.STARTED, AuditOutcome.DENIED),
                outcomes,
            )

            assertTrue("收紧为 STRICT 后仍应允许只读命令", manager.activeShell().run("id").isSuccess)
        } finally {
            manager.release()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun finalAuditReceiptFailureNeverReportsSuccessAndPreservesOriginalExitCode() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val tempDir = File(app.cacheDir, "root-final-audit-test-${System.nanoTime()}").apply { mkdirs() }
        val auditFile = File(tempDir, "audit.jsonl")
        val process = HookedSuProcess { commandLine ->
            if (commandLine.contains("echo command-ok")) {
                // Break final audit append after STARTED has committed and the command finished.
                auditFile.delete()
                auditFile.mkdirs()
                "command-ok"
            } else {
                "uid=0(root) gid=0(root)"
            }
        }
        val root = RootShell(timeoutMs = 1_500L, availableTimeoutMs = 1_500L, opener = { process })
        val manager = PrivilegeManager(
            context = app,
            rootShell = root,
            rootChannelProvider = { RootChannel.MAXIMUM },
            auditLogStore = AuditLogStore(auditFile),
        )
        try {
            assertTrue(manager.refresh().rootAvailable)
            val result = manager.activeShell().run("echo command-ok")

            assertFalse("最终审计失败不得伪造成功", result.isSuccess)
            assertEquals(-1, result.exitCode)
            assertEquals("command-ok", result.stdout)
            assertTrue(result.stderr.contains(ROOT_FINAL_AUDIT_FAILURE_MESSAGE))
            assertEquals(0, parseRootAuditFailureExitCode(result.stderr))
        } finally {
            manager.release()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun toolRegistryReturnsAuditErrorStatusAndPreservesOriginalExitCode() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val tempDir = File(app.cacheDir, "root-registry-audit-test-${System.nanoTime()}").apply { mkdirs() }
        val auditFile = File(tempDir, "audit.jsonl")
        val process = HookedSuProcess { commandLine ->
            if (commandLine.contains("echo command-ok")) {
                auditFile.delete()
                auditFile.mkdirs()
                "command-ok"
            } else {
                "uid=0(root) gid=0(root)"
            }
        }
        val root = RootShell(timeoutMs = 1_500L, availableTimeoutMs = 1_500L, opener = { process })
        val manager = PrivilegeManager(
            context = app,
            rootShell = root,
            rootChannelProvider = { RootChannel.MAXIMUM },
            auditLogStore = AuditLogStore(auditFile),
        )
        try {
            val runner = PrivilegeShellRunner(manager)
            val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences()), runner)
            val receipt = registry.executeTool(
                ToolCall("call-audit-fail", "run_shell", """{"command":"echo command-ok","requireRoot":true}""")
            )
            val json = JSONObject(receipt.output)

            assertEquals("error", json.getString("status"))
            assertEquals("audit_error", json.getString("error_type"))
            assertEquals(-1, json.getInt("exit_code"))
            assertEquals(0, json.getInt("original_exit_code"))
            assertEquals("command-ok", json.getString("stdout"))
            assertEquals("ROOT", json.getString("backend"))
            assertTrue(json.getString("stderr").contains(ROOT_FINAL_AUDIT_FAILURE_MESSAGE))

            val assessed = ToolOutcomeVerifier.assess("run_shell", json)
            assertEquals(ToolOutcomeStage.FAILED, assessed.stage)
            assertFalse(assessed.verified)
            assertEquals("audit_error", assessed.reason)
        } finally {
            manager.release()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun shellRunWithAuditFailedFlagIsNeverSuccessful() {
        val run = ShellRun(
            command = "echo ok",
            exitCode = 0,
            stdout = "ok",
            stderr = ROOT_FINAL_AUDIT_FAILURE_MESSAGE,
            backend = "ROOT",
            auditFailed = true,
            originalExitCode = 0,
        )
        assertFalse(run.isSuccess)
    }
}
