package com.example.myapplication.presentation.ui.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.ProviderProfile
import com.example.myapplication.agent.ProviderProfileBook
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.RuntimeMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidOwnerModelAdmissionR6Test {
    @Test fun liveSettingsDriveActualOwnerChoicesAndUnconfirmedStartIsRefused() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val preferences = RuntimeDependencies.from(app).preferences
        val profiles = listOf(profile("first"), profile("second"), profile("main"))
        preferences.runtimeMode = RuntimeMode.STANDARD
        preferences.saveProviderProfiles(ProviderProfileBook(profiles))
        assertNotNull(preferences.applyProviderProfile("main"))
        preferences.modelCallBudget = 3
        preferences.requestRetries = 0

        val operations = AndroidOwnerOperations(app, backgroundScope)
        val options = operations.modelChoices()
        val main = checkNotNull(options.main)
        assertEquals("main", main.id)
        assertEquals(0, options.retries)
        assertEquals(3, options.callBudget)
        assertEquals(3, options.maximum(rounds = 1, synthesize = true))
        val session = checkNotNull(options.session)
        val selected = OwnerAction.Models(session, "fixture",
            options.available.first { it.id == "first" },
            options.available.first { it.id == "second" },
            synthesizer = main, maxCalls = 3, retries = 0)
        assertTrue(options.accepts(selected))

        // No actual task is accepted by this test and no provider is called. The raw overload is
        // not permitted, and changing the live primary route invalidates previously shown options.
        assertEquals(OwnerOutcome.Refused, operations.startModelTask(selected))
        preferences.modelName = "unsaved-model"
        assertNull(operations.modelChoices().main)
        val runner = OwnerActionRunner(operations)
        val permit = OwnerActionPermit.confirm(selected)
        assertEquals(OwnerOutcome.Refused, runner.run(permit))
        assertEquals(OwnerOutcome.Refused, runner.run(permit))
    }

    private fun profile(id: String) = ProviderProfile(
        id = id, name = id, baseUrl = "https://127.0.0.1:1/v1",
        apiKey = "synthetic-fixture-only", modelName = "fixture-" + id,
    )
}
