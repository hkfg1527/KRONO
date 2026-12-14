package com.example.myapplication.presentation

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelStore
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.ReplySpeaker
import com.example.myapplication.agent.contract.ConversationBlock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class HardeningRecordingSpeaker(context: Context) : ReplySpeaker(context) {
    var stopCount = 0
        private set

    override fun stop() {
        stopCount += 1
    }
}

class ChatViewModelHardeningTest {

    @Test
    fun submitDraftWhileExecutingPreservesDraftTextAndAttachedImages() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gateway = object : FakeAgentGateway() {
            override suspend fun send(
                prompt: String,
                existingBlocks: List<ConversationBlock>,
                onStateUpdate: (AgentExecutionState) -> Unit
            ) {
                super.send(prompt, existingBlocks, onStateUpdate)
                gate.await()
            }
        }
        val vm = ChatViewModel(
            application = Application(),
            gateway = gateway,
            sessionStore = null,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
            approvalWaitTimeoutMs = 0L
        )
        vm.triggerAgent("第一轮执行")
        runCurrent()
        assertTrue(vm.uiState.value.isExecuting)

        vm.openTextInput()
        vm.changeDraft("重要草稿")
        vm.addDraftImage("data:image/png;base64,AAA")
        vm.submitDraft()
        runCurrent()

        assertEquals("执行中误点发送不得清空草稿文本", "重要草稿", vm.uiState.value.draft.text)
        assertEquals("执行中误点发送不得清空附件图片", listOf("data:image/png;base64,AAA"), vm.uiState.value.draft.attachedImages)
        assertTrue("输入弹窗应保持打开以免丢草稿", vm.uiState.value.draft.isOpen)
        assertEquals(listOf("第一轮执行"), gateway.sentPrompts)
        assertNotNull("应给出执行中不可发送提示", vm.uiState.value.notice)

        gate.complete(Unit)
    }

    @Test
    fun onClearedStopsGatewayExecution() = runTest {
        val gateway = FakeAgentGateway()
        val vm = ChatViewModel(
            application = Application(),
            gateway = gateway,
            sessionStore = null,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
            approvalWaitTimeoutMs = 0L
        )
        val store = ViewModelStore()
        store.put("chat", vm)
        store.clear()

        assertEquals("ViewModel 销毁时必须中止在途 gateway 任务", 1, gateway.stopCount)
    }

    @Test
    fun switchToSessionWhileExecutingStopsReplySpeaker() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gateway = object : FakeAgentGateway() {
            override suspend fun send(
                prompt: String,
                existingBlocks: List<ConversationBlock>,
                onStateUpdate: (AgentExecutionState) -> Unit
            ) {
                super.send(prompt, existingBlocks, onStateUpdate)
                gate.await()
            }
        }
        val vm = ChatViewModel(
            application = Application(),
            gateway = gateway,
            sessionStore = null,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
            approvalWaitTimeoutMs = 0L
        )
        val speaker = HardeningRecordingSpeaker(Application())
        val field = ChatViewModel::class.java.getDeclaredField("replySpeaker")
        field.isAccessible = true
        field.set(vm, speaker)

        val firstSessionId = vm.uiState.value.activeSessionId
        vm.createNewSession()
        vm.triggerAgent("正在执行")
        runCurrent()
        assertTrue(vm.uiState.value.isExecuting)

        vm.switchToSession(firstSessionId)

        assertEquals("切会话中止执行时必须同步闭麦 ReplySpeaker", 1, speaker.stopCount)
        assertEquals(1, gateway.stopCount)
        gate.complete(Unit)
    }
}
