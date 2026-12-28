package com.example.myapplication.presentation

import android.app.Application
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.swipe
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.R
import com.example.myapplication.appearance.SettingsStyle
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.presentation.ui.OnboardingPager
import com.example.myapplication.presentation.ui.settings.applySettingsStyle
import com.example.myapplication.voice.VoiceInputManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Android 11（API 30）非 Wear OS 普通安卓手表冷启动、引导、文字输入与返回冒烟测试。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30], qualifiers = "zh-rCN-w192dp-h192dp-round")
class NonWearStartupAndInputTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun firstLaunchReachesChatTextInputAndReturnsWithoutSpeechService() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = AgentPreferences(app)
        prefs.hasCompletedOnboarding = false
        prefs.animationsEnabled = false
        applySettingsStyle(app, SettingsStyle.M3E)

        val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        assertTrue(
            "API 30 无 GMS 用例中不应存在系统语音识别 Activity",
            app.packageManager.queryIntentActivities(speechIntent, 0).isEmpty()
        )
        assertFalse(VoiceInputManager(app).isRecognitionAvailable())

        composeRule.activityRule.scenario.recreate()
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription(OnboardingPager.SkipLabel)
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()

        assertTrue("点击跳过后必须持久化完成引导状态", prefs.hasCompletedOnboarding)
        assertFalse("进入对话主界面后 Activity 不得退出", composeRule.activity.isFinishing)

        val openKeyboardLabel = app.getString(R.string.ui_bottom_open_keyboard)
        if (composeRule.onAllNodesWithContentDescription(openKeyboardLabel).fetchSemanticsNodes().isEmpty()) {
            // 默认收起或待机时在底栏主键区域轻扫展开两翼
            composeRule.onRoot().performTouchInput {
                swipe(
                    start = Offset(width * 0.5f, height * 0.84f),
                    end = Offset(width * 0.18f, height * 0.84f),
                )
            }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithContentDescription(openKeyboardLabel).assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        composeRule.onNode(hasSetTextAction()).assertIsDisplayed().performTextInput("你好 KRONO")
        composeRule.onNodeWithText("你好 KRONO").assertIsDisplayed()

        // 按返回键关闭文字输入弹窗，Activity 应保持在对话页存活
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        assertFalse("返回关闭输入弹窗后 Activity 不得退出", composeRule.activity.isFinishing)
        assertEquals(0, composeRule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size)
    }

    @Test
    @Config(sdk = [30], qualifiers = "zh-rCN-w240dp-h280dp-notround")
    fun rectangularWatchCanSkipOnboardingAndOpenSettingsDrawer() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = AgentPreferences(app)
        prefs.hasCompletedOnboarding = false
        prefs.animationsEnabled = false
        applySettingsStyle(app, SettingsStyle.M3E)

        composeRule.activityRule.scenario.recreate()
        composeRule.waitForIdle()
        assertFalse(composeRule.activity.resources.configuration.isScreenRound)

        composeRule.onNodeWithContentDescription(OnboardingPager.SkipLabel)
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()

        val openSessionsLabel = app.getString(R.string.ui_bottom_open_sessions)
        if (composeRule.onAllNodesWithContentDescription(openSessionsLabel).fetchSemanticsNodes().isEmpty()) {
            composeRule.onRoot().performTouchInput {
                swipe(
                    start = Offset(width * 0.5f, height * 0.84f),
                    end = Offset(width * 0.82f, height * 0.84f),
                )
            }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithContentDescription(openSessionsLabel).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        // 抽屉在非圆屏上也是 TransformingLazyColumn，滚到底部索引以暴露「系统设置」
        val settingsLabel = app.getString(R.string.ui_drawer_settings)
        composeRule.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToIndex(4)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(settingsLabel).assertIsDisplayed().performTouchInput { click() }
        composeRule.mainClock.advanceTimeBy(1_000L)
        composeRule.waitForIdle()
        assertFalse("进入设置页后 Activity 不得退出", composeRule.activity.isFinishing)
        val settingsTitle = app.getString(R.string.settings_title)
        val settingsIsVisible = try {
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithText(settingsTitle).fetchSemanticsNodes().isNotEmpty()
            }
            true
        } catch (_: androidx.compose.ui.test.ComposeTimeoutException) {
            false
        }
        assertTrue(
            "设置页未显示标题; visible=$settingsIsVisible; semantics=${composeRule.onRoot().printToString()}",
            settingsIsVisible,
        )
        composeRule.onAllNodesWithTag("top_clock_flat_text").onFirst().assertIsDisplayed()
    }
}
