package com.example.myapplication.presentation.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.presentation.DEFAULT_SESSION_PROMPT
import com.example.myapplication.presentation.ui.RenderableConversationItem
import com.example.myapplication.presentation.ui.SessionDrawer
import com.example.myapplication.presentation.ui.SessionDrawerModalHost
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 模态触摸隔离与主屏纯文本交互契约测试（W3-D）。
 *
 * 覆盖：
 * 1. [EmptyStatePolicy] 空态永不渲染底部可点击设置/配置入口按钮（`entriesVisible == false`）；
 * 2. [ChatModalIsolation] 任一模态或审批沉浸在场时禁止主对话流用户滚动；
 * 3. [ConversationListScaffold] 移除空态入口按钮槽位并真正响应 `userScrollEnabled`；
 * 4. [TextInputDialog]、[SessionDrawer]、[ApprovalOverlay] 各自暴露顶层 `.zIndex(...)` 模态宿主与全屏拦截遮罩，
 *    阻止点击与拖拽透传到底层 [ChatScreen]（且隐藏态不得误拦截）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModalTouchIsolationContractTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test fun hiddenApprovalBodyDoesNotBlockCentralTapOrHistorySwipe() {
        val rows = (0 until 24).map { userPrompt(it) }
        var taps = 0
        lateinit var feed: TransformingLazyColumnState
        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(Modifier.size(240.dp).testTag("main")) {
                        val state = rememberTransformingLazyColumnState(initialAnchorItemIndex = 14)
                        feed = state
                        ConversationListScaffold(
                            items = rows, listState = state, focusRequester = remember { FocusRequester() },
                            listAlpha = 1f, isApprovalFocus = false,
                            listBlurEffect = remember { BlurEffect(8f, 8f, TileMode.Clamp) },
                            errorMessage = null
                        ) { _, item, _, _ ->
                            Box(Modifier.size(130.dp, 72.dp).clickable { taps++ }) {
                                BasicText((item as RenderableConversationItem.UserPrompt).block.content)
                            }
                        }
                        ApprovalFloatingLayer(visible = false, toolName = "", risk = null, collapse = 0f)
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val start = feed.anchorItemIndex
        val root = composeRule.onNodeWithTag("main")
        root.performTouchInput { click(Offset(width * 0.42f, height * 0.37f)) }
        root.performTouchInput {
            swipe(Offset(width * 0.42f, height * 0.37f), Offset(width * 0.42f, height * 0.92f))
        }
        composeRule.waitForIdle()
        assertEquals("中央可点，向下拖能看到更早的对话", 1 to true, taps to (feed.anchorItemIndex < start))
    }

    private fun greetingTurn(): RenderableConversationItem.AssistantTurn =
        RenderableConversationItem.AssistantTurn(
            key = "init_0",
            blocks = listOf(
                ConversationBlock.Text(id = "init_0", content = DEFAULT_SESSION_PROMPT)
            )
        )

    private fun userPrompt(index: Int): RenderableConversationItem.UserPrompt =
        RenderableConversationItem.UserPrompt(
            ConversationBlock.Text(id = "u_$index", content = "消息条目 $index", isUser = true)
        )

    @Test
    fun emptyStatePolicy_neverShowsActionEntriesRegardlessOfApiKey() {
        val unset = EmptyStatePolicy.resolve(listOf(greetingTurn()), apiKeySet = false)
        assertFalse("未配置密钥时主屏空态也不得渲染底部入口按钮", unset.entriesVisible)
        assertTrue("未配置密钥时仅保留警示微行状态", unset.connectionWarningVisible)

        val set = EmptyStatePolicy.resolve(listOf(greetingTurn()), apiKeySet = true)
        assertFalse("已配置密钥时主屏空态不得渲染底部入口按钮", set.entriesVisible)
        assertFalse(set.connectionWarningVisible)
    }

    @Test
    fun chatModalIsolation_disablesConversationScrollWheneverModalOrApprovalActive() {
        assertTrue(
            "无模态与审批时主列表应允许用户滚动",
            ChatModalIsolation.isConversationScrollEnabled(
                isDraftOpen = false,
                isSessionDrawerOpen = false,
                isApprovalFocus = false
            )
        )
        assertFalse(
            "输入弹窗打开时必须禁用主列表用户滚动",
            ChatModalIsolation.isConversationScrollEnabled(
                isDraftOpen = true,
                isSessionDrawerOpen = false,
                isApprovalFocus = false
            )
        )
        assertFalse(
            "会话抽屉打开时必须禁用主列表用户滚动",
            ChatModalIsolation.isConversationScrollEnabled(
                isDraftOpen = false,
                isSessionDrawerOpen = true,
                isApprovalFocus = false
            )
        )
        assertFalse(
            "审批聚焦态时必须禁用主列表用户滚动",
            ChatModalIsolation.isConversationScrollEnabled(
                isDraftOpen = false,
                isSessionDrawerOpen = false,
                isApprovalFocus = true
            )
        )
        assertFalse(
            ChatModalIsolation.isConversationScrollEnabled(
                isDraftOpen = true,
                isSessionDrawerOpen = true,
                isApprovalFocus = true
            )
        )
    }

    @Test
    fun conversationListScaffold_doesNotRenderEmptyStateEntriesButtonsUnderFeed() {
        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    val listState = rememberTransformingLazyColumnState(initialAnchorItemIndex = 0)
                    val focusRequester = remember { FocusRequester() }
                    val blurEffect = remember { BlurEffect(8f, 8f, TileMode.Clamp) }
                    Box(modifier = Modifier.size(240.dp)) {
                        ConversationListScaffold(
                            items = listOf(greetingTurn()),
                            listState = listState,
                            focusRequester = focusRequester,
                            listAlpha = 1f,
                            isApprovalFocus = false,
                            listBlurEffect = blurEffect,
                            errorMessage = null,
                            emptyStateGuidance = EmptyStateGuidance(
                                entriesVisible = true,
                                connectionWarningVisible = false
                            ),
                            modifier = Modifier.testTag("conversation_feed")
                        ) { _, item, _, _ ->
                            val text = (item as RenderableConversationItem.AssistantTurn)
                                .blocks.filterIsInstance<ConversationBlock.Text>()
                                .first().content
                            BasicText(text = text)
                        }
                    }
                }
            }
        }

        composeRule.waitForIdle()
        assertTrue(
            "主屏列表下方不得渲染空态可点击入口按钮",
            composeRule.onAllNodes(hasClickAction()).fetchSemanticsNodes().isEmpty()
        )
        composeRule.onNodeWithTag("conversation_feed").performTouchInput { swipeUp() }
        composeRule.waitForIdle()
        assertTrue(
            "滚动到底部后也不得出现空态可点击入口按钮",
            composeRule.onAllNodes(hasClickAction()).fetchSemanticsNodes().isEmpty()
        )
    }

    @Test
    fun conversationListScaffold_blocksUserScrollWhenUserScrollEnabledFalse() {
        lateinit var capturedState: TransformingLazyColumnState
        val items = (0 until 18).map { userPrompt(it) }

        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    val listState = rememberTransformingLazyColumnState(initialAnchorItemIndex = 0)
                    capturedState = listState
                    val focusRequester = remember { FocusRequester() }
                    val blurEffect = remember { BlurEffect(8f, 8f, TileMode.Clamp) }
                    Box(modifier = Modifier.size(240.dp)) {
                        ConversationListScaffold(
                            items = items,
                            listState = listState,
                            focusRequester = focusRequester,
                            listAlpha = 1f,
                            isApprovalFocus = false,
                            listBlurEffect = blurEffect,
                            errorMessage = null,
                            userScrollEnabled = false,
                            modifier = Modifier.testTag("conversation_feed")
                        ) { _, item, _, _ ->
                            BasicText(text = (item as RenderableConversationItem.UserPrompt).block.content)
                        }
                    }
                }
            }
        }

        composeRule.waitForIdle()
        val initialIndex = capturedState.anchorItemIndex
        val initialOffset = capturedState.anchorItemScrollOffset

        composeRule.onNodeWithTag("conversation_feed").performTouchInput { swipeUp() }
        composeRule.waitForIdle()

        assertEquals("userScrollEnabled=false 时纵向划动不得滚动列表索引", initialIndex, capturedState.anchorItemIndex)
        assertEquals("userScrollEnabled=false 时纵向划动不得改变滚动偏移", initialOffset, capturedState.anchorItemScrollOffset)
    }

    @Test
    fun textInputModalHost_blocksTapAndDragBleedThroughAndElevatesZIndex() {
        var underneathClicks = 0
        var underneathDragPx = 0f

        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(modifier = Modifier.size(240.dp).testTag("modal_root")) {
                        // 模态声明在前：必须同时具备顶层 .zIndex(...) 与全屏拦截层，才能压住后声明的底层兄弟节点
                        TextInputModalHost(visible = true) {
                            Box(modifier = Modifier.size(60.dp).align(Alignment.Center))
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable { underneathClicks++ }
                                .pointerInput(Unit) {
                                    detectVerticalDragGestures { _, dragAmount ->
                                        underneathDragPx += dragAmount
                                    }
                                }
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithTag("modal_root").performTouchInput { click(Offset(10f, 10f)) }
        composeRule.onNodeWithTag("modal_root").performTouchInput {
            swipe(start = Offset(10f, 180f), end = Offset(10f, 40f))
        }
        composeRule.waitForIdle()

        assertEquals("TextInputModalHost 开启时点击不得透传到底层", 0, underneathClicks)
        assertEquals("TextInputModalHost 开启时拖拽不得透传到底层", 0f, underneathDragPx, 0.01f)
    }

    @Test
    fun textInputModalHost_allowsTouchesWhenHidden() {
        var underneathClicks = 0

        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(modifier = Modifier.size(240.dp).testTag("modal_root")) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable { underneathClicks++ }
                        )
                        TextInputModalHost(visible = false) { }
                    }
                }
            }
        }

        composeRule.onNodeWithTag("modal_root").performTouchInput { click(Offset(10f, 10f)) }
        composeRule.waitForIdle()

        assertEquals("TextInputModalHost 隐藏时不得拦截底层点击", 1, underneathClicks)
    }

    @Test
    fun sessionDrawerModalHost_blocksTapAndDragBleedThroughAndElevatesZIndex() {
        var underneathClicks = 0
        var underneathDragPx = 0f

        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(modifier = Modifier.size(240.dp).testTag("modal_root")) {
                        SessionDrawerModalHost(visible = true) {
                            Box(modifier = Modifier.size(60.dp).align(Alignment.Center))
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable { underneathClicks++ }
                                .pointerInput(Unit) {
                                    detectVerticalDragGestures { _, dragAmount ->
                                        underneathDragPx += dragAmount
                                    }
                                }
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithTag("modal_root").performTouchInput { click(Offset(10f, 10f)) }
        composeRule.onNodeWithTag("modal_root").performTouchInput {
            swipe(start = Offset(10f, 180f), end = Offset(10f, 40f))
        }
        composeRule.waitForIdle()

        assertEquals("SessionDrawerModalHost 开启时点击不得透传到底层", 0, underneathClicks)
        assertEquals("SessionDrawerModalHost 开启时拖拽不得透传到底层", 0f, underneathDragPx, 0.01f)
    }

    @Test
    fun sessionDrawer_blocksTapBleedThroughToSiblingDeclaredAfter() {
        var underneathClicks = 0

        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(modifier = Modifier.size(240.dp).testTag("modal_root")) {
                        SessionDrawer(
                            isOpen = true,
                            sessions = emptyList(),
                            activeSessionId = "",
                            onSelectSession = {},
                            onCreateSession = {},
                            onDeleteSession = {},
                            onClose = {}
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable { underneathClicks++ }
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithTag("modal_root").performTouchInput { click(Offset(10f, 10f)) }
        composeRule.waitForIdle()

        assertEquals("SessionDrawer 打开时点击不得透传到底层", 0, underneathClicks)
    }

    @Test
    fun approvalFloatingLayer_blocksTapAndDragWhenVisibleAndPassesThroughWhenHidden() {
        var underneathClicks = 0
        var underneathDragPx = 0f

        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(modifier = Modifier.size(240.dp).testTag("modal_root")) {
                        ApprovalFloatingLayer(
                            visible = true,
                            toolName = "run_shell",
                            risk = null,
                            collapse = 0f
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable { underneathClicks++ }
                                .pointerInput(Unit) {
                                    detectVerticalDragGestures { _, dragAmount ->
                                        underneathDragPx += dragAmount
                                    }
                                }
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithTag("modal_root").performTouchInput { click(Offset(10f, 10f)) }
        composeRule.onNodeWithTag("modal_root").performTouchInput {
            swipe(start = Offset(10f, 180f), end = Offset(10f, 40f))
        }
        composeRule.waitForIdle()

        assertEquals("ApprovalFloatingLayer 可见时点击不得透传到底层", 0, underneathClicks)
        assertEquals("ApprovalFloatingLayer 可见时拖拽不得透传到底层", 0f, underneathDragPx, 0.01f)
    }

    @Test
    fun approvalFloatingLayer_allowsTouchesWhenHidden() {
        var underneathClicks = 0

        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(modifier = Modifier.size(240.dp).testTag("modal_root")) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable { underneathClicks++ }
                        )
                        ApprovalFloatingLayer(
                            visible = false,
                            toolName = "run_shell",
                            risk = null,
                            collapse = 0f
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithTag("modal_root").performTouchInput { click(Offset(10f, 10f)) }
        composeRule.waitForIdle()

        assertEquals("ApprovalFloatingLayer 隐藏时不得拦截底层点击", 1, underneathClicks)
    }
}
