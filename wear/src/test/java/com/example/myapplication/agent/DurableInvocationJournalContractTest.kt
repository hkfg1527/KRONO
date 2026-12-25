package com.example.myapplication.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DurableInvocationJournalContractTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val rawArguments = """{"path":"private-journal-fixture-73a1.txt","content":"secret-payload-91bc"}"""

    @Test
    fun stableIdentityMakesRepeatedIntentClaimIdempotentAcrossJournalReopen() {
        val journalFile = File(temp.root, "audit.jsonl")
        val digest = AuditLogStore.digestArguments(rawArguments)
        val firstId = stableId(digest)
        val recreatedId = stableId(digest)
        val intent = intent(firstId, digest)

        assertEquals("restored run/turn/call must recreate the same journal key", firstId, recreatedId)
        assertEquals(ToolInvocationAdmission.CLAIMED,
            AuditLogStore(journalFile).beginToolInvocation(intent).getOrThrow())

        // UNRESOLVED is the expected fail-closed idempotent result: the durable intent exists,
        // but a missing receipt never permits a second side effect.
        assertEquals(ToolInvocationAdmission.UNRESOLVED,
            AuditLogStore(journalFile).beginToolInvocation(intent.copy(invocationId = recreatedId)).getOrThrow())
        assertEquals("repeat claims must not append a second intent row", 1,
            File(temp.root, "tool-execution-ledger.jsonl").readLines().size)

        val reopened = AuditLogStore(journalFile)
        val restored = reopened.findToolInvocation("run-journal-1", recreatedId).getOrThrow()
        assertEquals(intent, restored?.intent)
        assertEquals(null, restored?.receipt)
        assertEquals(ToolInvocationAdmission.UNRESOLVED,
            reopened.beginToolInvocation(intent).getOrThrow())
    }

    @Test
    fun sameInvocationIdWithDifferentToolOrArgumentDigestIsAConflict() {
        val journalFile = File(temp.root, "conflict-audit.jsonl")
        val store = AuditLogStore(journalFile)
        val invocationId = stableId(AuditLogStore.digestArguments(rawArguments))
        val original = intent(invocationId, AuditLogStore.digestArguments(rawArguments))
        assertEquals(ToolInvocationAdmission.CLAIMED, store.beginToolInvocation(original).getOrThrow())

        val changedTool = original.copy(toolName = "fs.read")
        val changedDigest = original.copy(argumentDigest = AuditLogStore.digestArguments("different arguments"))
        assertEquals(ToolInvocationAdmission.CONFLICT, store.beginToolInvocation(changedTool).getOrThrow())
        assertEquals(ToolInvocationAdmission.CONFLICT, store.beginToolInvocation(changedDigest).getOrThrow())

        val persisted = AuditLogStore(journalFile).findToolInvocation(original.runId, invocationId).getOrThrow()
        assertEquals(original, persisted?.intent)
        assertEquals(1, File(temp.root, "tool-execution-ledger.jsonl").readLines().size)
    }

    @Test
    fun executionJournalStoresOnlyArgumentDigestAndNotRawArguments() {
        val journalFile = File(temp.root, "privacy-audit.jsonl")
        val digest = AuditLogStore.digestArguments(rawArguments)
        val invocationId = stableId(digest)
        val intent = intent(invocationId, digest)

        assertEquals(ToolInvocationAdmission.CLAIMED,
            AuditLogStore(journalFile).beginToolInvocation(intent).getOrThrow())

        val journalText = File(temp.root, "tool-execution-ledger.jsonl").readText()
        assertTrue(journalText.contains(digest))
        assertFalse("raw tool arguments must never be persisted", journalText.contains(rawArguments))
        assertFalse(journalText.contains("private-journal-fixture-73a1.txt"))
        assertFalse(journalText.contains("secret-payload-91bc"))
    }

    @Test
    fun nullableOptionalFieldsRoundTripWithoutNullabilityFailure() {
        val journalFile = File(temp.root, "nullable-audit.jsonl")
        val digest = AuditLogStore.digestArguments("{}")
        val invocation = DurableInvocationIdentity.create(
            runId = "run-journal-2",
            turnOrdinal = 1,
            callOrdinal = 1,
            providerCallId = null,
            toolName = "fs.read",
            argumentDigest = digest,
        )
        val intent = ToolInvocationIntent(
            runId = "run-journal-2",
            requestId = "request-journal-2",
            ownerEpoch = 1L,
            invocationId = invocation,
            toolName = "fs.read",
            argumentDigest = digest,
            approvalRef = null,
        )

        assertEquals(ToolInvocationAdmission.CLAIMED,
            AuditLogStore(journalFile).beginToolInvocation(intent).getOrThrow())

        val restored = AuditLogStore(journalFile)
            .findToolInvocation(intent.runId, intent.invocationId)
            .getOrThrow()
        assertEquals(intent, restored?.intent)
        assertEquals(null, restored?.receipt)
    }

    private fun stableId(argumentDigest: String): String = DurableInvocationIdentity.create(
        runId = "run-journal-1",
        turnOrdinal = 3,
        callOrdinal = 2,
        providerCallId = null,
        toolName = "fs.write",
        argumentDigest = argumentDigest,
    )

    private fun intent(invocationId: String, argumentDigest: String) = ToolInvocationIntent(
        runId = "run-journal-1",
        requestId = "request-journal-1",
        ownerEpoch = 12L,
        invocationId = invocationId,
        toolName = "fs.write",
        argumentDigest = argumentDigest,
        approvalRef = "approval-journal-1",
    )
}
