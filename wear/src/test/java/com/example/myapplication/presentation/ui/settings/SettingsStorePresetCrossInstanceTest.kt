package com.example.myapplication.presentation.ui.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN")
class SettingsStorePresetCrossInstanceTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Before
    @After
    fun reset() = AgentPreferences(context).resetAll()

    @Test
    fun preexistingReaderObservesValidSelectionUnknownRejectionAndExplicitClear() {
        val prefs = AgentPreferences(context)
        prefs.promptPresetsJson = """[{"id":"brief","name":"简练","prompt":"三句内回复"}]"""
        prefs.activePromptPresetId = ""

        // Keep both repositories alive across the writes. The previous RuntimeSettingsTest
        // recreated its SettingsStore through a getter for each read; this checks a reader
        // instance created before the mutation and asks it to build a fresh snapshot later.
        val writer = SettingsStore(context)
        val existingReader = SettingsStore(context)
        assertEquals("", existingReader.snapshot().activePromptPresetId)

        writer.applyChoice(SettingsKey.ACTIVE_PROMPT_PRESET, "brief")
        assertEquals("brief", existingReader.snapshot().activePromptPresetId)

        writer.applyChoice(SettingsKey.ACTIVE_PROMPT_PRESET, "missing")
        assertEquals("brief", prefs.activePromptPresetId)
        assertEquals("brief", existingReader.snapshot().activePromptPresetId)

        writer.applyChoice(SettingsKey.ACTIVE_PROMPT_PRESET, "")
        assertEquals("", existingReader.snapshot().activePromptPresetId)
    }
}
