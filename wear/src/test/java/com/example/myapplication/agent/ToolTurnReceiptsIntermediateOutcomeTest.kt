package com.example.myapplication.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ToolTurnReceiptsIntermediateOutcomeTest {
    @Test
    fun intermediateStatusesRemainUnconfirmedButClockSuccessCanBeUnverified() {
        val book = ToolTurnReceipts()
        val intermediateResponses = listOf(
            """{"status":"needs_user_confirmation","delivery":"intent_ui","verified":false}""",
            """{"status":"opened","verified":false}""",
            """{"status":"accepted","verified":false}""",
        )

        intermediateResponses.forEachIndexed { index, response ->
            assertEquals(
                "response $index must not be summarized as a completed tool result",
                ToolTurnReceipts.Outcome.UNKNOWN,
                book.receipt(ToolResult("intermediate-$index", "fixture.intermediate", response)),
            )
        }
        assertEquals(
            ToolTurnReceipts.Outcome.REPORTED_OK,
            book.receipt(ToolResult("clock-alarm", "set_alarm", """{"status":"success","verified":false}""")),
        )
        val summary = checkNotNull(book.incompleteSummary())
        assertTrue(summary.contains("结果未确认 3"))
        assertTrue(summary.contains("工具报告成功 1"))
    }

    @Test
    fun explicitVerificationAndExistingErrorSemanticsArePreserved() {
        val book = ToolTurnReceipts()

        assertEquals(
            ToolTurnReceipts.Outcome.REPORTED_OK,
            book.receipt(ToolResult("confirmed", "fixture.confirmed", """{"status":"success","verified":true}""")),
        )
        assertEquals(
            ToolTurnReceipts.Outcome.REPORTED_OK,
            book.receipt(ToolResult("legacy-success", "fixture.legacy", """{"status":"success"}""")),
        )
        assertEquals(
            ToolTurnReceipts.Outcome.DECLINED,
            book.receipt(ToolResult("declined", "fixture.declined", """{"status":"rejected"}""")),
        )
        assertEquals(
            ToolTurnReceipts.Outcome.FAILED,
            book.receipt(ToolResult("failed", "fixture.failed", """{"status":"failed"}""")),
        )
    }
}
