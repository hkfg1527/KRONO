package com.example.myapplication.presentation

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.R
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentGateway
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.remote.ConsoleChatInbox
import com.example.myapplication.agent.remote.PhoneDraftPacket
import com.example.myapplication.presentation.ui.ModelLabels
import com.example.myapplication.presentation.ui.SessionDrawer
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R4-A 契约测试：右翼快捷菜单三分栏（压缩 / 模型管理 / 会话管理）与 Phone Draft Inbox 自动接收。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN")
class QuickMenuAndInboxTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun setUp() {
        ConsoleChatInbox.clear()
    }

    @After
    fun tearDown() {
        ConsoleChatInbox.clear()
    }

    private class FakeQuickMenuGateway(
        var compactResult: Boolean = true,
        var compactError: Throwable? = null,
        var sendGate: CompletableDeferred<Unit>? = null,
    ) : AgentGateway {
        override var onRequireConfirmation: (suspend (toolName: String, actionText: String, risk: RiskAssessment) -> Boolean)? = null
        override var onReasoningEffortIgnored: (() -> Unit)? = null

        val preferences = AgentPreferences(FakeSharedPreferences())
        var compactCalls = 0
            private set

        override suspend fun send(
            prompt: String,
            existingBlocks: List<ConversationBlock>,
            onStateUpdate: (AgentExecutionState) -> Unit,
        ) {
            sendGate?.await()
        }

        override fun stop() = Unit

        override fun clearSession() = Unit

        override fun loadSession(history: List<ChatMessage>) = Unit

        override fun snapshotHistory(): List<ChatMessage> = emptyList()

        override suspend fun compactNow(): Boolean {
            compactCalls += 1
            compactError?.let { throw it }
            return compactResult
        }

        override fun updatePreferences(update: (AgentPreferences) -> Unit) {
            update(preferences)
        }

        override fun registeredTools(): List<ToolDefinition> = emptyList()

        override fun clearLongTermMemory() = Unit

        override fun memoryFactCount(): Int = 0
    }

    private fun TestScope.viewModel(gateway: FakeQuickMenuGateway): ChatViewModel =
        ChatViewModel(
            application = ApplicationProvider.getApplicationContext<Application>(),
            gateway = gateway,
            sessionStore = null,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
        )

    private fun scrollUntilDisplayed(matcher: SemanticsMatcher) {
        runCatching {
            composeRule.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(matcher)
            composeRule.waitForIdle()
        }
        repeat(8) { step ->
            val nodes = composeRule.onAllNodes(matcher).fetchSemanticsNodes()
            if (nodes.isNotEmpty() &&
                runCatching { composeRule.onAllNodes(matcher).onFirst().assertIsDisplayed() }.isSuccess
            ) {
                return
            }
            val scrollable = composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes()
            val targetNode = if (scrollable.isNotEmpty()) {
                composeRule.onAllNodes(hasScrollAction()).onFirst()
            } else {
                composeRule.onRoot()
            }
            val scrollDown = step < 4
            targetNode.performTouchInput {
                swipe(
                    start = androidx.compose.ui.geometry.Offset(centerX, top + height * if (scrollDown) 0.68f else 0.25f),
                    end = androidx.compose.ui.geometry.Offset(centerX, top + height * if (scrollDown) 0.25f else 0.68f),
                    durationMillis = 120L,
                )
            }
            composeRule.waitForIdle()
        }
        composeRule.onAllNodes(matcher).onFirst().assertIsDisplayed()
    }

    // ============ 1. 快捷菜单两级结构契约 ============

    /**
     * T4 起快捷菜单是**两级**：根级两颗大条目（模型管理 / 会话管理）→ 同一颗容器就地变形成子页。
     * 旧契约（三层分组平铺在同一层）已被用户需求取代，这里按新层级重写，覆盖面不减：
     * 模型切换、压缩触发、新建/切换会话、设置入口全部仍然逐个点击验证。
     */
    @Test
    fun sessionDrawer_rootLeadsToModelAndSessionSubPages() {
        var compactClicks = 0
        var selectedModel: String? = null
        var createdSession = false
        var selectedSessionId: String? = null
        var openedSettings = false
        val sessions = listOf(
            ChatSession(id = "s1", title = "会话甲"),
            ChatSession(id = "s2", title = "会话乙"),
        )

        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(modifier = Modifier.size(240.dp)) {
                        SessionDrawer(
                            isOpen = true,
                            sessions = sessions,
                            activeSessionId = "s1",
                            currentModelName = "deepseek-chat",
                            availableModels = listOf("deepseek-chat", "gpt-4o"),
                            onSelectModel = { selectedModel = it },
                            onSelectSession = { selectedSessionId = it },
                            onCreateSession = { createdSession = true },
                            onDeleteSession = {},
                            onOpenSettings = { openedSettings = true },
                            onCompactNow = { compactClicks += 1 },
                            onClose = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // 根级：只有两颗入口，不再平铺压缩/模型/会话/设置
        scrollUntilDisplayed(hasText("模型管理"))
        scrollUntilDisplayed(hasText("会话管理"))

        // 1) 模型管理子页：官方 Wear M3 ListHeader 高度增加后，滚动验证两颗入口后再回滚点击第一颗
        scrollUntilDisplayed(hasText("模型管理"))
        composeRule.onNodeWithText("模型管理").performClick()
        composeRule.waitForIdle()
        val currentModelLabel = ModelLabels.label("deepseek-chat")
        val targetModelLabel = ModelLabels.label("gpt-4o")
        scrollUntilDisplayed(hasText(currentModelLabel) and hasClickAction())
        // 子页里模型名同时出现在"当前模型"主信息和切换按钮上：只点那颗按钮
        composeRule.onNode(hasText(currentModelLabel) and hasClickAction()).performClick()
        composeRule.waitForIdle()
        scrollUntilDisplayed(hasText(targetModelLabel))
        composeRule.onNodeWithText(targetModelLabel).performClick()
        composeRule.waitForIdle()
        assertEquals("子页里选中模型必须回调", "gpt-4o", selectedModel)

        // 2) 返回根级：官方 ScreenScaffold edgeButton 随列表滚到底部显现，也可点子页标题返回
        scrollUntilDisplayed(hasText(currentModelLabel))
        composeRule.onAllNodes(hasScrollAction()).onFirst().performTouchInput {
            swipe(
                start = androidx.compose.ui.geometry.Offset(centerX, top + height * 0.72f),
                end = androidx.compose.ui.geometry.Offset(centerX, top + height * 0.18f),
                durationMillis = 120L,
            )
        }
        composeRule.waitForIdle()
        val backNode = composeRule.onNode(
            androidx.compose.ui.test.hasContentDescription("返回"),
        )
        if (runCatching { backNode.assertIsDisplayed() }.isSuccess) {
            backNode.performClick()
        } else {
            scrollUntilDisplayed(hasText("模型管理"))
            composeRule.onNodeWithText("模型管理").performClick()
        }
        composeRule.waitForIdle()
        scrollUntilDisplayed(hasText("会话管理"))
        composeRule.onNodeWithText("会话管理").performClick()
        composeRule.waitForIdle()

        scrollUntilDisplayed(hasText("立即压缩"))
        composeRule.onNodeWithText("立即压缩").performClick()
        composeRule.waitForIdle()
        assertEquals("点击「立即压缩」必须触发 onCompactNow()", 1, compactClicks)

        scrollUntilDisplayed(hasText("新开对话", substring = true))
        composeRule.onNode(hasText("新开对话", substring = true)).performClick()
        composeRule.waitForIdle()
        assertTrue(createdSession)

        scrollUntilDisplayed(hasText("会话乙"))
        composeRule.onNodeWithText("会话乙").performClick()
        composeRule.waitForIdle()
        assertEquals("s2", selectedSessionId)

        scrollUntilDisplayed(hasText("系统设置"))
        composeRule.onNodeWithText("系统设置").performClick()
        composeRule.waitForIdle()
        assertTrue(openedSettings)
    }

    @Test
    fun sessionDrawer_keepsDefaultOnCompactNowForExistingCallers() {
        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(modifier = Modifier.size(240.dp)) {
                        SessionDrawer(
                            isOpen = true,
                            sessions = emptyList(),
                            activeSessionId = "",
                            onSelectSession = {},
                            onCreateSession = {},
                            onDeleteSession = {},
                            onClose = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("模型与会话管理").assertIsDisplayed()
    }

    // ============ 2. 压缩触发与状态反馈 ============

    @Test
    fun compactContextNow_invokesGatewayAndShowsSuccessNotice() = runTest {
        val gateway = FakeQuickMenuGateway(compactResult = true)
        val vm = viewModel(gateway)

        vm.compactContextNow()
        runCurrent()

        assertEquals("compactContextNow 必须调用 gateway.compactNow()", 1, gateway.compactCalls)
        val notice = vm.uiState.value.notice
        assertNotNull("压缩完成后必须更新 inlineNotice", notice)
        assertFalse("压缩成功提示不应标为错误", notice!!.isError)
        assertEquals(R.string.ui_compact_success, notice.textRes)
    }

    @Test
    fun compactContextNow_whenNothingToCompact_showsSkippedNotice() = runTest {
        val gateway = FakeQuickMenuGateway(compactResult = false)
        val vm = viewModel(gateway)

        vm.compactContextNow()
        runCurrent()

        assertEquals("compactContextNow 必须调用 gateway.compactNow()", 1, gateway.compactCalls)
        val notice = vm.uiState.value.notice
        assertNotNull("无需压缩时也应展示提示反馈", notice)
        assertFalse(notice!!.isError)
        assertEquals(R.string.ui_compact_skipped, notice.textRes)
    }

    @Test
    fun compactContextNow_whileExecuting_showsBusyNoticeWithoutCallingGateway() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gateway = FakeQuickMenuGateway(compactResult = true, sendGate = gate)
        val vm = viewModel(gateway)
        vm.triggerAgent("执行中任务")
        runCurrent()

        vm.compactContextNow()
        runCurrent()

        assertEquals("执行中不得并发触发 gateway.compactNow()", 0, gateway.compactCalls)
        val notice = vm.uiState.value.notice
        assertNotNull(notice)
        assertFalse(notice!!.isError)
        assertEquals(R.string.ui_compact_busy, notice.textRes)
        gate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun compactContextNow_whenGatewayThrows_surfacesErrorNoticeWithoutSwallowing() = runTest {
        val gateway = FakeQuickMenuGateway(compactError = IllegalStateException("summary timeout"))
        val vm = viewModel(gateway)

        vm.compactContextNow()
        runCurrent()

        assertEquals(1, gateway.compactCalls)
        val notice = vm.uiState.value.notice
        assertNotNull("异常必须转化为可见错误提示", notice)
        assertTrue(notice!!.isError)
        assertEquals(R.string.ui_compact_failed, notice.textRes)
        assertEquals(listOf<Any>("summary timeout"), notice.args)
    }

    // ============ 3. Phone Draft Inbox 自动接收 ============

    @Test
    fun consoleChatInbox_packetAutoOpensDraftWithImagesAndPrompt() = runTest {
        val gateway = FakeQuickMenuGateway()
        val vm = viewModel(gateway)
        advanceUntilIdle()

        val packet = PhoneDraftPacket(
            imageDataUrls = listOf("data:image/jpeg;base64,AAAA"),
            prompt = "帮我看下这张表盘截图",
        )
        ConsoleChatInbox.submit(packet)
        advanceUntilIdle()

        val draft = vm.uiState.value.draft
        assertTrue("收到 ConsoleChatInbox 推图后应自动打开草稿弹窗", draft.isOpen)
        assertEquals(listOf("data:image/jpeg;base64,AAAA"), draft.attachedImages)
        assertEquals("帮我看下这张表盘截图", draft.text)
        assertNull("推图消费后收件箱应清空", ConsoleChatInbox.peekLatest())
    }

    @Test
    fun consoleChatInbox_blankPromptPacketPreservesExistingTextAndAttachesImages() = runTest {
        val gateway = FakeQuickMenuGateway()
        val vm = viewModel(gateway)
        vm.changeDraft("旧草稿")
        advanceUntilIdle()

        val packet = PhoneDraftPacket(
            imageDataUrls = listOf("data:image/png;base64,IMG1", "data:image/png;base64,IMG2"),
            prompt = "   ",
        )
        ConsoleChatInbox.submit(packet)
        advanceUntilIdle()

        val draft = vm.uiState.value.draft
        assertTrue("收到纯图推图包后也应打开草稿弹窗", draft.isOpen)
        assertEquals(
            listOf("data:image/png;base64,IMG1", "data:image/png;base64,IMG2"),
            draft.attachedImages,
        )
        assertEquals("空白 prompt 推图不得清空已有草稿文字", "旧草稿", draft.text)
    }
}
