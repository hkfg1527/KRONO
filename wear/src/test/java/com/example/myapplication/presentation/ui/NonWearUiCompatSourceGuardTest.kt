package com.example.myapplication.presentation.ui

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 非 Wear OS 普通原生安卓手表兼容性守卫。
 *
 * 覆盖清单之外的关键运行时防线：系统栏/挖孔避让、输入法避让、方/矩形屏平直时钟、
 * 触觉 primitive 不支持时的回退、语音探测异常保护、前台服务启动保护以及宿主遥测形态准确描述。
 */
class NonWearUiCompatSourceGuardTest {

    @Test
    fun appRootAppliesSystemBarsAndCutoutInsets() {
        val src = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/chat/ChatApp.kt")
        assertTrue(
            "KronoApp 必须避让非 Wear OS 手表的系统栏（状态栏/导航栏）",
            src.contains("WindowInsets.systemBars")
        )
        assertTrue(
            "KronoApp 必须避让屏幕挖孔（displayCutout）",
            src.contains("WindowInsets.displayCutout")
        )
    }

    @Test
    fun topClockBarAndSettingsScaffoldAdaptToNonRoundScreens() {
        val clock = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/TopClockBar.kt")
        assertTrue(
            "TopClockBar 必须依据 ScreenMetrics.isRound 区分圆屏弧形与方/矩形屏平直时钟",
            clock.contains("isRound") && clock.contains("top_clock_flat_text")
        )

        val settingsLayout = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/SettingsLayout.kt")
        assertTrue(
            "SettingsScreenScaffold 必须在非圆屏上切到平直时钟，避免 Wear M3 TimeText 无条件画弧形",
            settingsLayout.contains("isRound") && settingsLayout.contains("FlatTopClock")
        )
        assertTrue(
            "SettingsScreenScaffold 必须接入 imePadding，防止软键盘遮挡设置页输入框",
            settingsLayout.contains("imePadding()")
        )
    }

    @Test
    fun terminalInputOverlaysUseImeAwareScaffold() {
        val terminal = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/TerminalSettingsScreen.kt")
        val scaffoldCount = Regex("""SettingsScreenScaffold\s*\(""").findAll(terminal).count()
        assertEquals(
            "TerminalSettingsScreen 主页面及 3 个输入覆盖页均须由 SettingsScreenScaffold 托管",
            4,
            scaffoldCount
        )

        val settingsLayout = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/SettingsLayout.kt")
        assertTrue(
            "SettingsScreenScaffold 根容器必须统一应用 imePadding()",
            settingsLayout.contains("Box(Modifier.fillMaxSize().imePadding())")
        )
    }

    @Test
    fun screenMetricsProviderReadsIsScreenRound() {
        val provider = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/metrics/ScreenMetricsProvider.kt")
        assertTrue(
            "ScreenMetricsProvider 必须作为唯一真源读取 configuration.isScreenRound",
            provider.contains("configuration.isScreenRound")
        )
    }

    @Test
    fun hapticsCheckPrimitiveSupportBeforeComposing() {
        val haptics = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/SettingsHaptics.kt")
        assertTrue(
            "SettingsHaptics 必须在调用 Composition 前检查 hasVibrator 与 areAllPrimitivesSupported",
            haptics.contains("hasVibrator()") && haptics.contains("areAllPrimitivesSupported(")
        )
    }

    @Test
    fun api30CanUsePrimitiveCompositionAndKeepsOneShotFallback() {
        val haptics = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/SettingsHaptics.kt")
        val primitiveSelection = haptics.substringAfter("val chosenPrimitive =")
            .substringBefore("if (chosenPrimitive != null)")
        assertTrue(
            "API 30 可用系统 primitive 支持查询，且无支持时保留 one-shot fallback",
            primitiveSelection.contains("Build.VERSION_CODES.R") && haptics.contains("createOneShot(")
        )
    }

    @Test
    fun api30CapabilitySnapshotQueriesPerPrimitiveSupport() {
        assertTrue(
            "API 30 能通过 areAllPrimitivesSupported 填充 capability snapshot",
            readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/PlatformCapabilities.kt")
                .substringAfter("val hasPrimitives =")
                .substringBefore("val hasMic =")
                .contains("sdk >= Build.VERSION_CODES.R")
        )
    }

    @Test
    fun speechProbeAndForegroundServiceStartAreGuarded() {
        val voice = readProjectFile("src/main/java/com/example/myapplication/voice/VoiceInputManager.kt")
        assertTrue(
            "VoiceInputManager.isRecognitionAvailable 必须捕获异常以防阉割系统崩溃",
            voice.contains("runCatching") || voice.contains("catch (")
        )
        val bridge = readProjectFile("src/main/java/com/example/myapplication/agent/remote/ConsoleBridge.kt")
        val probeBlock = bridge.substringAfter("private fun testAsr").substringBefore("internal fun clearMemory")
        assertTrue(
            "ConsoleBridge.testAsr 探测语音服务时必须捕获异常",
            probeBlock.contains("runCatching") || probeBlock.contains("catch (")
        )
        val service = readProjectFile("src/main/java/com/example/myapplication/agent/remote/ConsoleService.kt")
        val startBlock = service.substringAfter("fun start(").substringBefore("fun stop(")
        assertTrue(
            "ConsoleService.start 必须捕获系统限制前台服务抛出的异常",
            startBlock.contains("try {") || startBlock.contains("runCatching")
        )
    }

    @Test
    fun hostTelemetryDoesNotHardcodeWearOsRoundWatch() {
        val dispatcher = readProjectFile("src/main/java/com/example/myapplication/agent/AgentDispatcher.kt")
        assertFalse(
            "AgentDispatcher 系统遥测不得写死 Wear OS 圆屏穿戴设备",
            dispatcher.contains("宿主设备物理形态: Wear OS 圆屏穿戴设备")
        )
        val registry = readProjectFile("src/main/java/com/example/myapplication/agent/AgentToolRegistry.kt")
        assertFalse(
            "闹钟不可用提示不得假设设备一定是 Wear 镜像",
            registry.contains("Wear 镜像")
        )
    }
}
