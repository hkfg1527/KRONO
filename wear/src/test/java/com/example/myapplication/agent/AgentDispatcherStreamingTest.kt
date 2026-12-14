package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.ConversationBlock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** 下一段必须等上一段的回调到达才会发送，整包读取无法通过。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherStreamingTest {
    @Test fun closesThoughtInFirstContentSnapshotWhileConnectionRemainsOpen() = exerciseStream("data: ")

    @Test fun newlineDelimitedGatewayPublishesEachChunkWithoutWaitingForEof() = exerciseStream("")

    private fun exerciseStream(prefix: String) = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "test"
                streamMode = true
                showThoughtChain = true
                requestRetries = 0
            }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            val states = LinkedBlockingQueue<AgentExecutionState>()
            val job = async(Dispatchers.IO) { dispatcher.executeUserPrompt("测试") { states.offer(it) } }
            fun awaitState(check: (AgentExecutionState) -> Boolean): AgentExecutionState {
                while (true) {
                    val state = states.poll(3, TimeUnit.SECONDS) ?: error("未发下一段时，前一段仍未上屏")
                    if (check(state)) return state
                }
            }
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                val length = headers.first { it.startsWith("Content-Length:", true) }.substringAfter(':').trim().toInt()
                assertTrue(input.readTextOfLength(length).contains("\"stream\":true"))
                val out = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                val type = if (prefix.isEmpty()) "application/x-ndjson" else "text/event-stream"
                out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nConnection: close\r\n\r\n")
                fun chunk(key: String, text: String) {
                    out.write("""${prefix}{"choices":[{"delta":{"$key":"$text"}}]}""" + "\n\n")
                    out.flush()
                }
                chunk("reasoning_content", "摘")
                val first = awaitState { it.thoughtChain == "摘" }.conversationBlocks.last() as ConversationBlock.Thought
                assertTrue(first.isStreaming)
                chunk("reasoning_content", "要")
                val second = awaitState { it.thoughtChain == "摘要" }.conversationBlocks.last() as ConversationBlock.Thought
                assertEquals(first.id, second.id)
                chunk("content", "答")
                val answering = awaitState { it.finalResponse == "答" }
                assertFalse(answering.isFinished)
                assertTrue((answering.conversationBlocks.last() as ConversationBlock.Text).isStreaming)
                val closed = answering.conversationBlocks.filterIsInstance<ConversationBlock.Thought>().single()
                assertFalse("首个正文快照必须已经停止思考计时", closed.isStreaming)
                assertFalse(answering.isThinking)
                chunk("content", "案")
                val next = awaitState { it.finalResponse == "答案" }
                assertEquals(closed, next.conversationBlocks.filterIsInstance<ConversationBlock.Thought>().single())
                // 可能与标签前缀重合的最后一个字符，必须在 finish_reason 时提交，不能等下一包。
                out.write("""${prefix}{"choices":[{"delta":{"content":"<"},"finish_reason":"stop"}]}""" + "\n\n")
                out.flush()
                val finished = awaitState { s ->
                    val text = s.conversationBlocks.last() as? ConversationBlock.Text
                    text?.content == "答案<" && !text.isStreaming
                }
                assertEquals("答案<", finished.finalResponse)
                out.write("data: [DONE]\n\n")
                out.flush()
                val done = awaitState { it.isFinished }
                assertEquals(closed, done.conversationBlocks.filterIsInstance<ConversationBlock.Thought>().single())
                assertFalse((done.conversationBlocks.last() as ConversationBlock.Text).isStreaming)
            }
            job.await()
        }
    }

    private fun java.io.Reader.readTextOfLength(size: Int): String {
        val buffer = CharArray(size)
        var offset = 0
        while (offset < size) {
            val count = read(buffer, offset, size - offset)
            check(count > 0)
            offset += count
        }
        return String(buffer)
    }
}
