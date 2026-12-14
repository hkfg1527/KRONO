package com.example.myapplication.presentation.ui.settings

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ModelConfig
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.ProviderProfile
import com.example.myapplication.agent.ProviderProfileBook
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.contract.AgentMemory
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsModelAndMemoryFlowTest {

    private lateinit var context: Context
    private lateinit var store: SettingsStore

    @Test fun readingOptionsPersistAndFoldOnlyAppliesToAutoExpansion() {
        val original = store.snapshot()
        assertTrue(original.followReply && original.autoExpandThought && original.foldThought)
        assertEquals(3, original.barHideSeconds)
        store.applyToggle(SettingsKey.AUTO_EXPAND_THOUGHT, false)
        store.applyToggle(SettingsKey.FOLLOW_REPLY, false)
        store.applyNumber(SettingsKey.BAR_HIDE_SECONDS, 5f)
        val updated = store.snapshot()
        assertFalse(updated.autoExpandThought)
        assertFalse(updated.followReply)
        assertFalse(buildSettingsSections(updated).itemOf(SettingsKey.FOLD_THOUGHT)!!.enabled)
        assertEquals(5_000L, AgentPreferences(context).bottomBarAutoHideMs)
        store.applyNumber(SettingsKey.BAR_HIDE_SECONDS, 10f)
        assertEquals(8, store.snapshot().barHideSeconds)
        store.applyToggle(SettingsKey.AUTO_EXPAND_THOUGHT, true)
        store.applyToggle(SettingsKey.FOLD_THOUGHT, false)
        assertFalse(store.snapshot().foldThought)
    }

    @Test
    fun replayKeepsTheFirstViewingCredit() {
        val prefs = AgentPreferences(context)
        assertFalse(prefs.hasWatchedIntro)
        prefs.hasCompletedOnboarding = true
        assertTrue(store.replayOnboarding())
        assertFalse(prefs.hasCompletedOnboarding)
        assertTrue(AgentPreferences(context).hasWatchedIntro)
    }

    @Test
    fun reviewChoicesPersistWithoutChangingTheSandbox() {
        val prefs = AgentPreferences(context)
        val sandbox = prefs.sandboxLevel
        val tools = buildSettingsSections(store.snapshot()).first { it.id == SettingsSectionId.TOOLS }
        val modes = tools.items.firstOrNull { it.key.name == "SECURITY_MODE" }
        assertNotNull(modes)
        val choice = modes!!.control as SettingControl.Choice
        assertEquals(listOf("NOVICE", "STANDARD", "EXPERT"), choice.options.map { it.value })
        for (mode in listOf("EXPERT", "NOVICE", "invalid")) {
            store.applyChoice(modes.key, mode)
            assertEquals(if (mode == "invalid") "NOVICE" else mode, AgentPreferences(context).securityMode.name)
        }
        val policy = tools.items.first { it.key.name == "APPROVAL_POLICY" }
        store.applyChoice(policy.key, "ALWAYS")
        assertEquals("ALWAYS", prefs.toolApprovalPolicy.name)
        assertEquals(sandbox, prefs.sandboxLevel)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        AgentPreferences(context).resetAll()
        AgentMemory(context).clearLongTermMemory()
        context.getSharedPreferences(AppearanceStore.FileName, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        WearAppearance.reset()
        AppearanceBootstrap.reset()
        store = SettingsStore(context)
    }

    @After
    fun tearDown() {
        AgentPreferences(context).resetAll()
        AgentMemory(context).clearLongTermMemory()
        context.getSharedPreferences(AppearanceStore.FileName, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        WearAppearance.reset()
        AppearanceBootstrap.reset()
    }

    @Test
    fun saveModelConfigPersistsCapabilitiesAndOverridesPerModel() {
        store.saveModelConfig(
            ModelConfig(
                id = "gpt-4o-custom",
                supportsToolCall = false,
                supportsVision = true,
                supportsThinking = true,
                temperatureOverride = 0.25,
                topPOverride = 0.8,
                reasoningEffortOverride = ReasoningEffort.HIGH,
            )
        )
        store.saveModelConfig(
            ModelConfig(
                id = "deepseek-chat",
                supportsToolCall = true,
                supportsVision = false,
                supportsThinking = false,
            )
        )

        val persisted = ModelConfigCodec.decode(AgentPreferences(context).modelConfigsJson)
        val savedCustom = persisted.findById("gpt-4o-custom")
        assertNotNull("单模型配置必须落盘到 modelConfigsJson", savedCustom)
        assertEquals(false, savedCustom!!.supportsToolCall)
        assertEquals(true, savedCustom.supportsVision)
        assertEquals(true, savedCustom.supportsThinking)
        assertEquals(ReasoningEffort.HIGH, savedCustom.reasoningEffortOverride)
        assertEquals(0.25, savedCustom.temperatureOverride!!, 1e-4)
        assertEquals(0.8, savedCustom.topPOverride!!, 1e-4)

        store.applyChoice(SettingsKey.MODEL, "gpt-4o-custom")
        val snapCustom = store.snapshot()
        assertFalse(snapCustom.modelSupportsToolCall)
        assertTrue(snapCustom.modelSupportsVision)
        assertTrue(snapCustom.modelSupportsThinking)
        assertEquals(ReasoningEffort.HIGH, snapCustom.modelReasoningEffort)
        assertEquals(0.25f, snapCustom.modelTempOverride!!, 1e-4f)
        assertEquals(0.8f, snapCustom.modelTopPOverride!!, 1e-4f)

        store.applyChoice(SettingsKey.MODEL, "deepseek-chat")
        val snapDeepSeek = store.snapshot()
        assertTrue(snapDeepSeek.modelSupportsToolCall)
        assertFalse(snapDeepSeek.modelSupportsVision)
        assertFalse(snapDeepSeek.modelSupportsThinking)
        assertNotNull("切换其他模型不得覆盖前一个模型的配置", persisted.findById("gpt-4o-custom"))
    }

    @Test
    fun addCustomModelMergesIntoModelOptionsWithoutDuplicatesOrBlanks() {
        AgentPreferences(context).cachedRemoteModels = "deepseek-chat,deepseek-reasoner"

        assertTrue(store.addCustomModel("qwen-max-custom"))
        val afterAdd = store.snapshot().modelOptions
        assertTrue(afterAdd.contains("deepseek-chat"))
        assertTrue(afterAdd.contains("deepseek-reasoner"))
        assertTrue(afterAdd.contains("qwen-max-custom"))

        assertFalse("空白模型名必须拒绝", store.addCustomModel("   "))
        store.addCustomModel("QWEN-MAX-CUSTOM")
        val deduped = store.snapshot().modelOptions
        assertEquals(
            1,
            deduped.count { it.equals("qwen-max-custom", ignoreCase = true) },
        )
    }

    @Test
    fun fetchRemoteModelsUpdatesCatalogAndMarksRemoteSource() = runBlocking {
        val fetcher = ModelCatalogFetcher(
            transport = ModelListTransport { _, _, _ ->
                ModelListResponse(
                    status = 200,
                    contentType = "application/json",
                    body = """{"data":[{"id":"remote-alpha"},{"id":"remote-beta"}]}""",
                )
            }
        )

        val outcome = store.fetchRemoteModels(fetcher)
        assertTrue("合法远端响应必须返回 Success", outcome is ModelFetchOutcome.Success)
        assertTrue(AgentPreferences(context).modelCatalogFromRemote)
        val options = store.snapshot().modelOptions
        assertTrue(options.contains("remote-alpha"))
        assertTrue(options.contains("remote-beta"))
    }

    @Test
    fun applyProviderProfileSwitchesEndpointCredentialsAndModel() {
        val prefs = AgentPreferences(context)
        prefs.saveProviderProfiles(
            ProviderProfileBook(
                profiles = listOf(
                    ProviderProfile(
                        id = "p1",
                        name = "Primary",
                        baseUrl = "https://p1.example.com",
                        apiKey = "sk-p1",
                        modelName = "p1-model",
                    ),
                    ProviderProfile(
                        id = "p2",
                        name = "Backup",
                        baseUrl = "https://p2.example.com",
                        apiKey = "sk-p2",
                        modelName = "p2-model",
                    ),
                ),
                activeProfileId = "p1",
            )
        )

        assertTrue(store.applyProviderProfile("p2"))
        assertEquals("https://p2.example.com", prefs.baseUrl)
        assertEquals("sk-p2", prefs.apiKey)
        assertEquals("p2-model", prefs.modelName)
        assertEquals("p2", store.snapshot().activeProviderProfileId)
    }

    @Test
    fun accentPresetMonetClearsOverrideAndFontScaleUpdatesAppearance() {
        store.applyChoice(SettingsKey.ACCENT_PRESET, AccentPreset.VIOLET.name)
        assertEquals(AccentPreset.VIOLET.color, WearAppearance.accentOverride)
        assertEquals(AccentPreset.VIOLET.color, AppearanceStore.of(context).accent())
        assertEquals(AccentPreset.VIOLET.name, store.snapshot().accentPreset)

        store.applyChoice(SettingsKey.ACCENT_PRESET, "MONET")
        assertNull("选择 MONET 必须清除强调色覆盖", WearAppearance.accentOverride)
        assertNull("持久化存储中的强调色覆盖也必须清除", AppearanceStore.of(context).accent())
        assertEquals("MONET", store.snapshot().accentPreset)

        store.applyChoice(SettingsKey.FONT_SCALE, FontScaleTier.LARGE.name)
        assertEquals(FontScaleTier.LARGE.scale, WearAppearance.fontScale, 1e-4f)
        assertEquals(FontScaleTier.LARGE, store.snapshot().fontScaleTier)
    }

    @Test
    fun memoryCrudAndClearOnlyMemoryPreservesConnectionSettings() {
        val prefs = AgentPreferences(context)
        prefs.baseUrl = "https://keep.example.com/v1"
        prefs.apiKey = "sk-keep-999"
        prefs.modelName = "keep-model"

        val added = store.addMemoryEntry("User lives in Shanghai")
        assertNotNull(added)
        assertEquals(listOf("User lives in Shanghai"), store.listMemoryEntries().map { it.content })
        assertEquals(1, store.snapshot().memoryEntryCount)
        assertNull("空白记忆条目必须拒绝", store.addMemoryEntry("   "))

        assertTrue(store.deleteMemoryEntry(added!!.id))
        assertTrue(store.listMemoryEntries().isEmpty())

        assertNotNull(store.addMemoryEntry("Prefers metric units"))
        AgentMemory(context).longTermNotes = "Dark mode only"

        store.clearOnlyMemory()

        assertTrue(store.listMemoryEntries().isEmpty())
        assertTrue(AgentMemory(context).listEntries().isEmpty())
        assertEquals("", AgentMemory(context).longTermNotes)
        assertEquals("https://keep.example.com/v1", prefs.baseUrl)
        assertEquals("sk-keep-999", prefs.apiKey)
        assertEquals("keep-model", prefs.modelName)
    }
}
