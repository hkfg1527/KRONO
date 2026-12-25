package com.example.myapplication.agent

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.remote.ConsoleBridge
import com.example.myapplication.agent.runtime.TaskCheckpointStatus
import com.example.myapplication.agent.runtime.TaskCheckpointStore
import com.example.myapplication.presentation.ui.settings.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RuntimeDependenciesTest {
    // Record actual Android store opens while keeping the real storage and business objects.
    private class App : ContextWrapper(ApplicationProvider.getApplicationContext<Application>()) {
        val opens = ConcurrentHashMap<String, Int>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            opens.merge(name, 1, Int::plus)
            return super.getSharedPreferences(name, mode)
        }
    }

    @Test fun backgroundTaskSeesCurrentUiBindingIncludingDetach() {
        val owner = RuntimeDependencies.from(App())
        val task = owner.createTaskRegistry()
        assertEquals(null, task.onLaunchIntent)
        assertEquals(null, task.onPowerModeChange)
        assertEquals(null, task.onMatrixDensityChange)
        var launches = 0
        owner.uiToolRegistry.onLaunchIntent = { launches++; null }
        assertEquals(null, task.onLaunchIntent!!.invoke(android.content.Intent()))
        assertEquals(1, launches)
        owner.uiToolRegistry.onLaunchIntent = null
        assertEquals(null, task.onLaunchIntent)
    }

    @Test fun consoleRestartsAndSettingsUseOnePreferencesOwner() {
        val app = App()
        repeat(2) {
            ConsoleBridge.buildApi(ContextWrapper(app)) { 8080 }
            SettingsStore(ContextWrapper(app))
        }
        assertEquals(1, app.opens[AgentPreferences.PreferencesName])
    }

    @Test fun consoleAndChatShareOneMemoryOwnerAcrossRecreation() {
        val app = App()
        val prefs = AgentPreferences(app)
        repeat(2) {
            ConsoleBridge.buildApi(app) { 8080 }
            AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
        }
        assertEquals(1, app.opens["wear_agent_memory"])
    }

    @Test fun applicationRuntimeOwnsOneAuditStore() {
        val app = App()
        val owner = RuntimeDependencies.from(app)
        assertSame(owner.auditLogStore, RuntimeDependencies.from(ContextWrapper(app)).auditLogStore)
    }

    @Test fun releasingServiceOwnerJournalAdvancesGenerationForSameProcessRecreation() {
        val owner = RuntimeDependencies.from(App())
        val first = owner.openIpcReceiptJournalForOwner()

        owner.releaseIpcReceiptJournalForOwner(first)

        val second = owner.openIpcReceiptJournalForOwner()
        assertNotSame(first, second)
        assertNotEquals(first.ownerGeneration, second.ownerGeneration)
    }

    @Test fun dispatcherBindsTheApplicationAuditStoreToItsToolRegistry() = runBlocking {
        val app = App()
        val preferences = AgentPreferences(app)
        val registry = AgentToolRegistry(app, preferences)
        AgentDispatcher(app, registry, preferences)

        val result = registry.executeTool(
            ToolCall(
                id = "runtime-audit",
                name = "fs.write",
                arguments = """{"path":"runtime-audit.txt","content":"private value"}"""
            )
        )

        assertFalse(result.isError)
        val records = RuntimeDependencies.from(app).auditLogStore.readAll().getOrThrow()
        assertEquals(listOf("fs.write", "fs.write"), records.map { it.toolName })
        assertEquals(listOf(AuditOutcome.STARTED, AuditOutcome.SUCCEEDED), records.map { it.outcome })
        assertFalse(File(app.filesDir, "audit.jsonl").readText().contains("private value"))
    }

    @Test fun productionRuntimePersistsTerminalCheckpoint() = runBlocking {
        val app = App()
        val owner = RuntimeDependencies.from(app)
        owner.preferences.apiKey = ""
        val runtime = owner.newRuntime(hostForeground = false)
        try {
            val sessionId = runtime.state.value.activeSessionId
            assertTrue(runtime.startTask(sessionId, "checkpoint wiring"))
            withTimeout(5_000L) {
                while (runtime.state.value.tasks[sessionId]?.agentState?.isFinished != true) delay(5L)
            }

            val checkpoint = TaskCheckpointStore(File(app.filesDir, "task-checkpoints.tsv")).load(sessionId)
            assertEquals(TaskCheckpointStatus.FAILED, checkpoint?.status)
            assertEquals("failed", checkpoint?.detailCode)
        } finally {
            runtime.shutdown()
        }
    }
}
