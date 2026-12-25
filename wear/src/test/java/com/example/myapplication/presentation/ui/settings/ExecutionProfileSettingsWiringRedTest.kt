package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B01 regression guard: the manually selected execution profile must remain a
 * real settings value backed by the same durable policy store used for new runs.
 * The production wiring is now present; this guard protects the shared
 * SettingsStore/M3E/terminal contract from regressing to a UI-only mode.
 */
class ExecutionProfileSettingsWiringRedTest {
    private val spec = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/SettingsSpec.kt")
    private val store = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/SettingsStore.kt")

    @Test
    fun settingsSpecMustExposeManualExecutionProfile() {
        assertTrue(
            "B01 requires one shared SettingsKey and runtime row for the six manual profiles",
            spec.contains("EXECUTION_PROFILE") &&
                spec.contains("ExecutionProfile") &&
                spec.contains("ProfileSnapshot"),
        )
    }

    @Test
    fun settingsStoreMustPersistProfileThroughPolicyStore() {
        assertTrue(
            "B01 must write through ProfilePolicyStore, not invent a UI-only mode",
            store.contains("ProfilePolicyStore") &&
                store.contains("snapshotForRun") &&
                store.contains("selectProfile"),
        )
    }
}
