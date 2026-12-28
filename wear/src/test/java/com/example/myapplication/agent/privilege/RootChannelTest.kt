package com.example.myapplication.agent.privilege

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AuditLogStore
import com.example.myapplication.agent.RootChannel
import com.example.myapplication.agent.RuntimeDependencies
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RootChannelTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = RuntimeDependencies.from(app).preferences

    @Test fun approvalsDoNotTransferFromOrdinaryToRootAndStrictRejectsRememberingWrites() {
        assertTrue(prefs.rememberShellCommand("echo ordinary"))
        prefs.rootChannel = RootChannel.STRICT
        assertTrue(prefs.rememberedShellCommandList().isEmpty())
        assertFalse(prefs.rememberShellCommand("settings put system screen_brightness 100"))
        assertTrue(prefs.rememberShellCommand("getprop ro.product.model"))
        prefs.rootChannel = RootChannel.MAXIMUM
        assertTrue(prefs.rememberedShellCommandList().isEmpty())
        assertTrue(prefs.rememberShellCommand("settings put system screen_brightness 100"))
        prefs.rootChannel = RootChannel.OFF
        assertEquals(listOf("echo ordinary"), prefs.rememberedShellCommandList())
        prefs.forgetRememberedShellCommands()
        for (mode in RootChannel.entries) {
            prefs.rootChannel = mode
            assertTrue(prefs.rememberedShellCommandList().isEmpty())
        }
    }

    @Test fun defaultDoesNotEvenOpenSu() = runBlocking {
        val (root, process) = rootShellWithFakeProcess(1500)
        process.autoRespond = true
        val manager = PrivilegeManager(app, rootShell = root)
        try {
            assertEquals(RootChannel.OFF, prefs.rootChannel)
            assertFalse(manager.refresh().rootAvailable)
            assertTrue(process.writtenLines.isEmpty())
        } finally {
            manager.release()
        }
    }

    @Test fun rootProbeFailsClosedWhenTheAuditLedgerCannotBeWritten() = runBlocking {
        val (root, process) = rootShellWithFakeProcess(1500)
        process.autoRespond = true
        val auditPath = File(app.cacheDir, "audit-path-is-a-directory").apply { mkdirs() }
        val manager = PrivilegeManager(
            context = app,
            rootShell = root,
            rootChannelProvider = { RootChannel.STRICT },
            auditLogStore = AuditLogStore(auditPath),
        )
        try {
            assertFalse("审计账本不可写时不得探测或开放 Root", manager.refresh().rootAvailable)
            assertTrue("审计失败前不得打开 su", process.writtenLines.isEmpty())
        } finally {
            manager.release()
            auditPath.delete()
        }
    }

    @Test fun switchingOffRevokesAnAlreadyObtainedBackend() = runBlocking {
        val (root, process) = rootShellWithFakeProcess(1500)
        process.autoRespond = true
        val manager = PrivilegeManager(app, rootShell = root)
        try {
            prefs.rootChannel = RootChannel.STRICT
            assertTrue(manager.refresh().rootAvailable)
            val cached = manager.shellFor(PrivilegeBackend.ROOT)
            prefs.rootChannel = RootChannel.OFF
            val before = process.writtenLines
            assertFalse(cached.run("id").isSuccess)
            assertEquals(before, process.writtenLines)
        } finally {
            manager.release()
        }
    }

    @Test fun strictChannelRejectsRootWritesWhileMaximumChannelAllowsThem() = runBlocking {
        val (root, process) = rootShellWithFakeProcess(1500)
        process.autoRespond = true
        var channel = RootChannel.STRICT
        val auditFile = File(app.cacheDir, "root-channel-policy-${System.nanoTime()}.jsonl")
        val manager = PrivilegeManager(
            context = app,
            rootShell = root,
            rootChannelProvider = { channel },
            auditLogStore = AuditLogStore(auditFile),
        )
        try {
            assertTrue(manager.refresh().rootAvailable)
            val linesAfterProbe = process.writtenLines.size
            val writeCommand = "settings put system screen_brightness 100"

            val strictResult = manager.activeShell().run(writeCommand)
            assertFalse("STRICT must reject a write command", strictResult.isSuccess)
            assertTrue("STRICT must explain the restriction", strictResult.stderr.contains("严格"))
            assertEquals("STRICT must reject before writing to the su session", linesAfterProbe, process.writtenLines.size)
            assertTrue("STRICT must still permit read-only commands", manager.activeShell().run("id").isSuccess)

            channel = RootChannel.MAXIMUM
            val maximumResult = manager.activeShell().run(writeCommand)
            assertTrue(maximumResult.stderr, maximumResult.isSuccess)
            assertTrue("MAXIMUM should reach the Root shell", process.writtenLines.drop(linesAfterProbe).any { it.contains(writeCommand) })
        } finally {
            manager.release()
            auditFile.delete()
        }
    }

    @Test fun diagnosticUsesOnlyApprovedPresetAndRevokesWithoutRestart() = runBlocking {
        val (root, process) = rootShellWithFakeProcess(1500)
        process.autoRespond = true
        val manager = PrivilegeManager(app, rootShell = root)
        try {
            prefs.rootChannel = RootChannel.STRICT
            assertTrue(manager.refresh().rootAvailable)
            val registry = com.example.myapplication.agent.AgentToolRegistry(app, prefs,
                com.example.myapplication.agent.PrivilegeShellRunner(manager))
            assertTrue(registry.activeDefinitions().any { it.name == "root_diagnose" })
            val call = com.example.myapplication.agent.ToolCall("r", "root_diagnose",
                """{"check":"memory","command":"ignored"}""")
            val receipt = registry.executeTool(call)
            assertFalse(receipt.output, receipt.isError)
            assertEquals("ROOT", JSONObject(receipt.output).getString("backend"))
            assertTrue(process.writtenLines.any { it.contains("cat /proc/meminfo") })
            assertFalse(process.writtenLines.any { it.contains("ignored") })
            prefs.toolRulesJson = """{"run_shell":"deny"}"""
            assertTrue(registry.executeTool(call).isError)
            prefs.toolRulesJson = "{}"
            prefs.rootChannel = RootChannel.OFF
            assertFalse(registry.activeDefinitions().any { it.name == "root_diagnose" })
            assertTrue(registry.executeTool(call).isError)
        } finally {
            manager.release()
        }
    }

    @Test fun privilegedActionLeavesOnlyMetadataOnDisk() = runBlocking {
        val (root, process) = rootShellWithFakeProcess(1500)
        process.autoRespond = true
        val manager = PrivilegeManager(app, rootShell = root)
        try {
            prefs.rootChannel = RootChannel.MAXIMUM
            assertTrue(manager.refresh().rootAvailable)
            assertTrue(manager.activeShell().run("echo private-example").isSuccess)
            val file = File(app.filesDir, "audit.jsonl")
            assertTrue("没有 Root 回执", file.isFile)
            val lines = file.readLines()
            assertFalse(lines.any { "private-example" in it || "uid=0" in it })
            val result = JSONObject(lines.last())
            assertEquals("ROOT", result.getString("backend"))
            assertEquals("SAFE", result.getString("risk"))
            assertEquals(0, result.getInt("exitCode"))
        } finally {
            manager.release()
        }
    }
}
