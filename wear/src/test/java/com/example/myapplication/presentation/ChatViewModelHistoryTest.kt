package com.example.myapplication.presentation

import android.app.Application
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.runtime.HistoryRecoveryStatus
import com.example.myapplication.agent.runtime.RuntimeController
import com.example.myapplication.agent.runtime.RuntimeHistoryPage
import com.example.myapplication.agent.runtime.RuntimePendingApproval
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelHistoryTest {
    private fun TestScope.viewModel(controller: RuntimeController) = ChatViewModel(
        Application(), FakeAgentGateway(), sessionStore = null, scope = backgroundScope,
        uptimeMs = { testScheduler.currentTime }, runtime = controller,
    )

    private fun session(id: String) = ChatSession(id = id, title = id, conversationBlocks = emptyList())

    @Test fun unavailableRowIsNotOpenedAndSecondPageReplacesFirst() = runTest {
        val owner = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
        try {
            val a = session("recent")
            val broken = session("damaged")
            val large = session("too-large")
            val b = session("archive")
            val opened = mutableListOf<String>()
            val remote = object : RuntimeController by owner {
                override suspend fun historyPage(offset: Int) = if (offset == 0) {
                    RuntimeHistoryPage(
                        listOf(a, broken, large), setOf(broken.id), nextOffset = 12, limited = true,
                        recoveryStatus = mapOf(large.id to HistoryRecoveryStatus.TOO_LARGE),
                    )
                } else {
                    RuntimeHistoryPage(listOf(b), offset = 12, previousOffset = 0)
                }

                override suspend fun openHistorySession(sessionId: String): Boolean {
                    opened += sessionId
                    return false
                }
            }
            val vm = viewModel(remote)
            vm.openSessionDrawer()
            vm.showHistoryPage()
            runCurrent()
            assertEquals(listOf(a, broken, large), vm.historyDrawer.value.page?.sessions)
            assertEquals(setOf(broken.id), vm.historyDrawer.value.page?.unavailableSessionIds)
            vm.openHistorySession(broken.id)
            vm.openHistorySession(large.id)
            runCurrent()
            assertTrue(opened.isEmpty())
            vm.requestHistoryPage(12)
            runCurrent()
            assertEquals(listOf(b), vm.historyDrawer.value.page?.sessions)
            vm.openHistorySession(a.id)
            vm.openHistorySession(b.id)
            runCurrent()
            assertEquals(listOf(b.id), opened)
            assertTrue(vm.historyDrawer.value.selectionFailed)
            assertFalse(vm.historyDrawer.value.pageFailed)
            assertTrue(vm.uiState.value.isSessionDrawerOpen)
        } finally {
            owner.shutdown()
        }
    }

    @Test fun outOfOrderSelectionAndDismissedDrawerCannotConsumeNewDrawer() = runTest {
        val owner = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
        try {
            val a = session("slow")
            val b = session("fast")
            val replies = mapOf(a.id to CompletableDeferred<Boolean>(), b.id to CompletableDeferred<Boolean>())
            val remote = object : RuntimeController by owner {
                override suspend fun historyPage(offset: Int) = RuntimeHistoryPage(listOf(a, b))
                override suspend fun openHistorySession(sessionId: String) = replies.getValue(sessionId).await()
            }
            val vm = viewModel(remote)
            vm.openSessionDrawer()
            vm.showHistoryPage()
            runCurrent()
            vm.openHistorySession(a.id)
            vm.openHistorySession(b.id)
            runCurrent()
            replies.getValue(a.id).complete(true)
            runCurrent()
            assertTrue(vm.uiState.value.isSessionDrawerOpen)
            assertEquals(b.id, vm.historyDrawer.value.openingId)
            vm.closeSessionDrawer()
            vm.openSessionDrawer()
            vm.showHistoryPage()
            runCurrent()
            replies.getValue(b.id).complete(true)
            runCurrent()
            assertTrue(vm.uiState.value.isSessionDrawerOpen)
            assertNull(vm.historyDrawer.value.openingId)
            assertEquals(listOf(a, b), vm.historyDrawer.value.page?.sessions)
        } finally {
            owner.shutdown()
        }
    }

    @Test fun hiddenApprovalHasOnlyExactDenyAndStillPermitsStop() = runTest {
        val owner = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
        try {
            val snapshot = owner.state.value
            val id = snapshot.activeSessionId
            val risk = RiskAssessment(rememberable = false)
            val updates = MutableStateFlow(snapshot)
            val actions = mutableListOf<String>()
            val remote = object : RuntimeController by owner {
                override val state = updates
                override fun rejectTask(sessionId: String, requestId: String): Boolean {
                    actions += "reject:$sessionId:$requestId"
                    return true
                }
                override fun approveTask(sessionId: String, requestId: String): Boolean {
                    actions += "approve:$sessionId:$requestId"
                    return true
                }
                override fun approveTaskAndRemember(sessionId: String, requestId: String): Boolean {
                    actions += "remember:$sessionId:$requestId"
                    return true
                }
                override fun stopTask(sessionId: String) {
                    actions += "stop:$sessionId"
                }
            }
            val vm = viewModel(remote)
            vm.openSessionDrawer()
            vm.showHistoryPage()
            runCurrent()
            val pending = RuntimePendingApproval(id, "", risk, requestId = "hidden-id")
            updates.value = snapshot.copy(tasks = mapOf(id to snapshot.activeTask.copy(
                isExecuting = true, pendingApproval = pending, approvalDetailsUnavailable = true,
            )))
            runCurrent()
            assertFalse(vm.uiState.value.isSessionDrawerOpen)
            assertFalse(vm.uiState.value.isApprovalFocus)
            assertNull(vm.uiState.value.pendingApproval)
            val exact = checkNotNull(vm.uiState.value.hiddenApprovalTarget)
            vm.rejectHiddenApproval(exact.copy(requestId = "stale"))
            val forgedUiApproval = PendingApproval("", risk, runtimeRequestId = exact.requestId, runtimeSessionId = id)
            vm.approvePending(forgedUiApproval)
            vm.approvePendingAndRemember(forgedUiApproval)
            vm.rejectHiddenApproval(exact)
            vm.stopAgent()
            runCurrent()
            assertEquals(listOf("reject:$id:hidden-id", "stop:$id"), actions)
        } finally {
            owner.shutdown()
        }
    }

    @Test fun generationChangeWhilePagingRefreshesFromTheFirstPage() = runTest {
        val owner = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
        val requested = mutableListOf<Int>()
        var generation = "old"
        try {
            val remote = object : RuntimeController by owner {
                override suspend fun historyPage(offset: Int): RuntimeHistoryPage {
                    requested += offset
                    return RuntimeHistoryPage(listOf(session("$generation-$offset")), offset = offset,
                        previousOffset = 0.takeIf { offset > 0 }, nextOffset = 12.takeIf { offset == 0 },
                        generation = generation)
                }
            }
            val vm = viewModel(remote)
            vm.openSessionDrawer()
            vm.showHistoryPage()
            runCurrent()
            generation = "new"
            vm.requestHistoryPage(12)
            runCurrent()
            assertEquals(listOf(0, 12, 0), requested)
            assertEquals("new-0", vm.historyDrawer.value.page?.sessions?.single()?.id)
            assertNull(vm.historyDrawer.value.page?.previousOffset)
        } finally {
            owner.shutdown()
        }
    }

    @Test fun oldApprovalGestureCannotTintOrApproveAReplacementWithIdenticalCommand() = runTest {
        val owner = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
        try {
            val snapshot = owner.state.value
            val id = snapshot.activeSessionId
            val updates = MutableStateFlow(snapshot)
            val approved = mutableListOf<String>()
            val remote = object : RuntimeController by owner {
                override val state = updates
                override fun approveTask(sessionId: String, requestId: String): Boolean {
                    approved += requestId
                    return true
                }
            }
            fun pending(key: String) = snapshot.copy(tasks = mapOf(id to snapshot.activeTask.copy(
                isExecuting = true,
                pendingApproval = RuntimePendingApproval(id, "fixture", RiskAssessment(commandText = "same"), requestId = key),
            )))
            val vm = viewModel(remote)
            updates.value = pending("first")
            runCurrent()
            val old = checkNotNull(vm.uiState.value.pendingApproval)
            vm.onApprovalProgress(0.8f, old)
            assertEquals(0.8f, vm.uiState.value.approvalProgress, 0f)
            updates.value = pending("replacement")
            runCurrent()
            assertEquals(0f, vm.uiState.value.approvalProgress, 0f)
            vm.onApprovalProgress(1f, old)
            vm.approvePending(old)
            assertEquals(0f, vm.uiState.value.approvalProgress, 0f)
            assertTrue(approved.isEmpty())
            vm.approvePending()
            assertEquals(listOf("replacement"), approved)
        } finally { owner.shutdown() }
    }

    @Test fun titleSearchCancelsOlderQueryAndRestoresOriginalPage() = runTest {
        val owner = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
        val calls = mutableListOf<String>()
        try {
            val remote = object : RuntimeController by owner {
                override suspend fun historyPage(offset: Int): RuntimeHistoryPage {
                    calls += "page:$offset"
                    return RuntimeHistoryPage(listOf(session("regular-$offset")), offset = offset,
                        nextOffset = 12.takeIf { offset == 0 })
                }
                override suspend fun historySearch(query: String, offset: Int): RuntimeHistoryPage {
                    calls += "search:$query:$offset"
                    return RuntimeHistoryPage(listOf(session("match-$query")))
                }
            }
            val vm = viewModel(remote)
            vm.openSessionDrawer()
            vm.showHistoryPage()
            runCurrent()
            vm.requestHistoryPage(12)
            runCurrent()
            vm.setHistoryQuery("old")
            vm.setHistoryQuery("竹径")
            advanceTimeBy(180)
            runCurrent()
            assertEquals("match-竹径", vm.historyDrawer.value.page?.sessions?.single()?.id)
            vm.setHistoryQuery("")
            runCurrent()
            assertEquals(listOf("page:0", "page:12", "search:竹径:0", "page:12"), calls)
            assertEquals(12, vm.historyDrawer.value.page?.offset)
        } finally { owner.shutdown() }
    }

    @Test fun independentChatDraftsSurviveDrawingANewViewModelOverTheSameOwner() = runTest {
        val owner = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
        try {
            val first = owner.state.value.activeSessionId
            val second = owner.createSession("other").id
            val vm = viewModel(owner)
            runCurrent()
            vm.changeDraft("first chat")
            vm.addDraftImage("data:image/png;base64,first")
            assertTrue(owner.switchSession(second))
            runCurrent()
            assertEquals("", vm.uiState.value.draft.text)
            vm.changeDraft("second chat")
            val recreated = viewModel(owner)
            runCurrent()
            assertEquals("second chat", recreated.uiState.value.draft.text)
            assertTrue(owner.switchSession(first))
            runCurrent()
            assertEquals("first chat", recreated.uiState.value.draft.text)
            assertEquals(listOf("data:image/png;base64,first"), recreated.uiState.value.draft.attachedImages)
        } finally { owner.shutdown() }
    }
}
