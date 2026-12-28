package com.example.myapplication.agent

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ToolTurnReceiptsTest {
    @Test fun partialTaskReportCountsRealReceiptsWithoutClaimingUnknownOrSkippedActionsRan() {
        val book = ToolTurnReceipts()
        assertEquals(ToolTurnReceipts.Outcome.REPORTED_OK,
            book.receipt(ToolResult("a", "local.write", """{"status":"success"}""")))
        assertNull(book.incompleteSummary())
        assertEquals(ToolTurnReceipts.Outcome.UNKNOWN,
            book.receipt(ToolResult("b", "remote.fixture", """{"status":"error","error_type":"tool_result_unknown"}""", true)))
        book.record("next.fixture", ToolTurnReceipts.Outcome.NOT_RUN)
        book.record("approval.fixture", ToolTurnReceipts.Outcome.DECLINED)
        val summary = checkNotNull(book.incompleteSummary())
        assertTrue(summary.contains("工具报告成功 1"))
        assertTrue(summary.contains("结果未确认 1"))
        assertTrue(summary.contains("未执行 1"))
        assertTrue(summary.contains("已拒绝 1"))
        assertTrue(summary.contains("请先核对"))
    }

    @Test fun requestedAndTruncatedAreNotSuccessAndBoundedSummaryKeepsAllCounts() {
        val book = ToolTurnReceipts(2)
        repeat(30) { n ->
            val out = if (n % 2 == 0) """{"status":"requested"}""" else "[partial output: binary omitted]"
            assertEquals(ToolTurnReceipts.Outcome.UNKNOWN, book.receipt(ToolResult("id$n", "fixture$n", out)))
        }
        val summary = checkNotNull(book.incompleteSummary())
        assertTrue(summary.contains("结果未确认 30"))
        assertTrue(summary.contains("fixture29"))
        assertFalse(summary.contains("fixture0："))
    }

    @Test fun missingFinalAuditReceiptIsUnknownAndRequiresReconciliation() {
        val book = ToolTurnReceipts()

        val outcome = book.receipt(ToolResult(
            "audit-unknown",
            "fs.write",
            """{"status":"unknown","error_type":"tool_audit_unavailable","operation_status":"succeeded"}""",
            isError = true,
        ))

        assertEquals(ToolTurnReceipts.Outcome.UNKNOWN, outcome)
        assertTrue(checkNotNull(book.incompleteSummary()).contains("请先核对结果，不要直接重试。"))
    }

    @Test fun structuredUnverifiedOutcomeIsNotReportedAsSuccess() {
        val book = ToolTurnReceipts()

        val outcome = book.receipt(ToolResult(
            "vibrate-unavailable",
            "vibrate_device",
            """{"status":"unavailable","pattern":"short","outcome_stage":"unknown","outcome_verified":false}""",
        ))

        assertEquals(ToolTurnReceipts.Outcome.UNKNOWN, outcome)
        assertEquals(
            ToolTurnReceipts.Outcome.UNKNOWN,
            book.receipt(ToolResult(
                "unverified-success",
                "workspace_script",
                """{"status":"success","outcome_stage":"succeeded","outcome_verified":false}""",
            )),
        )
        assertEquals(
            ToolTurnReceipts.Outcome.FAILED,
            book.receipt(ToolResult(
                "failed-stage",
                "workspace_script",
                """{"status":"success","outcome_stage":"failed","outcome_verified":false}""",
            )),
        )
        assertEquals(
            ToolTurnReceipts.Outcome.REPORTED_OK,
            book.receipt(ToolResult(
                "verified-success",
                "workspace_script",
                """{"status":"success","outcome_stage":"succeeded","outcome_verified":true}""",
            )),
        )
        assertTrue(checkNotNull(book.incompleteSummary()).contains("结果未确认 2"))
    }
}
