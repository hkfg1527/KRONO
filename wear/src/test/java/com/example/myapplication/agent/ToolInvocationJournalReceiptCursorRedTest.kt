package com.example.myapplication.agent

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A04 red contract for the receipt journal's independent durable cursor.
 *
 * The legacy TaskCheckpoint cursor and Harness/IPC cursors are not receipt
 * evidence.  Each terminal row in the tool ledger must therefore carry a
 * stable, process-safe, monotonically increasing receiptCursor.  This test is
 * intentionally red until the journal allocates and persists that field under
 * its existing file lock.
 */
class ToolInvocationJournalReceiptCursorRedTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val ledgerFile: File
        get() = File(temp.root, "tool-execution-ledger.jsonl")

    @Test
    fun terminalReceiptsPersistIndependentMonotonicCursor() {
        val store = AuditLogStore(File(temp.root, "audit.jsonl"))
        val first = intent("receipt-cursor-1", "invocation-1")
        val second = intent("receipt-cursor-2", "invocation-2")

        assertTrue(store.beginToolInvocation(first).getOrThrow() == ToolInvocationAdmission.CLAIMED)
        assertTrue(store.recordToolInvocationReceipt(receipt(first)).getOrThrow())
        assertTrue(store.beginToolInvocation(second).getOrThrow() == ToolInvocationAdmission.CLAIMED)
        assertTrue(store.recordToolInvocationReceipt(receipt(second)).getOrThrow())

        val firstCursor = receiptCursor("invocation-1")
        val secondCursor = receiptCursor("invocation-2")
        assertNotNull("每条终态回执必须携带独立 durable receiptCursor", firstCursor)
        assertNotNull("每条终态回执必须携带独立 durable receiptCursor", secondCursor)
        assertTrue("同一账本内 receiptCursor 必须严格单调", secondCursor!! > firstCursor!!)
    }

    private fun intent(requestId: String, invocationId: String): ToolInvocationIntent =
        ToolInvocationIntent(
            runId = "receipt-run",
            requestId = requestId,
            ownerEpoch = 1L,
            invocationId = invocationId,
            toolName = "fixture.read",
            argumentDigest = AuditLogStore.digestArguments("{}"),
        )

    private fun receipt(intent: ToolInvocationIntent): ToolInvocationReceipt =
        ToolInvocationReceipt(
            intent = intent,
            outcome = ToolInvocationOutcome.REPORTED_OK,
            receiptDigest = AuditLogStore.digestArguments("{\"status\":\"ok\"}"),
        )

    private fun receiptCursor(invocationId: String): Long? {
        val row = ledgerFile.readLines().firstOrNull {
            it.contains("\"phase\":\"RECEIPT\"") &&
                it.contains("\"invocationId\":\"$invocationId\"")
        } ?: return null
        return Regex("\"receiptCursor\"\\s*:\\s*(\\d+)")
            .find(row)
            ?.groupValues
            ?.getOrNull(1)
            ?.toLongOrNull()
    }
}
