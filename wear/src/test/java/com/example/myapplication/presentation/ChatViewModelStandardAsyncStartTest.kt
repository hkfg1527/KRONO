package com.example.myapplication.presentation

import android.app.Application
import com.example.myapplication.R
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.runtime.RuntimeController
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelStandardAsyncStartTest {

    @Test
    fun standardModeDispatchesStartTaskOntoIoDispatcherAndGuardsDoubleSubmit() = runTest {
        val ioThreadName = AtomicReference<String>()
        val callerThreadName = Thread.currentThread().name
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<String>()

        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "standard-io-worker").also { ioThreadName.set(it.name) }
        }.asCoroutineDispatcher().use { io ->
            val kernel = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
            val startThreads = CopyOnWriteArrayList<String>()
            val controller = object : RuntimeController by kernel {
                override val requiresAsyncCommands = false
                override fun startTask(sessionId: String, prompt: String, imageDataUrls: List<String>): Boolean {
                    startThreads += Thread.currentThread().name
                    calls += prompt
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return true
                }
            }
            val vm = ChatViewModel(
                application = Application(),
                gateway = ChatViewModel.Companion.RuntimeObserverGateway(controller),
                sessionStore = null,
                scope = backgroundScope,
                ioDispatcher = io,
                runtime = controller,
            )
            try {
                // 发起请求必须立刻返回，不阻塞调用线程
                assertTrue(vm.triggerAgent("first"))
                runCurrent()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertTrue("expected thread starting with standard-io-worker, got $startThreads", startThreads.single().startsWith("standard-io-worker"))
                assertTrue("startTask 不得在调用线程上执行", startThreads.single() != callerThreadName)

                // 启动仍在 IO 线程执行期间重复提交必须被拒绝并提示忙碌
                assertFalse(vm.triggerAgent("duplicate"))
                assertEquals(R.string.ui_send_busy, vm.uiState.value.notice?.textRes)
                assertEquals(listOf("first"), calls)

                release.countDown()
                repeat(20) {
                    runCurrent()
                    Thread.sleep(5)
                }
                assertEquals(listOf("first"), calls)
            } finally {
                release.countDown()
                kernel.shutdown()
            }
        }
    }

    @Test
    fun stopBeforeAndDuringAsyncStandardStartPreventsTaskFromRunning() = runTest {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { io ->
            val kernel = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
            val startCalls = CopyOnWriteArrayList<String>()
            val stopCalls = CopyOnWriteArrayList<String>()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val controller = object : RuntimeController by kernel {
                override val requiresAsyncCommands = false
                override fun startTask(sessionId: String, prompt: String, imageDataUrls: List<String>): Boolean {
                    startCalls += prompt
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return true
                }

                override fun stopTask(sessionId: String) {
                    stopCalls += sessionId
                }
            }
            val vm = ChatViewModel(
                application = Application(),
                gateway = ChatViewModel.Companion.RuntimeObserverGateway(controller),
                sessionStore = null,
                scope = backgroundScope,
                ioDispatcher = io,
                runtime = controller,
            )
            try {
                // 1) IO 启动尚未运行前点击停止：必须直接跳过 startTask
                assertTrue(vm.triggerAgent("cancelled-before-start"))
                vm.stopAgent()
                runCurrent()
                repeat(10) {
                    runCurrent()
                    Thread.sleep(5)
                }
                assertTrue("停止后排队的 startTask 不得再执行", startCalls.isEmpty())
                val beforeCount = stopCalls.size

                // 2) startTask 已在 IO 线程运行期间点击停止：返回 true 后必须立即补发 stopTask
                assertTrue(vm.triggerAgent("cancelled-mid-start"))
                runCurrent()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                vm.stopAgent()
                release.countDown()
                repeat(30) {
                    runCurrent()
                    if (stopCalls.size < beforeCount + 2) Thread.sleep(5)
                }
                assertEquals(listOf("cancelled-mid-start"), startCalls)
                assertTrue("startTask 返回后必须补发 stopTask", stopCalls.size >= beforeCount + 2)
            } finally {
                release.countDown()
                kernel.shutdown()
            }
        }
    }

    @Test
    fun externalPromptWaitsForAsyncStandardAcceptanceAndReleasesOnRejection() = runTest {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { io ->
            val kernel = AgentRuntime(null, { FakeAgentGateway() }, scope = backgroundScope)
            val acceptNext = AtomicBoolean(false)
            val consumed = CopyOnWriteArrayList<Long>()
            val controller = object : RuntimeController by kernel {
                override val requiresAsyncCommands = false
                override fun startTask(sessionId: String, prompt: String, imageDataUrls: List<String>): Boolean =
                    acceptNext.get()
            }
            val vm = ChatViewModel(
                application = Application(),
                gateway = ChatViewModel.Companion.RuntimeObserverGateway(controller),
                sessionStore = null,
                scope = backgroundScope,
                ioDispatcher = io,
                runtime = controller,
            )
            try {
                val external = ExternalPrompt(seq = 9L, text = "查日程")
                // 异步模式下不得提前返回 true 清掉 externalPrompt
                assertFalse(vm.consumeExternalPrompt(external) { consumed += it })
                repeat(20) {
                    runCurrent()
                    Thread.sleep(5)
                }
                assertTrue("被拒绝时不得触发 onAsyncConsumed", consumed.isEmpty())

                // 拒绝后 seq 已释放，允许重试并在真正接收后回调 onAsyncConsumed
                acceptNext.set(true)
                assertFalse(vm.consumeExternalPrompt(external) { consumed += it })
                repeat(20) {
                    runCurrent()
                    if (consumed.isEmpty()) Thread.sleep(5)
                }
                assertEquals(listOf(9L), consumed)
            } finally {
                kernel.shutdown()
            }
        }
    }
}
