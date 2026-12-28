package com.example.myapplication.presentation

import android.app.Application
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.ReplyStyle
import com.example.myapplication.agent.TtsQueueMode
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.appearance.SettingsStyle
import com.example.myapplication.presentation.ui.settings.HapticAmplitude
import com.example.myapplication.presentation.ui.settings.MILLIS_PER_DAY
import com.example.myapplication.presentation.ui.settings.SettingControl
import com.example.myapplication.presentation.ui.settings.SettingsKey
import com.example.myapplication.presentation.ui.settings.SettingsValues
import com.example.myapplication.presentation.ui.settings.buildSettingsSections
import com.example.myapplication.presentation.ui.settings.itemOf
import com.example.myapplication.readProjectFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class Phase2UiAndSessionWiringTest {

    @Test
    fun sessionRetentionPrunesExpiredInactiveSessionsWhilePreservingActiveSession() = runTest {
        val store = SessionStore(File(Files.createTempDirectory("retention-test").toFile(), "sessions.txt"))
        val now = System.currentTimeMillis()
        val oldExpired = ChatSession(id = "old", title = "过期会话", createdAt = now - 10 * MILLIS_PER_DAY)
        val activeExpired = ChatSession(id = "active", title = "当前会话", createdAt = now - 15 * MILLIS_PER_DAY)
        val fresh = ChatSession(id = "fresh", title = "近期会话", createdAt = now - 2 * MILLIS_PER_DAY)
        store.save(listOf(activeExpired, oldExpired, fresh), activeSessionId = "active")

        val gateway = FakeAgentGateway().apply {
            preferences.sessionRetentionDays = 7
        }
        val vm = ChatViewModel(
            application = Application(),
            gateway = gateway,
            sessionStore = store,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
            approvalWaitTimeoutMs = 0L
        )

        val keptIds = vm.uiState.value.sessions.map { it.id }
        assertFalse("超期非当前会话必须按 sessionRetentionDays 清理", "old" in keptIds)
        assertTrue("超期但是当前活跃会话不得误删", "active" in keptIds)
        assertTrue("未超期会话必须保留", "fresh" in keptIds)
        val savedIds = store.load()?.sessions?.map { it.id }.orEmpty()
        assertFalse("清理后结果必须同步落盘", "old" in savedIds)
    }

    @Test
    fun watchSettingsExposesAllThreeApprovalPoliciesAndM3ePerModelTuningRoutes() {
        val sections = buildSettingsSections(
            SettingsValues(
                baseUrl = "https://api.deepseek.com",
                apiKeySet = true,
                modelName = "deepseek-chat",
                modelOptions = listOf("deepseek-chat", "deepseek-reasoner"),
                requestTimeoutSeconds = 40,
                requestRetries = 1,
                wifiOnly = false,
                consoleAddress = "192.168.1.23:8080",
                consoleCode = "4821",
                mcpEndpoint = "http://127.0.0.1:8790",
                mcpEnabled = true,
                temperature = 0.7f,
                samplingTopP = 1f,
                maxOutputTokens = 2048,
                reasoningEffort = ReasoningEffort.MEDIUM,
                replyStyle = ReplyStyle.BALANCED,
                defaultThinking = true,
                showThoughtChain = true,
                maxContextTurns = 30,
                stream = true,
                autoCompress = true,
                compressThreshold = 0.8f,
                toolDeviceStatus = true,
                toolVibrate = false,
                toolWeather = true,
                toolWebSearch = true,
                asr = true,
                autoSpeak = false,
                ttsSpeechRate = 1f,
                ttsVolume = 0.8f,
                ttsQueue = TtsQueueMode.INTERRUPT,
                style = SettingsStyle.M3E,
                rotaryGain = 1f,
                haptics = true,
                hapticAmplitude = HapticAmplitude.STANDARD,
                animations = true,
                compact = false,
                memoryEnabled = true,
                systemPrompt = "",
            )
        )
        val policy = sections.itemOf(SettingsKey.APPROVAL_POLICY)!!.control as SettingControl.Choice
        assertEquals(
            "手表端必须与抽屉、网页一致暴露全部三种审批策略",
            listOf("ALWAYS", "RISKY", "NEVER"),
            policy.options.map { it.value }
        )

        val detailSrc = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/M3EDetailPages.kt")
        val hubTempBlock = detailSrc.substringAfter("key = \"hub_temp_nav\"").substringBefore("key = \"hub_top_p_nav\"")
        assertFalse(
            "Model Hub 中的温度入口不得直接编辑全局 SettingsKey.TEMPERATURE",
            hubTempBlock.contains("onOpenNumber(SettingsKey.TEMPERATURE)")
        )
    }

    @Test
    fun chatScreenWiresAsrEnabledAndSettingsHapticsAndM3eRotaryGain() {
        val chatSrc = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/chat/ChatScreen.kt")
        assertTrue("ChatScreen 必须检查 asr.enabled 开关", chatSrc.contains("if (!asr.enabled)"))
        assertFalse(
            "ChatScreen 不得绕过 SettingsHaptics 直接调用 EFFECT_CLICK / EFFECT_TICK",
            chatSrc.contains("VibrationEffect.EFFECT_CLICK") || chatSrc.contains("VibrationEffect.EFFECT_TICK")
        )

        val silkySrc = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/scroll/SilkyScroll.kt")
        assertTrue("SilkyScroll 必须接入 LocalRotaryGain", silkySrc.contains("LocalRotaryGain"))
    }
}
