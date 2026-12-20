package com.example.myapplication.presentation.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import com.example.myapplication.R
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.runtime.HistoryRecoveryStatus
import com.example.myapplication.agent.runtime.RuntimeHistoryPage
import com.example.myapplication.presentation.HistoryDrawerState
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class SessionDrawerHistoryLayoutTest {
    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun liveTasksOpenBeforeHistoryAndDisappearWhenDone() {
        val selected = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        val tasks = mutableStateOf(listOf(
            ChatSession(id = "run", title = "整理文件", taskStatus = TaskStatus.RUNNING),
            ChatSession(id = "wait", title = "写入日程", taskStatus = TaskStatus.WAITING_APPROVAL),
            ChatSession(id = "idle", title = "普通聊天")
        ))
        composeRule.setContent {
            CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                SessionDrawer(isOpen = true, sessions = tasks.value, activeSessionId = "idle", onStopTask = { stopped += it },
                    onSelectSession = { selected += it }, onCreateSession = {}, onDeleteSession = {}, onClose = {})
            }
        }
        composeRule.onNodeWithText("待审批").assertExists()
        composeRule.onNodeWithText("写入日程").performClick()
        assertEquals(listOf("wait"), selected)
        composeRule.onNodeWithText("普通聊天").assertDoesNotExist()
        composeRule.runOnIdle { tasks.value = tasks.value.filterNot { it.id == "wait" } }
        composeRule.onNodeWithText("运行中").assertExists()
        composeRule.onNodeWithText("停止").performClick()
        assertEquals(listOf("run"), stopped)
        assertEquals(listOf("wait"), selected)
        composeRule.onNodeWithText("整理文件").performClick()
        assertEquals(listOf("wait", "run"), selected)
        composeRule.runOnIdle { tasks.value = tasks.value.takeLast(1) }
        composeRule.onNodeWithText("待审批").assertDoesNotExist()
        composeRule.onNodeWithText("会话管理").assertExists()
    }

    @get:Rule val composeRule = createComposeRule()

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-mdpi")
    fun roundScreenReachesBothPageControlsAndDistinguishesUnavailable() {
        val first = ChatSession(id = "first", title = "最近会话", conversationBlocks = emptyList())
        val broken = ChatSession(id = "broken", title = "存档损坏", conversationBlocks = emptyList())
        val last = ChatSession(id = "last", title = "最早会话", conversationBlocks = emptyList())
        val states = mapOf(
            0 to HistoryDrawerState(page = RuntimeHistoryPage(
                listOf(first, broken), setOf(broken.id), nextOffset = 12, limited = true,
                recoveryStatus = mapOf(broken.id to HistoryRecoveryStatus.DAMAGED),
            )),
            12 to HistoryDrawerState(page = RuntimeHistoryPage(
                listOf(last), offset = 12, previousOffset = 0,
                recoveryStatus = mapOf(last.id to HistoryRecoveryStatus.BACKUP),
            )),
        )
        val history = mutableStateOf(HistoryDrawerState())
        val selected = mutableListOf<String>()
        val offsets = mutableListOf<Int>()
        composeRule.setContent {
            CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                SessionDrawer(
                    isOpen = true, sessions = listOf(first), activeSessionId = first.id,
                    onSelectSession = { selected += it }, onCreateSession = {}, onDeleteSession = {},
                    onClose = {}, history = history.value,
                    onShowHistory = { history.value = states.getValue(0) },
                    onHistoryPage = { offset -> offsets += offset; history.value = states.getValue(offset) },
                )
            }
        }
        fun scrollTo(text: String) = composeRule.onAllNodes(hasScrollAction()).onFirst()
            .performScrollToNode(hasText(text))
        composeRule.onNodeWithText("会话管理").performClick()
        scrollTo("存档损坏")
        composeRule.onNodeWithText("存档损坏").assertIsNotEnabled()
        composeRule.onNodeWithText("分片损坏").assertExists()
        scrollTo("下一页")
        composeRule.onNodeWithText("下一页").performClick()
        scrollTo("最早会话")
        composeRule.onNodeWithText("备份可读").assertExists()
        composeRule.onNodeWithText("最早会话").performClick()
        composeRule.onNodeWithText("最近会话").assertDoesNotExist()
        scrollTo("上一页")
        composeRule.onNodeWithText("上一页").performClick()
        scrollTo("最近会话")
        composeRule.onNodeWithText("最近会话").performClick()
        assertEquals(listOf(12, 0), offsets)
        assertEquals(listOf("last", "first"), selected)
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w233dp-h233dp-round-mdpi")
    fun largeRoundScreenWithLargeFontKeepsReadOnlyStatusAndLongTitlesReachable() {
        val title = "Archive with a long English title and a second line on a watch display"
        val archive = ChatSession(id = "archive", title = title, conversationBlocks = emptyList())
        val blocked = ChatSession(id = "maximum", title = "旧存档标题被放大，仍须区分不可用状态", conversationBlocks = emptyList())
        val selected = mutableListOf<String>()
        val started = mutableListOf<Boolean>()
        val state = mutableStateOf(HistoryDrawerState())
        val labels = mutableMapOf<Int, String>()
        composeRule.setContent {
            val context = LocalContext.current
            val density = LocalDensity.current
            for (id in listOf(R.string.ui_drawer_section_sessions, R.string.ui_drawer_new_chat,
                R.string.ui_history_read_only, R.string.ui_history_too_large)) labels[id] = context.getString(id)
            CompositionLocalProvider(LocalAnimationsEnabled provides false,
                LocalDensity provides Density(density.density, 1.5f)) {
                SessionDrawer(
                    isOpen = true, sessions = listOf(archive), activeSessionId = archive.id,
                    onSelectSession = { selected += it }, onCreateSession = { started += true },
                    onDeleteSession = { error("read-only must have no deletion action") }, onClose = {},
                    historyReadOnly = true, history = state.value,
                    onShowHistory = { state.value = HistoryDrawerState(page = RuntimeHistoryPage(
                        sessions = listOf(archive, blocked), unavailableSessionIds = setOf(blocked.id),
                        limited = true, offset = 12, previousOffset = 0,
                        recoveryStatus = mapOf(blocked.id to HistoryRecoveryStatus.TOO_LARGE),
                    )) },
                )
            }
        }
        fun scrollTo(text: String) = composeRule.onAllNodes(hasScrollAction()).onFirst()
            .performScrollToNode(hasText(text))
        composeRule.onNodeWithText(labels.getValue(R.string.ui_drawer_section_sessions)).performClick()
        scrollTo(labels.getValue(R.string.ui_history_read_only))
        composeRule.onNodeWithText(labels.getValue(R.string.ui_history_read_only)).assertExists()
        scrollTo(labels.getValue(R.string.ui_drawer_new_chat))
        composeRule.onNodeWithText(labels.getValue(R.string.ui_drawer_new_chat)).assertIsNotEnabled()
        scrollTo(title)
        composeRule.onNodeWithText(title).performClick()
        scrollTo(blocked.title)
        composeRule.onNodeWithText(blocked.title).assertIsNotEnabled()
        composeRule.onNodeWithText(labels.getValue(R.string.ui_history_too_large)).assertExists()
        assertEquals(listOf("archive"), selected)
        assertEquals(emptyList<Boolean>(), started)
    }
}
