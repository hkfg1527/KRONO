package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.broker.ControlledModelChannel
import com.example.myapplication.agent.broker.TaskModelOptIn
import com.example.myapplication.agent.broker.UpstreamResult
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.workspace.TaskWorkspaceStore
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Full runtime/dispatcher ownership integration; only the upstream is an injected local fixture. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ControlledTaskRuntimeIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun deletingAcceptedTaskRevokesBrokerBeforeWorkspaceIsReleasedAndCannotReplayPermit() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val profile = ProviderProfile("fixture", "Fixture", "https://fixture.invalid/v1", "synthetic-only", "fixture-model")
        val prefs = AgentPreferences(FakeSharedPreferences()).apply {
            wifiOnlyRequests = false
            requestRetries = 0
            saveProviderProfiles(ProviderProfileBook(listOf(profile), profile.id))
        }
        val root = temporary.newFolder()
        val entered = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        val workerPort = CompletableDeferred<ControlledModelChannel>()
        val startedCalls = AtomicInteger()
        val owner = AgentRuntime(null, {
            AgentRepository(AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs,
                RuntimeDependencies.from(app).privilege) { _, _, _, _, attempt ->
                attempt.attach(Closeable { disconnected.complete(Unit) })
                attempt.markDispatched()
                startedCalls.incrementAndGet()
                entered.complete(Unit)
                disconnected.await()
                attempt.check()
                UpstreamResult(200, "never return a late response")
            }, prefs)
        }, taskWorkspaces = TaskWorkspaceStore(root, freeBytes = { Long.MAX_VALUE }))
        val request = """{"model":"fixture","messages":[{"role":"user","content":"synthetic request"}]}"""
        val permit = TaskModelOptIn(setOf(profile.id), controlledWorker = { workspace, port ->
            workerPort.complete(port)
            workspace.writeArtifact("fixture.txt", "test artifact".encodeToByteArray())
            check(port.request(1, request).status != 200)
        })
        try {
            val id = owner.state.value.activeSessionId
            assertTrue(owner.startTaskWithModels(id, "confirmed only in native code", permit))
            withTimeout(8_000) { entered.await() }
            val folder = File(root, "task-workspaces-v1")
            assertEquals(1, folder.listFiles()?.count { it.isDirectory })
            owner.deleteSession(id)
            withTimeout(8_000) {
                disconnected.await()
                while (folder.listFiles()?.any { it.isDirectory } == true) delay(10)
            }
            assertEquals(401, (workerPort.await()).request(2, request).status)
            assertEquals(1, startedCalls.get())
            assertFalse(owner.startTaskWithModels(owner.state.value.activeSessionId, "same permit", permit))
            assertFalse(owner.state.value.sessions.any { it.id == id })
        } finally {
            disconnected.complete(Unit)
            owner.shutdown()
        }
    }
}
