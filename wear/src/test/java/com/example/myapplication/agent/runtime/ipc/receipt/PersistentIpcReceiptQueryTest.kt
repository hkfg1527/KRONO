package com.example.myapplication.agent.runtime.ipc.receipt

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Read-only recovery must observe durable state without claiming or replaying a request. */
class PersistentIpcReceiptQueryTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun queryKeepsPendingReceiptPendingAndDoesNotChangeJournalBytes() {
        val file = File(temp.root, "ipc-receipts.bin")
        val journal = PersistentIpcReceiptJournal(file, "owner-g1")
        journal.claim("owner-g1", 4, "request-4")
        val before = file.readBytes()

        val query = journal.query("owner-g1", 4, "request-4")
        assertEquals(IpcReceiptClaimOutcome.PENDING, query?.outcome)
        assertArrayEquals(before, file.readBytes())
        assertEquals(IpcReceiptClaimOutcome.PENDING,
            journal.claim("owner-g1", 4, "request-4").outcome)
    }

    @Test
    fun queryReturnsTerminalBytesAndDoesNotReexecuteTheRequest() {
        val file = File(temp.root, "ipc-receipts.bin")
        val journal = PersistentIpcReceiptJournal(file, "owner-g1")
        journal.claim("owner-g1", 7, "request-7")
        val response = byteArrayOf(1, 2, 3)
        journal.recordTerminal("owner-g1", 7, "request-7", "unknown", response)

        val query = journal.query("owner-g1", 7, "request-7")
        assertEquals(IpcReceiptClaimOutcome.TERMINAL, query?.outcome)
        assertEquals("unknown", query?.receipt?.responseCode)
        assertArrayEquals(response, query?.receipt?.response)
        assertFalse(file.readBytes().isEmpty())
    }

    @Test
    fun queryRejectsDifferentSequenceAndNeverCreatesMissingIntent() {
        val file = File(temp.root, "ipc-receipts.bin")
        val journal = PersistentIpcReceiptJournal(file, "owner-g1")
        journal.claim("owner-g1", 4, "request-4")
        val before = file.readBytes()

        assertEquals(IpcReceiptClaimOutcome.CONFLICT,
            journal.query("owner-g1", 5, "request-4")?.outcome)
        assertNull(journal.query("owner-g1", 9, "missing-request"))
        assertArrayEquals(before, file.readBytes())
    }
}
