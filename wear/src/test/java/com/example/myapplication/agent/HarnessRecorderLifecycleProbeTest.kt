package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.runtime.AgentRunIdentity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HarnessRecorderLifecycleProbeTest {
    @Test
    fun missingKeyPersistsTheSameRunEvents() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = AgentPreferences(FakeSharedPreferences()).apply { apiKey = "" }
        val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
        val identity = AgentRunIdentity.create(ownerEpoch = 77L)
        dispatcher.executeUserPrompt("probe", runIdentity = identity) {}
        val page = RuntimeDependencies.from(app).harnessEventStore.readRun(identity.runId).getOrThrow()
        assertEquals(listOf(1L, 2L), page.events.map { it.event.sequence })
        assertTrue(page.events.all { it.event.ownerEpoch == 77L })
    }
}
