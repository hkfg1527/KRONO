package com.example.myapplication.agent

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelStreamProtocolTest {

    @Test
    fun openAiSseParsesReasoningContentUsageAndFinishReason() {
        val accumulator = StreamAccumulator()

        val firstDeltas = accumulator.applyLine(
            """data: {"choices":[{"index":0,"delta":{"reasoning_content":"step 1","content":""}}]}"""
        )
        val secondDeltas = accumulator.applyLine(
            """data: {"choices":[{"index":0,"delta":{"content":"hello"},"finish_reason":"stop"}]}"""
        )
        val usageDeltas = accumulator.applyLine(
            """data: {"choices":[],"usage":{"prompt_tokens":120,"completion_tokens":45,"total_tokens":165}}"""
        )

        assertEquals(listOf(StreamDelta.Reasoning("step 1")), firstDeltas)
        assertTrue(secondDeltas.contains(StreamDelta.Content("hello")))
        assertTrue(secondDeltas.contains(StreamDelta.Finish("stop")))
        assertEquals(listOf(StreamDelta.Usage(120, 45, 165)), usageDeltas)

        assertEquals("step 1", accumulator.reasoning)
        assertEquals("hello", accumulator.content)
        assertEquals("stop", accumulator.finishReason)
        assertEquals(StreamDelta.Usage(120, 45, 165), accumulator.usage)
    }

    @Test
    fun thinkTagExtractorSplitsMultiChunkInlineThinkIntoReasoningChannel() {
        val extractor = ThinkTagExtractor()
        val deltas = mutableListOf<StreamDelta>()

        deltas += extractor.feed("<thi")
        deltas += extractor.feed("nk>plan one")
        deltas += extractor.feed(" and two</th")
        deltas += extractor.feed("ink>final answer")
        deltas += extractor.flush()

        val reasoning = deltas.filterIsInstance<StreamDelta.Reasoning>().joinToString("") { it.text }
        val content = deltas.filterIsInstance<StreamDelta.Content>().joinToString("") { it.text }

        assertEquals("plan one and two", reasoning)
        assertEquals("final answer", content)
    }

    @Test
    fun thinkTagExtractorHandlesPlainTextAndTrailingPartialTag() {
        val extractor = ThinkTagExtractor()
        val deltas = mutableListOf<StreamDelta>()
        deltas += extractor.feed("2 < 3 is true")
        deltas += extractor.flush()

        val reasoning = deltas.filterIsInstance<StreamDelta.Reasoning>().joinToString("") { it.text }
        val content = deltas.filterIsInstance<StreamDelta.Content>().joinToString("") { it.text }
        assertEquals("", reasoning)
        assertEquals("2 < 3 is true", content)
    }

    @Test
    fun anthropicSseParsesThinkingDeltaTextDeltaMessageDeltaAndStop() {
        val thinking = ModelStreamParser.parseAnthropicLine(
            """data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"analyze"}}"""
        )
        assertEquals(listOf(StreamDelta.Reasoning("analyze")), thinking)

        val text = ModelStreamParser.parseAnthropicLine(
            """data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"answer"}}"""
        )
        assertEquals(listOf(StreamDelta.Content("answer")), text)

        val msgDelta = ModelStreamParser.parseAnthropicLine(
            """data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"input_tokens":10,"output_tokens":42}}"""
        )
        assertTrue(msgDelta.contains(StreamDelta.Finish("end_turn")))
        assertTrue(msgDelta.contains(StreamDelta.Usage(10, 42, 52)))

        val stop = ModelStreamParser.parseAnthropicLine("""data: {"type":"message_stop"}""")
        assertEquals(listOf(StreamDelta.Done), stop)
    }

    @Test
    fun retryBackoffPolicyHonorsRetryAfterAndBoundedExponentialBackoff() {
        assertTrue(RetryBackoffPolicy.isRetryableStatus(429))
        assertTrue(RetryBackoffPolicy.isRetryableStatus(503))

        assertEquals(7_000L, RetryBackoffPolicy.delayMs(attempt = 0, retryAfterHeader = "7"))

        val cappedHeader = RetryBackoffPolicy.delayMs(attempt = 0, retryAfterHeader = "9999")
        assertTrue(cappedHeader in 1_000L..60_000L)

        val d0 = RetryBackoffPolicy.delayMs(attempt = 0, retryAfterHeader = null)
        val d1 = RetryBackoffPolicy.delayMs(attempt = 1, retryAfterHeader = null)
        val d2 = RetryBackoffPolicy.delayMs(attempt = 2, retryAfterHeader = null)
        assertTrue(d0 > 0L)
        assertTrue(d1 > d0)
        assertTrue(d2 > d1)

        val maxAttempt = RetryBackoffPolicy.delayMs(attempt = 20, retryAfterHeader = null)
        assertTrue(maxAttempt in 1_000L..60_000L)
    }

    @Test
    fun retryAfterSecondsThatOverflowLongStillSaturateAtTheConfiguredCap() {
        assertEquals(
            30_000L,
            RetryBackoffPolicy.delayMs(
                attempt = 0,
                retryAfterHeader = Long.MAX_VALUE.toString(),
            ),
        )
    }

    @Test
    fun theDispatcherActuallyFeedsTheConfiguredBaseIntoThePolicy() {
        // 回归护栏：策略层会夹参数没用，调用方必须真的把 retry_backoff_ms 传进来，
        // 并且不许再出现 `?: preferences.retryBackoffMs` 这种永远取不到的死代码。
        val dispatcher = readProjectFile("src/main/java/com/example/myapplication/agent/AgentDispatcher.kt")

        val wired = Regex("baseDelayMs = preferences\\.retryBackoffMs\\.toLong\\(\\)")
            .findAll(dispatcher).count()
        assertTrue("四处重试点都必须把设置项喂给退避策略，实际 $wired 处", wired >= 4)
        assertFalse(
            "死代码写法又回来了：delayMs 永远 > 0，`?: retryBackoffMs` 分支不可能命中",
            dispatcher.contains("?: preferences.retryBackoffMs"),
        )
    }

    @Test
    fun retryBackoffStartsFromTheConfiguredBaseInsteadOfIgnoringIt() {
        // 缺陷：设置项 retry_backoff_ms 是死代码。delayMs 自己固定从 1000ms 起跳，
        // 调用方写的 `delayMs(...).takeIf { it > 0 } ?: preferences.retryBackoffMs`
        // 永远取到前半段，用户把退避调成 0 或 200ms 完全没有效果。
        val base = 200L

        val d0 = RetryBackoffPolicy.delayMs(attempt = 0, retryAfterHeader = null, baseDelayMs = base)
        val d1 = RetryBackoffPolicy.delayMs(attempt = 1, retryAfterHeader = null, baseDelayMs = base)
        val d2 = RetryBackoffPolicy.delayMs(attempt = 2, retryAfterHeader = null, baseDelayMs = base)

        assertEquals("第一次重试必须就用用户设的基数", 200L, d0)
        assertEquals(400L, d1)
        assertEquals(800L, d2)
    }

    @Test
    fun zeroBaseMeansNoBackoffAtAll() {
        assertEquals(
            "退避设成 0 就是「立刻重试」，不许被内部下限悄悄改成 1s",
            0L,
            RetryBackoffPolicy.delayMs(attempt = 3, retryAfterHeader = null, baseDelayMs = 0L),
        )
    }

    @Test
    fun retryAfterHttpDateIsParsedToo() {
        // 规范允许 Retry-After 是 HTTP-date 而不是秒数；只认秒数会让"按日期退避"静默退化成指数退避
        val now = 1_700_000_000_000L // 2023-11-14T22:13:20Z
        val header = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
            .format(java.time.Instant.ofEpochMilli(now + 5_000L).atZone(java.time.ZoneOffset.UTC))

        val delay = RetryBackoffPolicy.delayMs(
            attempt = 0,
            retryAfterHeader = header,
            baseDelayMs = 1_000L,
            nowMs = now,
        )

        assertEquals("HTTP-date 必须换算成剩余毫秒", 5_000L, delay)
    }

    @Test
    fun pastHttpDateAndGarbageHeaderFallBackToTheCurve() {
        val now = 1_700_000_000_000L
        val past = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
            .format(java.time.Instant.ofEpochMilli(now - 5_000L).atZone(java.time.ZoneOffset.UTC))

        assertEquals(
            "过去的日期等于「现在就能重试」",
            0L,
            RetryBackoffPolicy.delayMs(attempt = 0, retryAfterHeader = past, baseDelayMs = 1_000L, nowMs = now),
        )
        assertEquals(
            "看不懂的头必须回落到指数退避",
            1_000L,
            RetryBackoffPolicy.delayMs(attempt = 0, retryAfterHeader = "not-a-date", baseDelayMs = 1_000L, nowMs = now),
        )
    }

    @Test
    fun responsesRefusalFailedAndIncompleteParseAsExplicitErrors() {
        val accRefusal = StreamAccumulator()
        accRefusal.applyLine("""data: {"type":"response.refusal.delta","delta":"Sorry, "}""")
        accRefusal.applyLine("""data: {"type":"response.refusal.done","refusal":"Sorry, I cannot do that."}""")
        accRefusal.applyLine("""data: {"type":"response.completed"}""")
        assertTrue(terminalModelFailure(accRefusal)?.contains("Sorry, I cannot do that.") == true)

        val accItemRefusal = StreamAccumulator()
        accItemRefusal.applyLine(
            """data: {"type":"response.output_item.done","item":{"type":"message","content":[{"type":"refusal","refusal":"Policy refusal"}]}}"""
        )
        assertTrue(terminalModelFailure(accItemRefusal)?.contains("Policy refusal") == true)

        val accFailed = StreamAccumulator()
        val failedDeltas = accFailed.applyLine(
            """data: {"type":"response.failed","response":{"error":{"code":"server_error","message":"backend down"}}}"""
        )
        assertTrue(failedDeltas.contains(StreamDelta.Done))
        assertEquals("backend down", terminalModelFailure(accFailed))

        val accIncomplete = StreamAccumulator()
        accIncomplete.applyLine("""data: {"type":"response.output_text.delta","delta":"cut"}""")
        accIncomplete.applyLine(
            """data: {"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}"""
        )
        assertTrue(terminalModelFailure(accIncomplete)?.contains("max_output_tokens") == true)

        val accCompletedFailed = StreamAccumulator()
        accCompletedFailed.applyLine(
            """data: {"type":"response.completed","response":{"status":"failed","error":{"code":"rate_limit","message":"limited"}}}"""
        )
        assertEquals("limited", terminalModelFailure(accCompletedFailed))

        // Whole-body Responses refusal / failed / incomplete
        val wholeRefusal = StreamAccumulator().apply {
            applyAll(
                parseProtocolWholeBodyEvents(
                    """{"status":"completed","output":[{"type":"message","content":[{"type":"refusal","refusal":"Nope"}]}]}""",
                    ApiProtocol.OPENAI_RESPONSES,
                )
            )
        }
        assertTrue(terminalModelFailure(wholeRefusal)?.contains("Nope") == true)

        val wholeFailed = StreamAccumulator().apply {
            applyAll(
                parseProtocolWholeBodyEvents(
                    """{"status":"failed","error":{"code":"err_x","message":"boom"}}""",
                    ApiProtocol.OPENAI_RESPONSES,
                )
            )
        }
        assertEquals("boom", terminalModelFailure(wholeFailed))

        val wholeIncomplete = StreamAccumulator().apply {
            applyAll(
                parseProtocolWholeBodyEvents(
                    """{"status":"incomplete","incomplete_details":{"reason":"content_filter"},"output_text":"partial"}""",
                    ApiProtocol.OPENAI_RESPONSES,
                )
            )
        }
        assertTrue(terminalModelFailure(wholeIncomplete)?.contains("content_filter") == true)
    }

    @Test
    fun anthropicSseErrorAndWholeBodyErrorParseAsTerminalFailure() {
        val overloaded = StreamAccumulator()
        val deltas = overloaded.applyLine(
            """data: {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""
        )
        assertTrue(deltas.any { it is StreamDelta.Error })
        assertTrue(deltas.contains(StreamDelta.Done))
        assertEquals("Overloaded", terminalModelFailure(overloaded))

        val invalidReq = ModelStreamParser.parseAnthropicLine(
            """data: {"type":"error","error":{"type":"invalid_request_error","message":"Bad prompt"}}"""
        )
        val accInvalid = StreamAccumulator().apply { applyAll(invalidReq) }
        assertEquals("Bad prompt", terminalModelFailure(accInvalid))

        val wholeErr = StreamAccumulator().apply {
            applyAll(
                parseProtocolWholeBodyEvents(
                    """{"type":"error","error":{"type":"overloaded_error","message":"Try later"}}""",
                    ApiProtocol.ANTHROPIC_MESSAGES,
                )
            )
        }
        assertEquals("Try later", terminalModelFailure(wholeErr))
    }

    @Test
    fun geminiPromptFeedbackAndBlockFinishReasonsParseAsFailuresWhenNoUsableText() {
        val promptBlock = StreamAccumulator()
        promptBlock.applyLine("""data: {"promptFeedback":{"blockReason":"SAFETY"}}""")
        assertTrue(terminalModelFailure(promptBlock)?.contains("SAFETY") == true)

        for (reason in listOf("SAFETY", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "RECITATION")) {
            val acc = StreamAccumulator()
            acc.applyLine("""data: {"candidates":[{"content":{"parts":[]},"finishReason":"$reason"}]}""")
            assertTrue("$reason 必须被识别为拦截失败", terminalModelFailure(acc)?.contains(reason) == true)
        }

        val normal = StreamAccumulator()
        normal.applyLine("""data: {"candidates":[{"content":{"parts":[{"text":"hello"}]},"finishReason":"STOP"}]}""")
        assertEquals("hello", normal.content)
        assertEquals(null, terminalModelFailure(normal))
    }

    @Test
    fun openAiChatRefusalAndErrorPayloadsParseAsFailures() {
        val refusal = StreamAccumulator()
        refusal.applyLine("""data: {"choices":[{"index":0,"delta":{"refusal":"blocked"},"finish_reason":"stop"}]}""")
        assertTrue(terminalModelFailure(refusal)?.contains("blocked") == true)

        val wholeRefusal = StreamAccumulator().apply {
            applyAll(
                parseProtocolWholeBodyEvents(
                    """{"choices":[{"message":{"role":"assistant","content":null,"refusal":"refused"},"finish_reason":"stop"}]}""",
                    ApiProtocol.OPENAI_CHAT,
                )
            )
        }
        assertTrue(terminalModelFailure(wholeRefusal)?.contains("refused") == true)

        val wholeErr = StreamAccumulator().apply {
            applyAll(
                parseProtocolWholeBodyEvents(
                    """{"error":{"code":"bad_request","message":"invalid payload"}}""",
                    ApiProtocol.OPENAI_CHAT,
                )
            )
        }
        assertEquals("invalid payload", terminalModelFailure(wholeErr))
    }
}
