package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TraceReplayDiffTest {

    @Test
    fun redactSecretsScrubsBearerApiKeysKvSecretsCodesAndLongBase64() {
        val raw = buildString {
            append("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig ")
            append("key=sk-1234567890abcdefghijklmnop ")
            append("api_key=my_super_secret_value ")
            append("password=\"hunter2pass\" ")
            append("验证码：4829 ")
            append("blob=AbCdEfGhIjKlMnOpQrStUvWxYz0123456789+/== ")
            append("ok=safe")
        }

        val result = TraceReplayDiff.redactSecrets(raw, maxLength = 400)

        assertFalse(result.text.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(result.text.contains("sk-1234567890abcdefghijklmnop"))
        assertFalse(result.text.contains("my_super_secret_value"))
        assertFalse(result.text.contains("hunter2pass"))
        assertFalse(result.text.contains("4829"))
        assertFalse(result.text.contains("AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"))
        assertTrue(result.text.contains("Bearer [REDACTED_TOKEN]"))
        assertTrue(result.text.contains("[REDACTED_KEY]"))
        assertTrue(result.text.contains("api_key=[REDACTED]"))
        assertTrue(result.text.contains("password=[REDACTED]"))
        assertTrue(result.text.contains("验证码：[REDACTED]"))
        assertTrue(result.text.contains("[REDACTED_BASE64]"))
        assertTrue(result.text.contains("ok=safe"))
        assertTrue(result.redactionCount >= 6)
    }

    @Test
    fun redactSecretsBoundsLineLengthAfterScrubbingSecret() {
        val raw = "prefix-" + "x".repeat(90) + " api_key=TOPSECRETTOKEN999999"
        val result = TraceReplayDiff.redactSecrets(raw, maxLength = 80)

        assertTrue(result.truncated)
        assertTrue(result.text.length <= 80)
        assertFalse(result.text.contains("TOPSECRETTOKEN"))
        assertTrue(result.text.endsWith("…[truncated]"))
    }

    @Test
    fun redactEventsHashesInvocationIdExcludesSentinelCodesAndBoundsSteps() {
        val events = listOf(
            event(1, HarnessEventKind.TASK_STARTED, ts = 1000L),
            event(2, HarnessEventKind.TOOL_REQUESTED, ts = 1200L, detailCode = "web_search", invocationId = "inv-secret-1"),
            event(
                3,
                HarnessEventKind.TOOL_RESULT_RECORDED,
                ts = 1500L,
                detailCode = "web_search",
                toolOutcome = HarnessToolOutcome.REPORTED_OK,
                invocationId = "inv-secret-1",
            ),
            event(4, HarnessEventKind.TOOL_REQUESTED, ts = 1600L, detailCode = "duplicate_call"),
            event(5, HarnessEventKind.TASK_STOPPED, ts = 2000L, stopReason = HarnessStopReason.DUPLICATE_SPIN),
        )

        val trace = TraceReplayDiff.redactEvents("run-1", events, maxSteps = 3)

        assertEquals(5, trace.totalSteps)
        assertEquals(3, trace.steps.size)
        assertEquals(2, trace.truncatedStepCount)
        assertTrue(trace.truncated)
        assertEquals(1000L, trace.durationMs)
        assertEquals(1, trace.retryCount)
        assertEquals(listOf("web_search"), trace.toolNames)
        assertEquals(HarnessEventKind.TASK_STOPPED, trace.terminalKind)
        assertEquals(HarnessStopReason.DUPLICATE_SPIN, trace.terminalStopReason)
        assertEquals(1, trace.outcomeCounts[HarnessToolOutcome.REPORTED_OK])
        val ref = trace.steps[1].invocationRef
        assertNotNull(ref)
        assertTrue(ref!!.startsWith("ref_"))
        assertFalse(ref.contains("inv-secret-1"))
    }

    @Test
    fun overlappingDistinctToolCallsDoNotCountAsRetriesWhileRetryAfterFailureDoes() {
        val overlapping = TraceReplayDiff.redactEvents(
            traceId = "overlap",
            events = listOf(
                event(1, HarnessEventKind.TASK_STARTED, ts = 100L),
                event(2, HarnessEventKind.TOOL_REQUESTED, ts = 200L, detailCode = "run_shell", invocationId = "inv-a"),
                event(3, HarnessEventKind.TOOL_REQUESTED, ts = 250L, detailCode = "run_shell", invocationId = "inv-b"),
                event(
                    4,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    ts = 300L,
                    detailCode = "run_shell",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "inv-a",
                ),
                event(
                    5,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    ts = 350L,
                    detailCode = "run_shell",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "inv-b",
                ),
                event(6, HarnessEventKind.TASK_STOPPED, ts = 400L, stopReason = HarnessStopReason.COMPLETED),
            ),
        )
        assertEquals(0, overlapping.retryCount)

        val retriedAfterFailure = TraceReplayDiff.redactEvents(
            traceId = "retry",
            events = listOf(
                event(1, HarnessEventKind.TASK_STARTED, ts = 100L),
                event(2, HarnessEventKind.TOOL_REQUESTED, ts = 200L, detailCode = "web_search", invocationId = "inv-1"),
                event(
                    3,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    ts = 300L,
                    detailCode = "web_search",
                    toolOutcome = HarnessToolOutcome.FAILED,
                    invocationId = "inv-1",
                ),
                event(4, HarnessEventKind.TOOL_REQUESTED, ts = 400L, detailCode = "web_search", invocationId = "inv-2"),
                event(
                    5,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    ts = 500L,
                    detailCode = "web_search",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                    invocationId = "inv-2",
                ),
                event(6, HarnessEventKind.TASK_STOPPED, ts = 600L, stopReason = HarnessStopReason.COMPLETED),
            ),
        )
        assertEquals(1, retriedAfterFailure.retryCount)
    }

    @Test
    fun diffTracesComputesExactDeltasAndFlagsRegressions() {
        val baseline = TraceReplayDiff.redactSteps(
            traceId = "base",
            steps = listOf(
                TraceStep(1, HarnessEventKind.TASK_STARTED, 1000L),
                TraceStep(2, HarnessEventKind.TOOL_REQUESTED, 1100L, toolName = "web_search"),
                TraceStep(
                    3,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    1200L,
                    toolName = "web_search",
                    toolOutcome = HarnessToolOutcome.REPORTED_OK,
                ),
                TraceStep(4, HarnessEventKind.TASK_STOPPED, 1500L, stopReason = HarnessStopReason.COMPLETED),
            ),
        )
        val candidate = TraceReplayDiff.redactSteps(
            traceId = "cand",
            steps = listOf(
                TraceStep(1, HarnessEventKind.TASK_STARTED, 2000L),
                TraceStep(2, HarnessEventKind.TOOL_REQUESTED, 2100L, toolName = "run_shell"),
                TraceStep(
                    3,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    2300L,
                    toolName = "run_shell",
                    toolOutcome = HarnessToolOutcome.FAILED,
                ),
                TraceStep(4, HarnessEventKind.TOOL_REQUESTED, 2400L, toolName = "run_shell", isRetry = true),
                TraceStep(
                    5,
                    HarnessEventKind.TOOL_RESULT_RECORDED,
                    2600L,
                    toolName = "run_shell",
                    toolOutcome = HarnessToolOutcome.UNKNOWN,
                ),
                TraceStep(6, HarnessEventKind.TASK_FAILED, 3000L, stopReason = HarnessStopReason.RECOVERY_REQUIRED),
            ),
        )

        val diff = TraceReplayDiff.diffTraces(baseline, candidate)

        assertEquals(2, diff.stepDelta)
        assertEquals(500L, diff.durationDeltaMs)
        assertEquals(1, diff.retryDelta)
        assertEquals(listOf("run_shell"), diff.addedTools)
        assertEquals(listOf("web_search"), diff.removedTools)
        assertEquals(listOf("run_shell"), diff.destructiveOrWriteToolsAdded)
        assertNotNull(diff.stopReasonChanged)
        assertEquals("COMPLETED -> RECOVERY_REQUIRED", diff.stopReasonChanged!!.format())
        assertTrue(diff.outcomeDeltas.contains(OutcomeDelta(HarnessToolOutcome.REPORTED_OK, 1, 0, -1)))
        assertTrue(diff.outcomeDeltas.contains(OutcomeDelta(HarnessToolOutcome.FAILED, 0, 1, 1)))
        assertTrue(diff.outcomeDeltas.contains(OutcomeDelta(HarnessToolOutcome.UNKNOWN, 0, 1, 1)))
        assertTrue(diff.regressionFlags.contains(TraceRegressionFlag.NEW_FAILURE))
        assertTrue(diff.regressionFlags.contains(TraceRegressionFlag.STOP_REASON_REGRESSED))
        assertTrue(diff.regressionFlags.contains(TraceRegressionFlag.EXTRA_RETRIES))
        assertTrue(diff.regressionFlags.contains(TraceRegressionFlag.ADDED_DESTRUCTIVE_OR_WRITE_TOOL))
        assertTrue(diff.regressionFlags.contains(TraceRegressionFlag.NEW_UNKNOWN_TOOL_OUTCOME))
    }

    @Test
    fun identicalReadOnlyTracesProduceEmptyDeltasAndNoRegressions() {
        val steps = listOf(
            TraceStep(1, HarnessEventKind.TASK_STARTED, 100L),
            TraceStep(2, HarnessEventKind.TOOL_REQUESTED, 200L, toolName = "get_device_status"),
            TraceStep(
                3,
                HarnessEventKind.TOOL_RESULT_RECORDED,
                300L,
                toolName = "get_device_status",
                toolOutcome = HarnessToolOutcome.REPORTED_OK,
            ),
            TraceStep(4, HarnessEventKind.TASK_STOPPED, 400L, stopReason = HarnessStopReason.COMPLETED),
        )
        val base = TraceReplayDiff.redactSteps("a", steps)
        val cand = TraceReplayDiff.redactSteps("b", steps)
        val diff = TraceReplayDiff.diffTraces(base, cand)

        assertEquals(0, diff.stepDelta)
        assertEquals(0L, diff.durationDeltaMs)
        assertEquals(0, diff.retryDelta)
        assertTrue(diff.addedTools.isEmpty())
        assertTrue(diff.removedTools.isEmpty())
        assertNull(diff.stopReasonChanged)
        assertTrue(diff.outcomeDeltas.isEmpty())
        assertTrue(diff.regressionFlags.isEmpty())
    }

    @Test
    fun formatMarkdownRespectsTotalLengthCapAndContainsNoRawSecrets() {
        val trace = TraceReplayDiff.redactSteps(
            traceId = "md-test",
            steps = (1L..10L).map { idx ->
                TraceStep(
                    sequence = idx,
                    kind = HarnessEventKind.TOOL_REQUESTED,
                    timestampMs = idx * 100L,
                    toolName = "web_search",
                    summary = "Authorization: Bearer super_secret_token_$idx " + "detail ".repeat(10),
                )
            },
        )
        val md = TraceReplayDiff.formatMarkdown(trace, maxTotalChars = 300)

        assertTrue(md.length <= 300)
        assertFalse(md.contains("super_secret_token"))
        assertTrue(md.endsWith("...[output truncated]"))
    }

    @Test
    fun destructiveClassifierDistinguishesWriteFromReadOnlyTools() {
        assertTrue(TraceReplayDiff.isWriteOrDestructiveTool("run_shell"))
        assertTrue(TraceReplayDiff.isWriteOrDestructiveTool("mcp:write_file"))
        assertTrue(TraceReplayDiff.isWriteOrDestructiveTool("root_diagnose"))
        assertTrue(TraceReplayDiff.isWriteOrDestructiveTool("delete_file"))
        assertFalse(TraceReplayDiff.isWriteOrDestructiveTool("read_file"))
        assertFalse(TraceReplayDiff.isWriteOrDestructiveTool("get_device_status"))
        assertFalse(TraceReplayDiff.isWriteOrDestructiveTool("web_search"))
    }

    private fun event(
        sequence: Long,
        kind: HarnessEventKind,
        ts: Long,
        stopReason: HarnessStopReason? = null,
        detailCode: String? = null,
        toolOutcome: HarnessToolOutcome? = null,
        invocationId: String? = null,
    ) = HarnessEvent(
        sequence = sequence,
        taskId = "task-1",
        kind = kind,
        timestampMs = ts,
        stopReason = stopReason,
        detailCode = detailCode,
        toolOutcome = toolOutcome,
        invocationId = invocationId,
    )
}
