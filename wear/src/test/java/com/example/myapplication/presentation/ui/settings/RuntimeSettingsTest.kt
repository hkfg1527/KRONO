package com.example.myapplication.presentation.ui.settings

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.R
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.net.DiagnosticId
import com.example.myapplication.agent.net.NetworkDiagnosisStore
import com.example.myapplication.agent.profile.ExecutionProfile
import com.example.myapplication.agent.toolbox.ReminderReceiver
import com.example.myapplication.agent.toolbox.ReminderStore
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN")
class RuntimeSettingsTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val store get() = SettingsStore(context)

    @Before
    @After
    fun reset() = AgentPreferences(context).resetAll()

    private fun row(name: String): SettingItem {
        val item = buildSettingsSections(store.snapshot()).allItems().singleOrNull { it.key.name == name }
        assertNotNull("缺少设置项 $name", item)
        return item!!
    }

    @Test
    fun standardModeDoesNotOfferDetachedOrEnableExtensionsWithoutRoot() {
        val mode = row("RUNTIME_MODE")
        assertEquals(listOf("STANDARD"), (mode.control as SettingControl.Choice).options.map { it.value })
        store.applyChoice(mode.key, "DETACHED")
        assertEquals("STANDARD", (row("RUNTIME_MODE").control as SettingControl.Choice).current)
        val root = row("ROOT_CHANNEL").control as SettingControl.Choice
        assertEquals("OFF", root.current)
        assertEquals(listOf("OFF", "STRICT", "MAXIMUM"), root.options.map { it.value })
        for (name in listOf("PYTHON_EXTENSION", "CLI_EXTENSION")) {
            val extension = row(name)
            assertFalse(name, extension.enabled)
            store.applyToggle(extension.key, true)
            assertFalse(name, (row(name).control as SettingControl.Toggle).on)
        }
    }

    @Test fun rootAloneDoesNotProveAnExtensionIsInstalled() {
        val runtime = RuntimeSettings(rootChannel = com.example.myapplication.agent.RootChannel.STRICT,
            rootAvailable = true, cliExtensionEnabled = true, pythonExtensionEnabled = true,
            runtimeMode = com.example.myapplication.agent.RuntimeMode.DETACHED)
        val rows = buildSettingsSections(store.snapshot().copy(runtime = runtime)).allItems()
        val modes = rows.single { it.key == SettingsKey.RUNTIME_MODE }.control as SettingControl.Choice
        assertEquals(listOf("STANDARD"), modes.options.map { it.value })
        assertEquals("STANDARD", modes.current)
        for (key in listOf(SettingsKey.PYTHON_EXTENSION, SettingsKey.CLI_EXTENSION)) {
            val item = rows.single { it.key == key }
            assertFalse(item.enabled)
            assertFalse((item.control as SettingControl.Toggle).on)
        }
    }

    @Test fun rootChoicePersistsAndOffRevokesDetachedMode() {
        val key = row("ROOT_CHANNEL").key
        for (channel in listOf("STRICT", "MAXIMUM")) {
            store.applyChoice(key, channel)
            assertEquals(channel, (row("ROOT_CHANNEL").control as SettingControl.Choice).current)
        }
        AgentPreferences(context).runtimeMode = com.example.myapplication.agent.RuntimeMode.DETACHED
        store.applyChoice(key, "OFF")
        assertEquals("OFF", AgentPreferences(context).rootChannel.name)
        assertEquals("STANDARD", AgentPreferences(context).runtimeMode.name)
    }

    @Test
    fun taskNotificationSwitchIsOptInAndRoundTrips() {
        val toggle = row("BACKGROUND_TASKS")
        assertFalse((toggle.control as SettingControl.Toggle).on)
        store.applyToggle(toggle.key, true)
        assertTrue((row("BACKGROUND_TASKS").control as SettingControl.Toggle).on)
        store.applyToggle(toggle.key, false)
        assertFalse((row("BACKGROUND_TASKS").control as SettingControl.Toggle).on)
    }

    @Test
    fun executionProfileIsSharedChoiceAndPersistsAcrossStoreRecreation() {
        val item = row("EXECUTION_PROFILE")
        val choice = item.control as SettingControl.Choice
        assertEquals(ExecutionProfile.entries.map { it.storageId }, choice.options.map { it.value })
        assertEquals(ExecutionProfile.BALANCED.storageId, choice.current)

        store.applyChoice(SettingsKey.EXECUTION_PROFILE, ExecutionProfile.FRONTIER.storageId)
        val recreated = SettingsStore(context)
        val persisted = recreated.snapshot()
        assertEquals(ExecutionProfile.FRONTIER, persisted.executionProfile)
        assertEquals(
            ExecutionProfile.FRONTIER.storageId,
            (buildSettingsSections(persisted).allItems().single { it.key == SettingsKey.EXECUTION_PROFILE }
                .control as SettingControl.Choice).current,
        )

        // Unknown input cannot silently switch the user's manual profile.
        recreated.applyChoice(SettingsKey.EXECUTION_PROFILE, "DOES_NOT_EXIST")
        assertEquals(ExecutionProfile.FRONTIER, SettingsStore(context).snapshot().executionProfile)
    }

    @Test
    fun proactiveProfileDoesNotOfferAnInactiveToggle() {
        val item = row("PROACTIVE_PROFILE")
        assertFalse(item.enabled)
        assertFalse((item.control as SettingControl.Toggle).on)
        store.applyToggle(item.key, true)
        assertFalse((row("PROACTIVE_PROFILE").control as SettingControl.Toggle).on)
    }

    @Test
    fun promptPresetSelectionRejectsUnknownIdsButAllowsExplicitClear() {
        val prefs = AgentPreferences(context)
        prefs.promptPresetsJson = """[{"id":"brief","name":"简练","prompt":"三句内回复"}]"""

        store.applyChoice(SettingsKey.ACTIVE_PROMPT_PRESET, "brief")
        assertEquals("brief", prefs.activePromptPresetId)
        assertEquals("新 SettingsStore 应读回已保存的预设", "brief", store.snapshot().activePromptPresetId)
        store.applyChoice(SettingsKey.ACTIVE_PROMPT_PRESET, "missing")
        assertEquals("未知预设不得覆盖当前有效选择", "brief", prefs.activePromptPresetId)
        assertEquals("重建后的 SettingsStore 应保留有效选择", "brief", store.snapshot().activePromptPresetId)

        store.applyChoice(SettingsKey.ACTIVE_PROMPT_PRESET, "")
        assertEquals("空 ID 是显式取消选择", "", prefs.activePromptPresetId)
        assertEquals("重建后的 SettingsStore 应读回显式取消", "", store.snapshot().activePromptPresetId)
    }

    @Test fun toolboxSwitchesHideAndBlockDisabledTools() {
        val registry = com.example.myapplication.agent.AgentToolRegistry(context, AgentPreferences(context))
        for ((name, tool) in mapOf("TOOL_PERSONAL" to "personal", "TOOL_WORKSPACE" to "fs.read",
            "TOOL_PLANNING" to "plan", "TOOL_MONITOR" to "monitor")) {
            val setting = row(name)
            assertTrue(registry.activeDefinitions().any { it.name == tool })
            store.applyToggle(setting.key, false)
            assertFalse(registry.activeDefinitions().any { it.name == tool })
            val result = kotlinx.coroutines.runBlocking {
                registry.executeTool(com.example.myapplication.agent.ToolCall("disabled", tool, """{"action":"list"}"""))
            }
            assertEquals("tool_denied", org.json.JSONObject(result.output).getString("error_type"))
            store.applyToggle(setting.key, true)
            assertTrue(registry.activeDefinitions().any { it.name == tool })
        }
    }

    @Test
    fun taskBudgetsAreBoundedAndPersisted() {
        val bounds = mapOf(
            "MAX_CONCURRENT_TASKS" to Triple(1, 1, 3),
            "MODEL_CALL_BUDGET" to Triple(8, 1, 32),
            "MODEL_REPEAT_LIMIT" to Triple(3, 1, 5),
            "MODEL_RUN_TIMEOUT_SECONDS" to Triple(120, 30, 600),
        )
        for ((name, range) in bounds) {
            val (initial, min, max) = range
            val item = row(name)
            val control = item.control as SettingControl.Number
            assertEquals(initial.toFloat(), control.value)
            assertEquals(min.toFloat(), control.min)
            assertEquals(max.toFloat(), control.max)
            store.applyNumber(item.key, -1f)
            assertEquals(min.toFloat(), (row(name).control as SettingControl.Number).value)
            store.applyNumber(item.key, 9999f)
            assertEquals(max.toFloat(), (row(name).control as SettingControl.Number).value)
        }
    }

    @Test
    fun aboutIsASeparatePageRatherThanAConsoleCredentialCopy() {
        val about = row("ABOUT")
        assertEquals("关于", context.getString(about.titleRes))
        assertEquals("about", (about.control as SettingControl.Action).actionId)
    }

    @Test
    fun actionStatusLabelsReflectPersistedRemindersNetDiagAndArtifacts() {
        val reminderPrefs = context.getSharedPreferences(ReminderStore.PREFS_NAME, Context.MODE_PRIVATE)
        val netDiagPrefs = context.getSharedPreferences("network_diagnostics", Context.MODE_PRIVATE)
        val artifactsDir = File(context.filesDir, "owner-artifacts")
        reminderPrefs.edit().clear().commit()
        netDiagPrefs.edit().clear().commit()
        artifactsDir.deleteRecursively()
        try {
            val emptySnap = store.snapshot()
            assertEquals("", emptySnap.remindersStatus)
            assertEquals("", emptySnap.netDiagStatus)
            assertEquals("", emptySnap.ownerArtifactsStatus)

            val reminderStore = ReminderReceiver.createReminderStore(context)
            reminderStore.add(
                title = "Stand up",
                dueAtMs = System.currentTimeMillis() + 600_000L,
                zoneId = "UTC",
            )
            NetworkDiagnosisStore(context).save(issues = 2, ranAtMillis = System.currentTimeMillis())
            val archived = RuntimeDependencies.from(context).ownerArtifacts.retain(
                name = "note.txt",
                bytes = "ok".toByteArray(Charsets.UTF_8),
            ) { publish ->
                publish()
                true
            }
            assertTrue(archived.bytes == 2)

            val freshStore = SettingsStore(context)
            val sections = buildSettingsSections(freshStore.snapshot())
            val remindersLabel = (sections.itemOf(SettingsKey.REMINDERS_MANAGE)!!.control as SettingControl.Action).statusLabel
            val netDiagLabel = (sections.itemOf(SettingsKey.NET_DIAG)!!.control as SettingControl.Action).statusLabel
            val artifactsLabel = (sections.itemOf(SettingsKey.OWNER_ARTIFACTS)!!.control as SettingControl.Action).statusLabel

            assertEquals("1", remindersLabel)
            assertEquals(context.getString(R.string.settings_net_diag_issues, 2, DiagnosticId.entries.size), netDiagLabel)
            assertEquals("1", artifactsLabel)
        } finally {
            reminderPrefs.edit().clear().commit()
            netDiagPrefs.edit().clear().commit()
            artifactsDir.deleteRecursively()
        }
    }
}
