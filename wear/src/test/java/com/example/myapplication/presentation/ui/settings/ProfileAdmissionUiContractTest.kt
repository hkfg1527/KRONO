package com.example.myapplication.presentation.ui.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.profile.ExecutionProfile
import com.example.myapplication.agent.profile.ProfileAdmission
import com.example.myapplication.agent.profile.ProfileAdmissionMode
import com.example.myapplication.agent.profile.ProfileAdmissionReason
import com.example.myapplication.agent.profile.ProfileSnapshot
import com.example.myapplication.readProjectFile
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

/**
 * The settings snapshot is the only safe read model for M3E and terminal surfaces.
 * Protect the contract that it carries a freshly observed profile admission snapshot;
 * this must never become a UI-only copy of the selected profile.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN")
class ProfileAdmissionUiContractTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Before
    @After
    fun reset() = AgentPreferences(context).resetAll()

    @Test
    fun settingsSnapshotCarriesProfileAdmissionObservation() {
        val source = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/SettingsStore.kt")
        assertTrue(
            "SettingsStore.snapshot must expose the read-only profile admission observation",
            source.contains("executionProfileSnapshot = this.executionProfileSnapshot()"),
        )
    }

    @Test
    fun settingsStoreExposesFreshNextRunPreviewWithoutChangingChoice() {
        val store = SettingsStore(context)
        store.applyChoice(SettingsKey.EXECUTION_PROFILE, ExecutionProfile.FRONTIER.storageId)
        val observed = store.snapshot()
        assertEquals(ExecutionProfile.FRONTIER, observed.executionProfile)
        val snapshot = observed.executionProfileSnapshot
        assertNotNull(snapshot)
        assertEquals(ExecutionProfile.FRONTIER, snapshot!!.profile)
        assertFalse(snapshot.frontierMechanismsEnabled)

        store.applyChoice(SettingsKey.EXECUTION_PROFILE, ExecutionProfile.LITE.storageId)
        assertEquals(ExecutionProfile.FRONTIER, snapshot.profile)
        assertEquals(ExecutionProfile.LITE, store.snapshot().executionProfileSnapshot!!.profile)
    }

    @Test
    fun sharedRuntimeRowCarriesReadOnlyAdmissionAndLimitsEvenWhenBlocked() {
        val input = ProfileSnapshot(
            profile = ExecutionProfile.LAB,
            strategyVersion = "stable-v0",
            maxModelAttempts = 11,
            maxToolAttempts = 7,
            maxParallelTools = 0,
            maxCandidateBranches = 0,
            maxSearchDepth = 0,
            frontierMechanismsEnabled = false,
            admission = ProfileAdmission(ProfileAdmissionMode.BLOCKED, ProfileAdmissionReason.INSUFFICIENT_MEMORY),
        )
        val values = SettingsStore(context).snapshot().copy(
            executionProfile = ExecutionProfile.LAB,
            executionProfileSnapshot = input,
        )
        val item = buildSettingsSections(values).allItems().single { it.key == SettingsKey.EXECUTION_PROFILE }
        val shown = item.profileSnapshotPresentation!!
        assertTrue("resource rejection must not disable manual profile choice", item.enabled)
        assertEquals(ProfileSnapshotScope.NEXT_RUN_PREVIEW, shown.scope)
        assertEquals(ExecutionProfile.LAB, shown.profile)
        assertEquals(ProfileAdmissionMode.BLOCKED, shown.admissionMode)
        assertEquals(ProfileAdmissionReason.INSUFFICIENT_MEMORY, shown.admissionReason)
        assertEquals(11, shown.maxModelAttempts)
        assertEquals(7, shown.maxToolAttempts)
        assertEquals(0, shown.maxParallelTools)
        assertEquals(ExecutionProfile.LAB.storageId, (item.control as SettingControl.Choice).current)
    }

    @Test
    fun absentObservationNeverSynthesizesReadyAdmission() {
        val values = SettingsStore(context).snapshot().copy(executionProfileSnapshot = null)
        val item = buildSettingsSections(values).allItems().single { it.key == SettingsKey.EXECUTION_PROFILE }
        assertNull(item.profileSnapshotPresentation)
    }
}
