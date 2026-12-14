package com.example.myapplication.presentation.ui

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 5 视觉细节、精密仪表刻度与控制台 M3E 质感提升守护。
 */
class Phase5VisualPolishGuardTest {

    @Test
    fun numberGaugeDrawsGraduatedTicksWithAnimatedDrawPhaseFraction() {
        val details = cleanCode("src/main/java/com/example/myapplication/presentation/ui/settings/M3EDetailPages.kt")
        val fnIdx = details.indexOf("fun M3ENumberPage(")
        assertTrue(fnIdx >= 0)
        val gaugeSlice = details.substring(fnIdx, (fnIdx + 5500).coerceAtMost(details.length))
        assertTrue(
            "M3ENumberPage 弧形仪表盘必须在动画开关控制下使用 animateFloatAsState 保持 60fps 绘制期读取",
            gaugeSlice.contains("animateFloatAsState(") && gaugeSlice.contains("dialFractionState.value")
        )
        assertTrue(
            "M3ENumberPage 仪表盘必须绘制主/次刻度线提升表盘精密感",
            gaugeSlice.contains("for (tick in 0..8)") && gaugeSlice.contains("drawLine(")
        )
    }

    @Test
    fun voiceListeningOverlayReadsAnimationsInDrawPhaseAndRendersHarmonicRipples() {
        val voice = cleanCode("src/main/java/com/example/myapplication/presentation/ui/VoiceListeningOverlay.kt")
        assertFalse(
            "VoiceListeningOverlay 不得在组合期直接解引用 infiniteTransition.animateFloat(...).value",
            voice.contains(").value")
        )
        assertTrue(
            "VoiceListeningOverlay 必须在 drawWithCache 中缓存渐变画刷并绘制双相谐波涟漪",
            voice.contains("drawWithCache") && voice.contains("harmonicPhase")
        )
    }

    @Test
    fun thoughtAndToolPillsProvideCrispStatusIndicatorsAndVisualSeparation() {
        val frosted = cleanCode("src/main/java/com/example/myapplication/presentation/ui/FrostedGlassComponents.kt")
        val thoughtSlice = frosted.substringAfter("fun ThoughtPill(").substringBefore("fun SpringColoredToolPill(")
        assertTrue(
            "ThoughtPill 必须渲染流式/完成状态圆点指示器",
            thoughtSlice.contains("CircleShape") && thoughtSlice.contains("Wear.Accent")
        )
        val toolSlice = frosted.substringAfter("fun SpringColoredToolPill(").substringBefore("fun SpringStreamingText(")
        assertTrue(
            "SpringColoredToolPill 展开详情必须用分隔线区分参数区与结果区",
            toolSlice.contains("1.dp") && toolSlice.contains("tagColor.copy(alpha = 0.22f)")
        )
    }

    @Test
    fun consoleCssProvidesFocusVisibleGlassHeaderAndReportStyling() {
        val css = readProjectFile("src/main/assets/console/app.css")
        assertTrue(
            "app.css 必须提供 :focus-visible 无障碍高亮环",
            css.contains(":focus-visible")
        )
        assertTrue(
            "app.css .topbar 必须提供毛玻璃通透感",
            css.contains("backdrop-filter")
        )
        assertTrue(
            "app.css .action-result 必须支持等宽结构化诊断报告视图",
            css.contains(".action-result[data-tone=\"ok\"]") && css.contains("white-space: pre-wrap")
        )
    }

    private fun cleanCode(path: String): String =
        readProjectFile(path)
            .replace(Regex("""/\*[\s\S]*?\*/"""), " ")
            .replace(Regex("""//[^\n]*"""), " ")
}
