package com.example.myapplication.presentation

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelStore
import com.example.myapplication.R
import com.example.myapplication.agent.AgentDisplayPreferences
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ReplySpeaker
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.agent.runtime.AgentRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class RuntimeTestSpeaker(context: Context) : ReplySpeaker(context) {
    var stopCount = 0
        private set

    override fun stop() {
        stopCount += 1
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelRuntimeTest {
    @Test
    fun drawerStopsOnlyChosenBackgroundTaskAndKeepsForegroundToolRunning() = runTest {
        val runtime = AgentRuntime(null, {
            object : FakeAgentGateway() {
                override suspend fun send(
                    prompt: String,
                    existingBlocks: List<ConversationBlock>,
                    onStateUpdate: (AgentExecutionState) -> Unit
                ) {
                    onStateUpdate(AgentExecutionState(prompt, isExecutingTool = true))
                    kotlinx.coroutines.awaitCancellation()
                }
            }
        }, scope = backgroundScope, maxConcurrentTasks = { 2 })
        val vm = ChatViewModel(Application(), ChatViewModel.Companion.RuntimeObserverGateway(runtime),
            sessionStore = null, scope = backgroundScope, runtime = runtime)
        val first = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(first, "background"))
        val second = runtime.createSession("foreground").id
        assertTrue(runtime.switchSession(second))
        assertTrue(runtime.startTask(second, "foreground"))
        runCurrent()
        vm.stopDrawerTask(first)
        runCurrent()
        assertTrue(runtime.state.value.tasks.getValue(first).isExecuting)
        vm.openSessionDrawer()
        assertEquals(R.string.ui_live_tool, vm.uiState.value.taskPhases[first])
        vm.stopDrawerTask(first)
        runCurrent()
        assertFalse(runtime.state.value.tasks[first]?.isExecuting == true)
        assertNull(vm.uiState.value.taskPhases[first])
        assertTrue(runtime.state.value.tasks.getValue(second).isExecuting)
        assertEquals(second, vm.uiState.value.activeSessionId)
        assertTrue(vm.uiState.value.isSessionDrawerOpen)
        runtime.shutdown()
    }

    @Test
    fun rejectedBackgroundCapacityKeepsDraftImagesAndExternalPromptRetryable() = runTest {
        val gateways = mutableListOf<FakeAgentGateway>()
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = {
                object : FakeAgentGateway() {
                    override suspend fun send(
                        prompt: String,
                        existingBlocks: List<ConversationBlock>,
                        onStateUpdate: (AgentExecutionState) -> Unit
                    ) {
                        super.send(prompt, existingBlocks, onStateUpdate)
                        // Keep the slot occupied until stopTask, just like an in-flight request.
                        kotlinx.coroutines.awaitCancellation()
                    }
                }.also { gateways += it }
            },
            scope = backgroundScope,
            maxConcurrentTasks = { 1 }
        )
        val vm = ChatViewModel(
            application = Application(),
            gateway = ChatViewModel.Companion.RuntimeObserverGateway(runtime),
            sessionStore = null,
            scope = backgroundScope,
            runtime = runtime
        )
        val first = runtime.state.value.activeSessionId
        assertTrue(runtime.startTask(first, "busy"))
        val second = runtime.createSession("second").id
        assertTrue(runtime.switchSession(second))
        runCurrent()
        vm.openTextInput()
        vm.changeDraft("保留这段文字")
        vm.addDraftImage("data:image/png;base64,AA==")
        val draft = vm.uiState.value.draft
        vm.submitDraft()
        runCurrent()
        assertEquals(draft, vm.uiState.value.draft)
        assertNotNull(vm.uiState.value.notice)
        val external = ExternalPrompt(seq = 7L, text = "查天气")
        assertFalse(vm.consumeExternalPrompt(external))
        runtime.stopTask(first)
        runCurrent()
        vm.submitDraft()
        runCurrent()
        assertFalse(vm.uiState.value.draft.isOpen)
        assertEquals(listOf("保留这段文字"), gateways.last().sentPrompts)
        runtime.stopTask(second)
        runCurrent()
        assertTrue(vm.consumeExternalPrompt(external))
        runCurrent()
        assertEquals(listOf("保留这段文字", "查天气"), gateways.last().sentPrompts)
        runtime.shutdown()
    }

    @Test
    fun destroyingViewModelKeepsTaskRunningAndReattachedViewModelReceivesApprovalAndCompletion() = runTest {
        val prefs = AgentPreferences(FakeSharedPreferences()).apply { sessionRetentionDays = 0 }
        val approvalResult = CompletableDeferred<Boolean>()
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = {
                object : FakeAgentGateway() {
                    override suspend fun send(
                        prompt: String,
                        existingBlocks: List<ConversationBlock>,
                        onStateUpdate: (AgentExecutionState) -> Unit
                    ) {
                        super.send(prompt, existingBlocks, onStateUpdate)
                        val allowed = requestApproval(
                            "run_shell",
                            RiskAssessment(aiRiskLevel = RiskLevel.MEDIUM, commandText = "id", rememberable = false)
                        )
                        approvalResult.complete(allowed)
                        onStateUpdate(
                            AgentExecutionState(
                                prompt = prompt,
                                conversationBlocks = existingBlocks + ConversationBlock.Text("done", "allowed=$allowed"),
                                isFinished = true
                            )
                        )
                    }
                }
            },
            displayPreferences = { AgentDisplayPreferences(sessionRetentionDays = prefs.sessionRetentionDays) },
            updatePreferences = { it(prefs) },
            rememberKeyProvider = ApprovalRememberPolicy::keyOf,
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            approvalWaitTimeoutMs = 0L,
            approvalCollapseMs = 0L
        )

        val vm1 = ChatViewModel(
            application = Application(),
            gateway = ChatViewModel.Companion.RuntimeObserverGateway(runtime),
            sessionStore = null,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
            runtime = runtime
        )
        assertTrue(vm1.triggerAgent("背景运行"))
        runCurrent()
        assertTrue(vm1.uiState.value.isExecuting)
        assertNotNull(vm1.uiState.value.pendingApproval)

        // Simulate Activity/ViewModel destruction: runtime task MUST survive.
        val store1 = ViewModelStore()
        store1.put("chat", vm1)
        store1.clear()
        runCurrent()
        assertTrue(runtime.state.value.hasActiveTasks)
        assertFalse(approvalResult.isCompleted)

        // Re-attach a fresh ViewModel and approve the waiting task.
        val vm2 = ChatViewModel(
            application = Application(),
            gateway = ChatViewModel.Companion.RuntimeObserverGateway(runtime),
            sessionStore = null,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
            runtime = runtime
        )
        runCurrent()
        assertTrue(vm2.uiState.value.isExecuting)
        assertEquals("id", vm2.uiState.value.pendingApproval?.command)

        vm2.approvePending()
        runCurrent()
        assertTrue(approvalResult.await())
        assertFalse(vm2.uiState.value.isExecuting)
        assertEquals("allowed=true", (vm2.uiState.value.blocks.last() as ConversationBlock.Text).content)
    }

    @Test
    fun switchingSessionKeepsBackgroundTaskAliveWhileStoppingSpeakerAndIsolatingStopAndTimeoutNotice() = runTest {
        val prefs = AgentPreferences(FakeSharedPreferences()).apply { sessionRetentionDays = 0 }
        val gateB = CompletableDeferred<Unit>()
        val runtime = AgentRuntime(
            sessionStore = null,
            gatewayFactory = {
                object : FakeAgentGateway() {
                    override suspend fun send(
                        prompt: String,
                        existingBlocks: List<ConversationBlock>,
                        onStateUpdate: (AgentExecutionState) -> Unit
                    ) {
                        super.send(prompt, existingBlocks, onStateUpdate)
                        if (prompt == "wait-approval-a") {
                            val ok = requestApproval(
                                "run_shell",
                                RiskAssessment(aiRiskLevel = RiskLevel.HIGH, commandText = "ls", rememberable = false)
                            )
                            onStateUpdate(
                                AgentExecutionState(
                                    prompt = prompt,
                                    conversationBlocks = existingBlocks + ConversationBlock.Text("a", "ok=$ok"),
                                    isFinished = true
                                )
                            )
                        } else {
                            gateB.await()
                            onStateUpdate(
                                AgentExecutionState(
                                    prompt = prompt,
                                    conversationBlocks = existingBlocks + ConversationBlock.Text("b", "done-b"),
                                    isFinished = true
                                )
                            )
                        }
                    }
                }
            },
            displayPreferences = { AgentDisplayPreferences() },
            updatePreferences = { it(prefs) },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            approvalWaitTimeoutMs = 3_000L,
            approvalCollapseMs = 0L
        )

        val vm = ChatViewModel(
            application = Application(),
            gateway = ChatViewModel.Companion.RuntimeObserverGateway(runtime),
            sessionStore = null,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
            runtime = runtime
        )
        val speaker = RuntimeTestSpeaker(Application())
        val field = ChatViewModel::class.java.getDeclaredField("replySpeaker")
        field.isAccessible = true
        field.set(vm, speaker)

        val sessionA = vm.uiState.value.activeSessionId
        assertTrue(vm.triggerAgent("wait-approval-a"))
        runCurrent()
        assertNotNull(vm.uiState.value.pendingApproval)

        // Switching to a new session stops TTS speaker without cancelling Session A.
        vm.createNewSession()
        runCurrent()
        val sessionB = vm.uiState.value.activeSessionId
        assertEquals(1, speaker.stopCount)
        assertNotNull(runtime.state.value.tasks[sessionA]?.pendingApproval)
        assertNull(vm.uiState.value.pendingApproval)

        // Start Task B and stop only Task B; Session A stays waiting.
        assertTrue(vm.triggerAgent("task-b"))
        runCurrent()
        vm.stopAgent()
        runCurrent()
        assertEquals(2, speaker.stopCount)
        assertNotNull(runtime.state.value.tasks[sessionA]?.pendingApproval)
        assertFalse(vm.uiState.value.isExecuting)

        // Switch back to Session A and wait for approval timeout notice.
        vm.switchToSession(sessionA)
        runCurrent()
        assertNotNull(vm.uiState.value.pendingApproval)
        advanceTimeBy(3_100L)
        runCurrent()
        assertEquals(R.string.ui_approval_timeout, vm.uiState.value.notice?.textRes)
        assertEquals(true, vm.uiState.value.notice?.isError)
        assertNull(vm.uiState.value.pendingApproval)
        gateB.complete(Unit)
    }
}
