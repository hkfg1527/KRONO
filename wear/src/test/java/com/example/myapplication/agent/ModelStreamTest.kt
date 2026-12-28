package com.example.myapplication.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 思考增量与正文增量的分流：两条通道各自累积，任何一侧缺省都不能污染另一侧。 */
class StreamEventMapperTest {

    @Test
    fun reasoningContentBecomesReasoningEvent() {
        assertEquals(
            listOf<StreamDelta>(StreamDelta.Reasoning("先看设备状态")),
            StreamEventMapper.eventsOf(DeltaFields(reasoningContent = "先看设备状态"))
        )
    }

    @Test
    fun reasoningAliasKeyProducesTheSameEvent() {
        assertEquals(
            listOf<StreamDelta>(StreamDelta.Reasoning("想一下")),
            StreamEventMapper.eventsOf(DeltaFields(reasoning = "想一下"))
        )
    }

    @Test
    fun reasoningWinsOverAliasWhenBothPresent() {
        assertEquals(
            listOf<StreamDelta>(StreamDelta.Reasoning("正式字段")),
            StreamEventMapper.eventsOf(DeltaFields(reasoningContent = "正式字段", reasoning = "别名"))
        )
    }

    @Test
    fun contentAndReasoningInOneChunkStayInTheirOwnChannel() {
        assertEquals(
            listOf<StreamDelta>(StreamDelta.Reasoning("思考"), StreamDelta.Content("正文")),
            StreamEventMapper.eventsOf(DeltaFields(reasoningContent = "思考", content = "正文"))
        )
    }

    @Test
    fun blankPiecesProduceNoEvents() {
        assertTrue(StreamEventMapper.eventsOf(DeltaFields(reasoningContent = "", content = "")).isEmpty())
        assertTrue(StreamEventMapper.eventsOf(DeltaFields(reasoningContent = null, reasoning = null)).isEmpty())
    }
}

/** 累加器：思考与正文分开存，工具调用分片拼成一条完整调用。 */
class StreamAccumulatorTest {

    @Test
    fun reasoningAndContentAccumulateIndependently() {
        val accumulator = StreamAccumulator()
        accumulator.applyAll(
            listOf(
                StreamDelta.Reasoning("先"),
                StreamDelta.Content("答"),
                StreamDelta.Reasoning("再"),
                StreamDelta.Content("复")
            )
        )
        assertEquals("先再", accumulator.reasoning)
        assertEquals("答复", accumulator.content)
    }

    @Test
    fun missingReasoningDeltasLeaveContentIntact() {
        val accumulator = StreamAccumulator()
        accumulator.applyAll(
            listOf(
                StreamDelta.Content("你好"),
                StreamDelta.Content("，我是手表助手")
            )
        )
        assertEquals("你好，我是手表助手", accumulator.content)
        assertEquals("", accumulator.reasoning)
    }

    @Test
    fun toolCallFragmentsAssembleIntoOneStructuredCall() {
        val accumulator = StreamAccumulator()
        accumulator.applyAll(
            listOf(
                StreamDelta.ToolCall(index = 0, id = "call_1", nameDelta = "get_device_status", argumentsDelta = ""),
                StreamDelta.ToolCall(index = 0, id = null, nameDelta = "", argumentsDelta = "{\"detail\":"),
                StreamDelta.ToolCall(index = 0, id = null, nameDelta = "", argumentsDelta = "true}")
            )
        )
        val calls = accumulator.toolCalls()
        assertEquals(1, calls.size)
        assertEquals("call_1", calls[0].id)
        assertEquals("get_device_status", calls[0].name)
        assertEquals("{\"detail\":true}", calls[0].arguments)
        // 工具调用分片不是正文：正文通道必须保持干净
        assertEquals("", accumulator.content)
    }

    @Test
    fun parallelToolCallsKeepTheirOwnIndexOrder() {
        val accumulator = StreamAccumulator()
        accumulator.applyAll(
            listOf(
                StreamDelta.ToolCall(0, "call_a", "vibrate_device", "{\"ms\":100}"),
                StreamDelta.ToolCall(1, "call_b", "get_device_status", "{}")
            )
        )
        val calls = accumulator.toolCalls()
        assertEquals(2, calls.size)
        assertEquals("vibrate_device", calls[0].name)
        assertEquals("{\"ms\":100}", calls[0].arguments)
        assertEquals("get_device_status", calls[1].name)
    }

    @Test
    fun namelessToolCallFragmentIsDropped() {
        val accumulator = StreamAccumulator()
        accumulator.applyAll(listOf(StreamDelta.ToolCall(0, null, "", "{\"detail\":true}")))
        assertTrue(accumulator.toolCalls().isEmpty())
    }

    @Test
    fun resetClearsBothChannels() {
        val accumulator = StreamAccumulator()
        accumulator.applyAll(
            listOf(
                StreamDelta.Reasoning("思考"),
                StreamDelta.Content("正文"),
                StreamDelta.ToolCall(0, "call_1", "vibrate_device", "{}")
            )
        )
        accumulator.reset()
        assertEquals("", accumulator.reasoning)
        assertEquals("", accumulator.content)
        assertTrue(accumulator.toolCalls().isEmpty())
    }

