package com.example.myapplication.agent

import com.example.myapplication.agent.contract.ConversationBlock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class StreamSlowConsumerR8Test {
    @Test fun realSseParsingAndConflationKeepTerminalTailForSlowConsumer() = runTest {
        val parser = StreamAccumulator()
        val gate = StreamFrameGate(100, 48)
        val latest = MutableStateFlow(ConversationBlock.Text("turn", "", isStreaming = true))
        val observed = mutableListOf<ConversationBlock.Text>()
        backgroundScope.launch { latest.collect { observed.add(it); delay(35) } }
        runCurrent()
        for (i in 0 until 420) {
            val delta = JSONObject().put("content", "夜🌱")
            parser.applyLine("""data: {"choices":[{"delta":${delta}}]}""")
            if (gate.allow(parser.contentLength, i.toLong())) {
                latest.value = ConversationBlock.Text("turn", parser.content, isStreaming = true)
            }
            if (i % 40 == 0) advanceTimeBy(12)
        }
        parser.applyLine("data: [DONE]")
        assertTrue(gate.allow(parser.contentLength, 420, structural = true))
        latest.value = ConversationBlock.Text("turn", parser.content, isStreaming = false)
        advanceTimeBy(80)
        assertEquals("夜🌱".repeat(420), observed.last().content)
        assertFalse(observed.last().isStreaming)
        assertTrue(observed.size < 20)
        println("slow reader: ${observed.size} delivered frames, one conflated latest frame")
    }

    @Test fun stoppedOrEmptyTurnNeverUsesPriorTurnAsSpeechFallback() {
        val previous = ConversationBlock.Text("prior", "previous answer")
        val ask = ConversationBlock.Text("new", "new prompt", isUser = true)
        val stream = ConversationBlock.Text("partial", "incomplete", isStreaming = true)
        assertNull(ReplySpeech.spokenText(true, listOf(previous, ask)))
        assertNull(ReplySpeech.spokenText(true, listOf(previous, ask, stream)))
        assertNull(ReplySpeech.spokenText(false, listOf(previous, ask, stream.copy(isStreaming = false))))
        assertEquals("finished", ReplySpeech.spokenText(true,
            listOf(previous, ask, stream.copy(content = "finished", isStreaming = false))))
    }
}
