package com.example.myapplication.presentation

import android.app.Application
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.runtime.RuntimeController
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelRemoteQueueTest {
    @Test fun slowWorkerKeepsDraftEditableAndSerializesDoubleSendAndSwitch() = runTest {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { io ->
            val kernel = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
            val old = kernel.state.value.activeSessionId
            val next = kernel.createSession("next").id
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val switched = CountDownLatch(1)
            val events = java.util.concurrent.CopyOnWriteArrayList<String>()
            val remote = object : RuntimeController by kernel {
                override val requiresAsyncCommands = true
                override fun startTask(sessionId: String, prompt: String, imageDataUrls: List<String>): Boolean {
                    events += "start:$sessionId:$prompt:${imageDataUrls.size}"
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return true
                }
                override fun switchSession(sessionId: String): Boolean {
                    events += "switch:$sessionId"
                    return kernel.switchSession(sessionId).also { switched.countDown() }
                }
            }
            val vm = ChatViewModel(Application(), ChatViewModel.Companion.RuntimeObserverGateway(remote),
                sessionStore = null, scope = backgroundScope, ioDispatcher = io,
                uptimeMs = { testScheduler.currentTime }, runtime = remote)
            try {
                vm.openTextInput()
                vm.changeDraft("first")
                vm.addDraftImage("data:image/png;base64,AA==")
                vm.submitDraft()
                runCurrent()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                vm.submitDraft()
                vm.changeDraft("new edit while waiting")
                vm.switchToSession(next)
                runCurrent()
                assertEquals("new edit while waiting", vm.uiState.value.draft.text)
                assertTrue(vm.uiState.value.draft.isOpen)
                assertEquals(listOf("start:$old:first:1"), events)
                release.countDown()
                // Worker completion returns to the VM dispatcher, which then dispatches the switch.
                repeat(20) {
                    if (switched.count != 0L) {
                        runCurrent()
                        switched.await(50, TimeUnit.MILLISECONDS)
                    }
                }
                runCurrent()
                assertEquals(listOf("start:$old:first:1", "switch:$next"), events)
                assertEquals("new edit while waiting", vm.uiState.value.draft.text)
                assertEquals(next, vm.uiState.value.activeSessionId)
            } finally {
                release.countDown()
                kernel.shutdown()
            }
        }
    }

    @Test fun lateAcceptanceFromAnotherSessionDoesNotClearUnchangedDraft() = runTest {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { io ->
            val kernel = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
            val next = kernel.createSession("next").id
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val completed = CountDownLatch(1)
            val remote = object : RuntimeController by kernel {
                override val requiresAsyncCommands = true
                override fun startTask(sessionId: String, prompt: String, imageDataUrls: List<String>): Boolean {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return true
                }
                override fun stopTask(sessionId: String) { completed.countDown() }
            }
            val vm = ChatViewModel(Application(), ChatViewModel.Companion.RuntimeObserverGateway(remote),
                sessionStore = null, scope = backgroundScope, ioDispatcher = io,
                uptimeMs = { testScheduler.currentTime }, runtime = remote)
            try {
                vm.openTextInput()
                vm.changeDraft("keep me")
                vm.submitDraft()
                runCurrent()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                // A detached owner may publish a session change asynchronously, before replying.
                kernel.switchSession(next)
                runCurrent()
                assertEquals(next, vm.uiState.value.activeSessionId)
                vm.stopAgent() // sentinel queued behind acceptance
                release.countDown()
                repeat(40) {
                    runCurrent()
                    if (completed.count != 0L) completed.await(25, TimeUnit.MILLISECONDS)
                }
                assertEquals(0L, completed.count)
                assertEquals("keep me", vm.uiState.value.draft.text)
                assertTrue(vm.uiState.value.draft.isOpen)
            } finally {
                release.countDown()
                kernel.shutdown()
            }
        }
    }
}
