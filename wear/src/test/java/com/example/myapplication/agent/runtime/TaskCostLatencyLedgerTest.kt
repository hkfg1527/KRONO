package com.example.myapplication.agent.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskCostLatencyLedgerTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun emptyLedgerReturnsZeroSummary() {
        val ledger = TaskCostLatencyLedger()
        val summary = ledger.summary()
        assertEquals(0, summary.runCount)
        assertEquals(0L, summary.totalInputTokensEst)
        assertEquals(0L, summary.totalOutputTokensEst)
        assertEquals(0, summary.totalModelCalls)
        assertEquals(0, summary.totalRetries)
        assertEquals(0, summary.totalToolCalls)
        assertEquals(0.0, summary.avgDurationMs, 0.0)
        assertEquals(0L, summary.p50DurationMs)
        assertEquals(0L, summary.p95DurationMs)
        assertTrue(summary.stopReasonCounts.isEmpty())
    }

    @Test
    fun computesExactNearestRankPercentilesAndTotals() {
        val ledger = TaskCostLatencyLedger()
        for (i in 1..20) {
            ledger.record(
                metric(
                    taskId = "t$i",
                    modelId = "m1",
                    profileId = "p1",
                    inputTokens = 100L,
                    outputTokens = 50L,
                    modelCalls = 2,
                    retries = if (i % 5 == 0) 1 else 0,
                    toolCalls = 1,
                    durationMs = i * 10L, // 10..200
                    stopReason = if (i <= 18) "COMPLETED" else "BUDGET_EXHAUSTED",
                    completedAtMs = i * 1_000L,
                ),
            )
        }

        val summary = ledger.summary()
        assertEquals(20, summary.runCount)
        assertEquals(2_000L, summary.totalInputTokensEst)
        assertEquals(1_000L, summary.totalOutputTokensEst)
        assertEquals(40, summary.totalModelCalls)
        assertEquals(4, summary.totalRetries)
        assertEquals(20, summary.totalToolCalls)
        assertEquals(105.0, summary.avgDurationMs, 1e-6)
        // Nearest-rank: ceil(0.50 * 20) - 1 = 9 -> 100ms; ceil(0.95 * 20) - 1 = 18 -> 190ms.
        assertEquals(100L, summary.p50DurationMs)
        assertEquals(190L, summary.p95DurationMs)
        assertEquals(mapOf("BUDGET_EXHAUSTED" to 2, "COMPLETED" to 18), summary.stopReasonCounts)
    }

    @Test
    fun groupsSummariesByModelAndProfileDeterministically() {
        val ledger = TaskCostLatencyLedger()
        ledger.record(metric("t1", modelId = "model-b", profileId = "fast", durationMs = 100L, stopReason = "COMPLETED"))
        ledger.record(metric("t2", modelId = "model-a", profileId = "deep", durationMs = 500L, stopReason = "COMPLETED"))
        ledger.record(metric("t3", modelId = "model-b", profileId = "deep", durationMs = 300L, stopReason = "CANCELLED"))

        val byModel = ledger.summaryByModel()
        assertEquals(listOf("model-a", "model-b"), byModel.keys.toList())
        assertEquals(1, byModel["model-a"]?.runCount)
        assertEquals(500L, byModel["model-a"]?.p95DurationMs)
        assertEquals(2, byModel["model-b"]?.runCount)
        assertEquals(200.0, byModel["model-b"]!!.avgDurationMs, 1e-6)
        assertEquals(100L, byModel["model-b"]?.p50DurationMs)
        assertEquals(300L, byModel["model-b"]?.p95DurationMs)

        val byProfile = ledger.summaryByProfile()
        assertEquals(listOf("deep", "fast"), byProfile.keys.toList())
        assertEquals(2, byProfile["deep"]?.runCount)
        assertEquals(400.0, byProfile["deep"]!!.avgDurationMs, 1e-6)
        assertEquals(mapOf("CANCELLED" to 1, "COMPLETED" to 1), byProfile["deep"]?.stopReasonCounts)
        assertEquals(1, byProfile["fast"]?.runCount)
    }

    @Test
    fun evictsOldestRecordsPastMaxRecords() {
        val ledger = TaskCostLatencyLedger(maxRecords = 200)
        for (i in 1..205) {
            ledger.record(metric("t$i", durationMs = i.toLong(), completedAtMs = i.toLong()))
        }
        val records = ledger.records()
        assertEquals(200, records.size)
        assertEquals("t6", records.first().taskId)
        assertEquals("t205", records.last().taskId)
    }

    @Test
    fun rejectsNegativeNumericFieldsAndBlankTaskId() {
        val ledger = TaskCostLatencyLedger()
        assertThrowsIllegalArg { ledger.record(metric("  ")) }
        assertThrowsIllegalArg { ledger.record(metric("t1", inputTokens = -1L)) }
        assertThrowsIllegalArg { ledger.record(metric("t1", outputTokens = -1L)) }
        assertThrowsIllegalArg { ledger.record(metric("t1", modelCalls = -1)) }
        assertThrowsIllegalArg { ledger.record(metric("t1", retries = -1)) }
        assertThrowsIllegalArg { ledger.record(metric("t1", toolCalls = -1)) }
        assertThrowsIllegalArg { ledger.record(metric("t1", durationMs = -1L)) }
        assertThrowsIllegalArg { ledger.record(metric("t1", completedAtMs = -1L)) }
        assertEquals(0, ledger.records().size)
    }

    @Test
    fun persistsAtomicallyAcrossReopenIncludingEscapedLabelsAndClear() {
        val file = File(temp.root, "cost-latency.tsv")
        val ledger = TaskCostLatencyLedger(storageFile = file, maxRecords = 5)
        ledger.record(
            metric(
                taskId = "task-1",
                modelId = "vendor/model\talpha\\v1",
                profileId = "balanced",
                inputTokens = 123L,
                outputTokens = 456L,
                modelCalls = 3,
                retries = 1,
                toolCalls = 2,
                durationMs = 789L,
                stopReason = "COMPLETED",
                completedAtMs = 1_700_000_000_000L,
            ),
        )

        val reopened = TaskCostLatencyLedger(storageFile = file, maxRecords = 5)
        val loaded = reopened.records()
        assertEquals(1, loaded.size)
        assertEquals("vendor/model\talpha\\v1", loaded[0].modelId)
        assertEquals(123L, loaded[0].inputTokensEst)
        assertEquals(456L, loaded[0].outputTokensEst)
        assertEquals(789L, loaded[0].durationMs)

        reopened.clear()
        val afterClear = TaskCostLatencyLedger(storageFile = file, maxRecords = 5)
        assertTrue(afterClear.records().isEmpty())
    }

    @Test
    fun skipsCorruptedAndNegativeRowsOnReload() {
        val file = File(temp.root, "corrupt.tsv")
        file.writeText(
            listOf(
                "task-cost-latency-v1",
                "t-good\tm1\tp1\t10\t20\t1\t0\t1\t50\tCOMPLETED\t1000",
                "t-bad-neg\tm1\tp1\t-5\t20\t1\t0\t1\t50\tCOMPLETED\t1000",
                "malformed-line",
                "t-good-2\tm2\tp2\t30\t40\t2\t1\t0\t150\tERROR\t2000",
            ).joinToString("\n") + "\n",
        )

        val reopened = TaskCostLatencyLedger(storageFile = file)
        assertEquals(listOf("t-good", "t-good-2"), reopened.records().map { it.taskId })
        assertEquals(2, reopened.summary().runCount)
    }

    @Test
    fun singleRecordPercentilesEqualDuration() {
        val ledger = TaskCostLatencyLedger()
        ledger.record(metric("only", durationMs = 42L))
        val summary = ledger.summary()
        assertEquals(42.0, summary.avgDurationMs, 0.0)
        assertEquals(42L, summary.p50DurationMs)
        assertEquals(42L, summary.p95DurationMs)
    }

    private fun metric(
        taskId: String = "task",
        modelId: String = "deepseek-chat",
        profileId: String = "standard",
        inputTokens: Long = 10L,
        outputTokens: Long = 20L,
        modelCalls: Int = 1,
        retries: Int = 0,
        toolCalls: Int = 0,
        durationMs: Long = 100L,
        stopReason: String = "COMPLETED",
        completedAtMs: Long = 1_000L,
    ): TaskRunMetric = TaskRunMetric(
        taskId = taskId,
        modelId = modelId,
        profileId = profileId,
        inputTokensEst = inputTokens,
        outputTokensEst = outputTokens,
        modelCalls = modelCalls,
        retries = retries,
        toolCalls = toolCalls,
        durationMs = durationMs,
        stopReason = stopReason,
        completedAtMs = completedAtMs,
    )

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }
}
