package com.example.myapplication.presentation.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.settings.SettingsType
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/**
 * 抽屉「整页菜单」的版面验收（Robolectric 真排版）。
 *
 * 判据来自三条设计红线：
 * 1. 菜单从手表顶上开始，**没有**固定的标题带/遮罩：标题是列表里的第一项，会跟着列表滚走；
 * 2. 根页只剩四行（模型管理 / 会话管理 / Agent 快捷 / 系统设置），关闭交给系统返回和列表末尾的返回键；
 * 3. 右翼只作入场起点，列表上不常驻浮键。
 *
 * 高度用 600dp 的用例只是为了让所有行都进组合树，便于点按与断言；几何判据一律用 192dp 真表版面。
 */
@RunWith(RobolectricTestRunner::class)
class SessionDrawerLayoutTest {
    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w233dp-h233dp-round-mdpi")
    fun artifactsOpenFromRootAndRevealBackAtEnd() {
        showDrawer(preferences())
        composeRule.onAllNodes(hasScrollAction()).onFirst().performScrollToIndex(4)
        composeRule.onNodeWithText("任务产物").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("任务产物").assertIsDisplayed()
        composeRule.onAllNodes(hasScrollAction()).onFirst().performScrollToIndex(4)
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("返回").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertFalse(closed)
        composeRule.onNodeWithText("任务产物").assertIsDisplayed()
    }

    @get:Rule
    val composeRule = createComposeRule()

    private val sessions = listOf(
        ChatSession(id = "s1", title = "会话甲"),
        ChatSession(id = "s2", title = "会话乙"),
    )

    private val manySessions = (1..12).map { ChatSession(id = "s$it", title = "会话$it") }

    private var closed = false

    private fun preferences(): AgentPreferences =
        AgentPreferences(ApplicationProvider.getApplicationContext<Context>())

