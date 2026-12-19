package com.example.myapplication.presentation.ui

import android.app.Application
import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.settings.SettingsScreenScaffold
import com.example.myapplication.presentation.ui.settings.vibrateConfirm
import com.example.myapplication.presentation.ui.settings.vibrateTick
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowVibrator

/**
 * 非圆屏（方/矩形普通安卓手表）时钟适配与 API 30 触觉降级测试。
 */
@RunWith(RobolectricTestRunner::class)
class NonWearClockAndHapticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    @Config(sdk = [30], qualifiers = "zh-rCN-w240dp-h280dp-notround")
    fun rectangularScreenRendersFlatTopClockInChat() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertFalse(app.resources.configuration.isScreenRound)
        var capturedIsRound: Boolean? = null
        composeRule.setContent {
            WearMaterialTheme {
                capturedIsRound = rememberScreenMetrics().isRound
                Box(Modifier.fillMaxSize().testTag("root")) {
                    TopClockBar(timeText = "12:34", modifier = Modifier.fillMaxSize())
                }
            }
        }
        composeRule.waitForIdle()
        assertFalse(capturedIsRound ?: true)
        composeRule.onNodeWithTag("top_clock_flat_text").assertIsDisplayed()
        composeRule.onNodeWithText("12:34").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [30], qualifiers = "zh-rCN-w192dp-h192dp-round")
    fun roundScreenKeepsCurvedTopClock() {
        var capturedIsRound: Boolean? = null
        composeRule.setContent {
            WearMaterialTheme {
                capturedIsRound = rememberScreenMetrics().isRound
                Box(Modifier.fillMaxSize().testTag("root")) {
                    TopClockBar(timeText = "12:34", modifier = Modifier.fillMaxSize())
                }
            }
        }
        composeRule.waitForIdle()
        assertTrue(capturedIsRound == true)
        composeRule.onAllNodes(androidx.compose.ui.test.hasTestTag("top_clock_flat_text")).let {
            assertTrue(it.fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    @Config(sdk = [30], qualifiers = "zh-rCN-w240dp-h280dp-notround")
    fun settingsScaffoldUsesFlatClockOnRectangularScreen() {
        composeRule.setContent {
            WearMaterialTheme {
                val state = rememberTransformingLazyColumnState()
                SettingsScreenScaffold(state = state, onBack = {}) {
                    item {
                        androidx.wear.compose.material3.Text("设置项")
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val node = composeRule.onNodeWithTag("top_clock_flat_text", useUnmergedTree = true)
        val bounds = runCatching { node.fetchSemanticsNode().boundsInRoot }.getOrNull()
        assertNotNull("FlatTopClock 节点应存在于设置页语义树中（bounds=$bounds）", bounds)
        assertTrue("FlatTopClock 宽高必须大于 0（实际 bounds=$bounds）", bounds!!.width > 0f && bounds.height > 0f)
        composeRule.onNodeWithTag("top_clock_flat_text").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [30], qualifiers = "zh-rCN-w233dp-h233dp-round")
    fun settingsScaffoldRendersCurvedClockOnRoundScreen() {
        composeRule.setContent {
            WearMaterialTheme {
                val state = rememberTransformingLazyColumnState()
                SettingsScreenScaffold(state = state, onBack = {}) {
                    item {
                        androidx.wear.compose.material3.Text("设置项")
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val timePattern = Regex("""^\d{1,2}:\d{2}(?:\s*[AP]M)?$""")
        val matched = composeRule.onAllNodes(
            androidx.compose.ui.test.SemanticsMatcher("clock text") { node ->
                val text = node.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription) { null }
                    ?.joinToString(" ").orEmpty()
                timePattern.matches(text.trim())
            },
            useUnmergedTree = true,
        ).fetchSemanticsNodes()
        assertTrue("圆屏设置页顶部必须渲染弧形时钟节点", matched.isNotEmpty())
    }

    @Test
    @Config(sdk = [30], qualifiers = "zh-rCN-w192dp-h192dp-round")
    fun hapticsFallBackToOneShotWhenPrimitivesUnsupported() {
        ShadowVibrator.reset()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val vibrator = context.getSystemService(Vibrator::class.java)
        assertNotNull(vibrator)
        val shadow = shadowOf(vibrator)
        shadow.setHasVibrator(true)
        shadow.setHasAmplitudeControl(true)
        shadow.setSupportedPrimitives(emptyList())

        context.vibrateTick()
        assertTrue("不支持 primitive 的马达必须回退触发震动", shadow.isVibrating)
        assertTrue("不支持 primitive 时不得发送 Composition primitive", shadow.primitiveEffects.orEmpty().isEmpty())
        assertTrue("回退 one-shot 震动时长必须大于 0", shadow.milliseconds > 0L)
    }

    @Test
    @Config(sdk = [30], qualifiers = "zh-rCN-w192dp-h192dp-round")
    fun hapticsUsePrimitiveWhenSupportedAndSkipWhenNoMotor() {
        ShadowVibrator.reset()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val vibrator = context.getSystemService(Vibrator::class.java)
        assertNotNull(vibrator)
        val shadow = shadowOf(vibrator)

        shadow.setHasVibrator(false)
        context.vibrateConfirm()
        assertFalse("无马达设备不得触发震动", shadow.isVibrating)

        ShadowVibrator.reset()
        shadow.setHasVibrator(true)
        shadow.setHasAmplitudeControl(true)
        shadow.setSupportedPrimitives(listOf(VibrationEffect.Composition.PRIMITIVE_TICK))
        context.vibrateTick()
        assertTrue("支持 primitive 时应继续走官方 Composition", shadow.primitiveEffects.orEmpty().isNotEmpty())
    }
}