    @Test
    fun contentAndReasoningCacheStringsUntilNewNonEmptyAppend() {
        val accumulator = StreamAccumulator()
        accumulator.applyAll(listOf(StreamDelta.Reasoning("想"), StreamDelta.Content("答")))
        val r1 = accumulator.reasoning
        val c1 = accumulator.content
        assertTrue("无新增时 reasoning 必须复用缓存实例", accumulator.reasoning === r1)
        assertTrue("无新增时 content 必须复用缓存实例", accumulator.content === c1)

        accumulator.applyAll(listOf(StreamDelta.Reasoning(""), StreamDelta.Content("")))
        assertTrue("空增量不得使缓存失效", accumulator.reasoning === r1)
        assertTrue("空增量不得使缓存失效", accumulator.content === c1)

        accumulator.applyAll(listOf(StreamDelta.Content("案")))
        val c2 = accumulator.content
        assertEquals("答案", c2)
        assertTrue("更新后 content 再次读取复用新缓存", accumulator.content === c2)
        assertTrue("更新 content 不应使 reasoning 缓存失效", accumulator.reasoning === r1)

        accumulator.reset()
        assertEquals("", accumulator.reasoning)
        assertEquals("", accumulator.content)
        assertEquals(null, accumulator.error)
    }

    @Test
    fun terminalModelFailureDetectsRefusalFailedIncompleteAndBlockReasons() {
        // Refusal deltas + done replace without duplicating
        val refusal = StreamAccumulator()
        refusal.applyAll(
            listOf(
                StreamDelta.Reasoning("thinking only"),
                StreamDelta.Error("refusal", "I cannot ", terminal = false, onlyIfEmpty = true),
                StreamDelta.Error("refusal", "comply.", terminal = false, onlyIfEmpty = true),
                StreamDelta.Error("refusal", "I cannot comply.", terminal = true, onlyIfEmpty = true, replaceMessage = true),
                StreamDelta.Finish("completed"),
            )
        )
        val refusalMsg = terminalModelFailure(refusal)
        assertTrue("refusal 不得变为空白成功: $refusalMsg", refusalMsg != null && refusalMsg.contains("I cannot comply."))
        assertEquals(1, Regex(Regex.escape("I cannot comply.")).findAll(refusalMsg!!).count())

        // response.failed fails even with partial text
        val failed = StreamAccumulator()
        failed.applyAll(
            listOf(
                StreamDelta.Content("partial"),
                StreamDelta.Error("server_error", "upstream boom", terminal = true, onlyIfEmpty = false),
                StreamDelta.Finish("failed"),
            )
        )
        assertEquals("upstream boom", terminalModelFailure(failed))

        // response.incomplete fails even with partial text
        val incomplete = StreamAccumulator()
        incomplete.applyAll(
            listOf(
                StreamDelta.Content("partial"),
                StreamDelta.Error("incomplete", "模型响应未完成: max_output_tokens", terminal = true, onlyIfEmpty = false),
                StreamDelta.Finish("incomplete"),
            )
        )
        assertTrue(terminalModelFailure(incomplete)!!.contains("max_output_tokens"))

        // Gemini block reasons fail only when there is no usable text/tool call
        for (reason in listOf("SAFETY", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "RECITATION")) {
            val blocked = StreamAccumulator()
            blocked.applyAll(
                listOf(
                    StreamDelta.Finish(reason),
                    StreamDelta.Error(reason, "模型响应被拦截: $reason", terminal = true, onlyIfEmpty = true),
                )
            )
            assertTrue("$reason 空输出必须判失败", terminalModelFailure(blocked)?.contains(reason) == true)

            val withText = StreamAccumulator()
            withText.applyAll(
                listOf(
                    StreamDelta.Content("usable"),
                    StreamDelta.Finish(reason),
                    StreamDelta.Error(reason, "模型响应被拦截: $reason", terminal = true, onlyIfEmpty = true),
                )
            )
            assertEquals("$reason 有可用正文时不覆盖正常结果", null, terminalModelFailure(withText))
        }

        // OpenAI content_filter with empty text fails
        val filtered = StreamAccumulator()
        filtered.applyDelta(StreamDelta.Finish("content_filter"))
        assertTrue(terminalModelFailure(filtered) != null)

        // Normal text and tool calls remain null
        val okText = StreamAccumulator()
        okText.applyAll(listOf(StreamDelta.Content("ok"), StreamDelta.Finish("stop")))
        assertEquals(null, terminalModelFailure(okText))

        val okTool = StreamAccumulator()
        okTool.applyAll(
            listOf(
                StreamDelta.ToolCall(0, "c1", "get_device_status", "{}"),
                StreamDelta.Finish("tool_calls"),
            )
        )
        assertEquals(null, terminalModelFailure(okTool))
    }
}