    private fun showDrawer(
        prefs: AgentPreferences? = null,
        sessions: List<ChatSession> = this.sessions,
        animationsEnabled: Boolean = false,
    ) {
        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides animationsEnabled) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        SessionDrawer(
                            isOpen = true,
                            sessions = sessions,
                            activeSessionId = sessions.firstOrNull()?.id.orEmpty(),
                            currentModelName = "deepseek-chat",
                            availableModels = listOf("deepseek-chat", "gpt-4o"),
                            onSelectSession = {},
                            onCreateSession = {},
                            onDeleteSession = {},
                            onCompactNow = {},
                            onClose = { closed = true },
                            preferences = prefs,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun titleSemantics(text: String) =
        composeRule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()

    private fun textLayout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        titleSemantics(text).config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        assertTrue("标题必须提供 TextLayoutResult 语义，否则省略判定是瞎的", results.isNotEmpty())
        return results.first()
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-mdpi")
    fun theMenuStartsAtTheTopOfTheWatchWithoutATitleBand() {
        showDrawer()
        val density = composeRule.density.density
        val title = titleSemantics("模型与会话管理").boundsInRoot
        assertEquals("标题应在圆屏中央", 96f * density, title.center.x, 1f)
        val firstRow = composeRule.onNode(hasText("模型管理") and hasClickAction()).fetchSemanticsNode()
        assertTrue(
            "标题必须从手表顶上开始（设置页默认顶距 20dp），实际 ${title.top / density}dp",
            title.top / density <= 24f,
        )
        // 旧标题带时代首行在标题带下面（与标题文字隔 10dp 以上）；官方 Wear M3 ListHeader
        // 在 1.7.1 内置 ListHeaderTokens.Height=48dp，实测与首行间隙为 8dp（仍低于旧标题带阈值）。
        assertTrue(
            "标题必须是列表里的第一项且与首行间隙小于旧标题带（<= 9dp），实际 ${(firstRow.boundsInRoot.top - title.bottom) / density}dp",
            (firstRow.boundsInRoot.top - title.bottom) / density <= 9f,
        )
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-mdpi")
    fun theTitleIsAListItemThatScrollsAwayInsteadOfAMask() {
        showDrawer(sessions = manySessions)
        composeRule.onNodeWithText("会话管理").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(hasText("会话12"))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("会话管理").assertDoesNotExist()
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-mdpi")
    fun theWingDisappearsAfterOpeningAndTheListEndStillClosesTheDrawer() {
        showDrawer(preferences(), animationsEnabled = true)
        composeRule.onNodeWithContentDescription("关闭").assertDoesNotExist()
        composeRule.onAllNodes(hasScrollAction()).onFirst().performScrollToIndex(4)
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("返回").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertTrue("列表末尾的返回键必须关闭抽屉", closed)
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-mdpi")
    fun modelTitleReturnsWithoutLeavingASecondWing() {
        showDrawer()
        composeRule.onNodeWithText("模型管理").performClick()
        composeRule.waitForIdle()
        val title = composeRule.onNodeWithText("模型管理").assertIsDisplayed()
        val semantics = title.fetchSemanticsNode().config
        val role = if (SemanticsProperties.Role in semantics) semantics[SemanticsProperties.Role] else null
        val onClickLabel = if (SemanticsActions.OnClick in semantics) semantics[SemanticsActions.OnClick].label else null
        assertEquals("子页标题必须声明按钮角色", Role.Button, role)
        assertEquals("子页标题的点击动作必须标记为返回", "返回", onClickLabel)
        title.performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("会话管理").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("关闭").assertDoesNotExist()
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-mdpi")
    fun edgeBackAppearsAtTheEndAndTitleReturnsOneLevelAtTheTop() {
        showDrawer(preferences(), sessions = manySessions)
        composeRule.onNodeWithContentDescription("返回").assertIsNotDisplayed()
        for (page in listOf("模型管理", "会话管理")) {
            composeRule.onNodeWithText(page).performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText(page).performClick()
            composeRule.waitForIdle()
            assertFalse("子页返回只应退到根页", closed)
            composeRule.onNodeWithText("模型与会话管理").assertIsDisplayed()
        }
        composeRule.onAllNodes(hasScrollAction()).onFirst().performScrollToIndex(4)
        composeRule.waitForIdle()
        val back = composeRule.onNodeWithContentDescription("返回").assertIsDisplayed()
        val edge = back.fetchSemanticsNode().boundsInRoot
        assertTrue("根页月牙需要完整点击高度", edge.height >= 32f * composeRule.density.density)
        back.performClick()
        composeRule.waitForIdle()
        assertTrue("根页返回才关闭抽屉", closed)
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-mdpi")
    fun theLastSessionRowClearsTheEdgeButton() {
        showDrawer(sessions = manySessions)
        composeRule.onNodeWithText("会话管理").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodes(hasScrollAction()).onFirst().performScrollToIndex(15)
        composeRule.waitForIdle()
        val lastRow = composeRule.onNode(hasText("系统设置") and hasClickAction()).fetchSemanticsNode()
        val back = composeRule.onNodeWithContentDescription("返回").assertIsDisplayed().fetchSemanticsNode()
        assertTrue(lastRow.boundsInRoot.bottom <= back.boundsInRoot.top + 1f)
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h600dp-mdpi")
    fun rootShowsExactlyTheFourEntriesAndNoCloseRow() {
        showDrawer(preferences())
        for (title in listOf("模型管理", "会话管理", "Agent 快捷", "系统设置")) {
            composeRule.onNodeWithText(title).assertExists()
        }
        composeRule.onNodeWithText("关闭").assertDoesNotExist()
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h600dp-mdpi")
    fun rootTitleIsTheSettingsGroupLabel() {
        showDrawer()
        val layout = textLayout("模型与会话管理")
        assertTrue("根页标题使用官方 Wear M3 ListHeader 字号（>= 14sp）", layout.layoutInput.style.fontSize.value >= 14f)
        assertEquals("标题必须单行", 1, layout.lineCount)
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w240dp-h600dp-mdpi")
    fun subPageTitleIsTheSettingsPillThatGoesBack() {
        showDrawer()
        composeRule.onNodeWithText("会话管理").performClick()
        composeRule.waitForIdle()
        val node = titleSemantics("会话管理")
        val density = composeRule.density.density
        val leftGap = node.boundsInRoot.left / density
        val rightGap = 240f - node.boundsInRoot.right / density
        assertTrue(
            "子页标题必须同样居中（左 ${leftGap}dp / 右 ${rightGap}dp）",
            abs(leftGap - rightGap) <= 2f,
        )
        assertFalse("子页标题不许省略", textLayout("会话管理").hasVisualOverflow)
        composeRule.onNodeWithContentDescription("返回").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("模型管理").assertExists()
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h600dp-mdpi")
    fun agentQuickRowsLiveOnTheirOwnPage() {
        showDrawer(preferences())
        // 根页不许再出现快捷项
        composeRule.onNodeWithText("执行权限").assertDoesNotExist()
        composeRule.onNodeWithText("工具审批").assertDoesNotExist()
        composeRule.onNodeWithText("子代理协同").assertDoesNotExist()

        composeRule.onNodeWithText("Agent 快捷").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("执行权限").assertIsDisplayed()
        composeRule.onNodeWithText("工具审批").assertIsDisplayed()
        composeRule.onNodeWithText("子代理协同").assertIsDisplayed()
        // 与设置页同义的词只留一个：推理努力（不再有「推理深度」）
        composeRule.onNodeWithText("思考强度").assertExists()
        composeRule.onNodeWithText("推理深度").assertDoesNotExist()
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h600dp-mdpi")
    fun theRootPageStillLeadsToSystemSettings() {
        var openedSettings = false
        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        SessionDrawer(
                            isOpen = true,
                            sessions = sessions,
                            activeSessionId = "s1",
                            currentModelName = "deepseek-chat",
                            availableModels = listOf("deepseek-chat", "gpt-4o"),
                            onSelectSession = {},
                            onCreateSession = {},
                            onDeleteSession = {},
                            onCompactNow = {},
                            onOpenSettings = { openedSettings = true },
                            onClose = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("系统设置").performClick()
        composeRule.waitForIdle()
        assertTrue("根页的「系统设置」必须真的进设置", openedSettings)
    }
}
