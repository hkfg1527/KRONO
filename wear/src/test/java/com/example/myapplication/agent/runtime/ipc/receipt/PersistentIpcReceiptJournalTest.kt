package com.example.myapplication.agent.runtime.ipc.receipt

import java.io.File
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersistentIpcReceiptJournalTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun terminalReceiptIsReturnedVerbatimAfterReopenForSameOwnerAndRequest() {
        val file = File(temp.root, "ipc-receipts.bin")
        val owner = PersistentIpcReceiptJournal(file, "owner-g1")
        assertEquals(IpcReceiptClaimOutcome.CLAIMED, owner.claim("owner-g1", 7, "request-7").outcome)
        val response = byteArrayOf(0, 1, 2, -1, 42)
        assertEquals(
            IpcReceiptRecordOutcome.RECORDED,
            owner.recordTerminal("owner-g1", 7, "request-7", "applied", response),
        )

        val replay = PersistentIpcReceiptJournal(file, "owner-g1").claim("owner-g1", 7, "request-7")
        assertEquals(IpcReceiptClaimOutcome.TERMINAL, replay.outcome)
        assertEquals("applied", replay.receipt?.responseCode)
        assertArrayEquals(response, replay.receipt?.response)
    }

    @Test
    fun differentOwnerGenerationCannotReadOrReplacePriorReceipts() {
        val file = File(temp.root, "ipc-receipts.bin")
        val owner = PersistentIpcReceiptJournal(file, "owner-g1")
        owner.claim("owner-g1", 1, "request-1")
        owner.recordTerminal("owner-g1", 1, "request-1", "done", "safe-result".toByteArray())
        val before = file.readBytes()

        val stale = PersistentIpcReceiptJournal(file, "owner-g2")
        assertEquals(IpcReceiptClaimOutcome.OWNER_MISMATCH, stale.claim("owner-g2", 2, "request-2").outcome)
        assertArrayEquals(before, file.readBytes())
        assertEquals(IpcReceiptRecordOutcome.OWNER_MISMATCH,
            stale.recordTerminal("owner-g2", 1, "request-1", "done", "changed".toByteArray()))
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun pendingIdentityIsDurableAndRequestIdCannotBeReboundToAnotherSequence() {
        val file = File(temp.root, "ipc-receipts.bin")
        val owner = PersistentIpcReceiptJournal(file, "owner-g1")
        assertEquals(IpcReceiptClaimOutcome.CLAIMED, owner.claim("owner-g1", 4, "request-4").outcome)

        val reopened = PersistentIpcReceiptJournal(file, "owner-g1")
        assertEquals(IpcReceiptClaimOutcome.PENDING, reopened.claim("owner-g1", 4, "request-4").outcome)
        assertEquals(IpcReceiptClaimOutcome.CONFLICT, reopened.claim("owner-g1", 5, "request-4").outcome)
        assertEquals(IpcReceiptClaimOutcome.CLAIMED, reopened.claim("owner-g1", 3, "late-request").outcome)
        assertEquals(IpcReceiptRecordOutcome.CONFLICT,
            reopened.recordTerminal("owner-g1", 5, "request-4", "done", byteArrayOf(1)))
    }

    @Test
    fun reconnectMayResetTransportSequenceWhenDurableRequestIdIsNew() {
        val file = File(temp.root, "ipc-receipts.bin")
        val journal = PersistentIpcReceiptJournal(file, "owner-g1")
        assertEquals(IpcReceiptClaimOutcome.CLAIMED, journal.claim("owner-g1", 1, "link-a-1").outcome)

        // RuntimeWorkerClient creates a new link after Binder reconnect and its
        // transport sequence starts at one again. requestId is the durable
        // idempotency key; sequence alone must not reject this new command.
        assertEquals(
            IpcReceiptClaimOutcome.CLAIMED,
            journal.claim("owner-g1", 1, "link-b-1").outcome,
        )
    }

    @Test
    fun capacityRefusesNewClaimsWithoutEvictingUnsettledOrTerminalEvidence() {
        val file = File(temp.root, "ipc-receipts.bin")
        val journal = PersistentIpcReceiptJournal(file, "owner-g1", maxEntries = 2)
        journal.claim("owner-g1", 1, "request-1")
        journal.recordTerminal("owner-g1", 1, "request-1", "done", byteArrayOf(1))
        journal.claim("owner-g1", 2, "request-2")
        val before = file.readBytes()

        assertEquals(IpcReceiptClaimOutcome.CAPACITY_REACHED, journal.claim("owner-g1", 3, "request-3").outcome)
        assertArrayEquals(before, file.readBytes())
        assertEquals(IpcReceiptClaimOutcome.TERMINAL, journal.claim("owner-g1", 1, "request-1").outcome)
        assertEquals(IpcReceiptClaimOutcome.PENDING, journal.claim("owner-g1", 2, "request-2").outcome)
    }

    @Test
    fun capacityEvictsOldestCompletedTerminalWhilePreservingPendingAndMostRecentTerminal() {
        val file = File(temp.root, "ipc-receipts-compact.bin")
        val journal = PersistentIpcReceiptJournal(file, "owner-g1", maxEntries = 3)
        assertEquals(IpcReceiptClaimOutcome.CLAIMED, journal.claim("owner-g1", 1, "req-1").outcome)
        assertEquals(IpcReceiptClaimOutcome.CLAIMED, journal.claim("owner-g1", 2, "req-2").outcome)
        assertEquals(IpcReceiptClaimOutcome.CLAIMED, journal.claim("owner-g1", 3, "req-pending").outcome)
        // Complete req-2 first, then req-1: req-2 is oldest completed terminal and must be evicted first.
        assertEquals(
            IpcReceiptRecordOutcome.RECORDED,
            journal.recordTerminal("owner-g1", 2, "req-2", "done", byteArrayOf(2)),
        )
        assertEquals(
            IpcReceiptRecordOutcome.RECORDED,
            journal.recordTerminal("owner-g1", 1, "req-1", "done", byteArrayOf(1)),
        )

        assertEquals(IpcReceiptClaimOutcome.CLAIMED, journal.claim("owner-g1", 4, "req-4").outcome)
        val reopened = PersistentIpcReceiptJournal(file, "owner-g1", maxEntries = 3)
        assertEquals(null, reopened.query("owner-g1", 2, "req-2"))
        val keptTerminal = reopened.claim("owner-g1", 1, "req-1")
        assertEquals(IpcReceiptClaimOutcome.TERMINAL, keptTerminal.outcome)
        assertArrayEquals(byteArrayOf(1), keptTerminal.receipt?.response)
        assertEquals(IpcReceiptClaimOutcome.PENDING, reopened.claim("owner-g1", 3, "req-pending").outcome)
        assertEquals(IpcReceiptClaimOutcome.PENDING, reopened.claim("owner-g1", 4, "req-4").outcome)

        // With 1 most-recent terminal + 2 pending, capacity refuses to drop either pending or the last replay key.
        assertEquals(IpcReceiptClaimOutcome.CAPACITY_REACHED, reopened.claim("owner-g1", 5, "req-5").outcome)
    }

    @Test
    fun capacityRefusesNewClaimsWhenAllEntriesArePending() {
        val file = File(temp.root, "ipc-receipts-all-pending.bin")
        val journal = PersistentIpcReceiptJournal(file, "owner-g1", maxEntries = 2)
        assertEquals(IpcReceiptClaimOutcome.CLAIMED, journal.claim("owner-g1", 1, "pending-1").outcome)
        assertEquals(IpcReceiptClaimOutcome.CLAIMED, journal.claim("owner-g1", 2, "pending-2").outcome)
        val before = file.readBytes()

        assertEquals(IpcReceiptClaimOutcome.CAPACITY_REACHED, journal.claim("owner-g1", 3, "pending-3").outcome)
        assertArrayEquals(before, file.readBytes())
        assertEquals(IpcReceiptClaimOutcome.PENDING, journal.claim("owner-g1", 1, "pending-1").outcome)
        assertEquals(IpcReceiptClaimOutcome.PENDING, journal.claim("owner-g1", 2, "pending-2").outcome)
    }

    @Test
    fun concurrentClaimsOfOneSequenceHaveOneOwnerAndOnlyReplaysForMatchingIdentity() {
        val journal = PersistentIpcReceiptJournal(File(temp.root, "ipc-receipts.bin"), "owner-g1")
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val claims = (0 until 16).map {
                pool.submit<IpcReceiptClaimOutcome> {
                    start.await()
                    journal.claim("owner-g1", 9, "request-9").outcome
                }
            }
            start.countDown()
            val outcomes = claims.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, outcomes.count { it == IpcReceiptClaimOutcome.CLAIMED })
            assertEquals(15, outcomes.count { it == IpcReceiptClaimOutcome.PENDING })
            assertTrue(outcomes.all { it == IpcReceiptClaimOutcome.CLAIMED || it == IpcReceiptClaimOutcome.PENDING })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun bitFlippedTerminalReceiptIsRejectedBeforeReplay() {
        val file = File(temp.root, "ipc-receipts.bin")
        writeV2Journal(file, listOf(
            RawEntry(sequence = 1, requestId = "request-1", responseCode = "applied",
                response = "original-result".toByteArray()),
        ))
        val corrupted = file.readBytes()
        // The response payload is the last field in the body, immediately before the SHA-256 trailer.
        corrupted[corrupted.size - CHECKSUM_BYTES - 1] =
            (corrupted[corrupted.size - CHECKSUM_BYTES - 1].toInt() xor 0x01).toByte()
        file.writeBytes(corrupted)

        val failure = runCatching {
            PersistentIpcReceiptJournal(file, "owner-g1").claim("owner-g1", 1, "request-1")
        }.exceptionOrNull()
        assertTrue(
            "a modified terminal receipt must fail at checksum validation, got $failure",
            failure is IOException && failure.message.orEmpty().contains("checksum"),
        )
    }

    @Test
    fun duplicateRequestIdsInChecksumValidJournalAreRejectedOnRead() {
        val file = File(temp.root, "ipc-receipts.bin")
        writeV2Journal(file, listOf(
            RawEntry(sequence = 1, requestId = "request-1"),
            RawEntry(sequence = 2, requestId = "request-1"),
        ))

        val failure = runCatching {
            PersistentIpcReceiptJournal(file, "owner-g1").claim("owner-g1", 3, "request-3")
        }.exceptionOrNull()
        assertTrue(
            "a valid checksum must not make duplicate request IDs acceptable; got $failure",
            failure is IOException && failure.message.orEmpty().contains("duplicate IPC request ID"),
        )
    }

    private data class RawEntry(
        val sequence: Long,
        val requestId: String,
        val responseCode: String? = null,
        val response: ByteArray? = null,
    )

    private fun writeV2Journal(file: File, entries: List<RawEntry>) {
        val body = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { output ->
                output.writeUTF(TEST_MAGIC)
                output.writeInt(TEST_VERSION)
                output.writeUTF("owner-g1")
                output.writeInt(entries.size)
                entries.forEach { entry ->
                    output.writeLong(entry.sequence)
                    output.writeUTF(entry.requestId)
                    val responseCode = entry.responseCode
                    val response = entry.response
                    val terminal = responseCode != null && response != null
                    output.writeBoolean(terminal)
                    if (terminal) {
                        val code = checkNotNull(responseCode)
                        val payload = checkNotNull(response)
                        output.writeUTF(code)
                        output.writeInt(payload.size)
                        output.write(payload)
                    }
                }
            }
            buffer.toByteArray()
        }
        val checksum = MessageDigest.getInstance("SHA-256").digest(body)
        file.writeBytes(body + checksum)
    }

    private companion object {
        const val CHECKSUM_BYTES = 32
        const val TEST_VERSION = 2
        const val TEST_MAGIC = "krono-ipc-terminal-receipts"
    }
}
