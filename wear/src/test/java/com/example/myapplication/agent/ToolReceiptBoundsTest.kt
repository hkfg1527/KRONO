package com.example.myapplication.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ToolReceiptBoundsTest {
    @Test fun utf8LimitDoesNotSplitCjkSurrogatePairsOrDistortUserContent() {
        val raw = "中😀".repeat(60_000)
        val msg = ChatMessage(AgentRole.TOOL, raw)
        val limited = msg.forPayload(50_000)
        val text = checkNotNull(limited.content)
        assertTrue(text.toByteArray(Charsets.UTF_8).size <= ToolOutputPolicy.MAX_MODEL_RECEIPT_BYTES)
        assertTrue(text.contains("not proof of tool success"))
        assertFalse(text.contains('�'))
        assertTrue(limited.toolError)
        assertSame(raw, msg.content)
        val durable = ToolOutputPolicy.boundedStoredReceipt(ToolResult("one", "fixture", raw))
        assertTrue(durable.isError)
        assertTrue(durable.output.toByteArray(Charsets.UTF_8).size <= ToolOutputPolicy.MAX_STORED_RECEIPT_BYTES)
    }

    @Test fun binaryReceiptIsNeverPresentedAsACompleteSuccess() {
        val raw = ToolResult("two", "fixture", "prefix\u0000rest")
        val bounded = ToolOutputPolicy.boundedStoredReceipt(raw)
        assertTrue(bounded.isError)
        assertTrue(bounded.output.contains("outcome unconfirmed"))
        assertFalse(bounded.output.contains("rest"))
    }

    @Test fun receiptDeadlineIsDifferentFromCancellation() = runTest {
        assertEquals("ok", ToolOutputPolicy.awaitReceipt(5) { "ok" })
        assertNull(ToolOutputPolicy.awaitReceipt(5) { delay(6); "late" })
        assertTrue(runCatching {
            ToolOutputPolicy.awaitReceipt(5) { throw CancellationException("owner stop") }
        }.exceptionOrNull() is CancellationException)
    }
}
