package com.example.myapplication.agent

import com.example.myapplication.agent.privilege.PrivilegeBackend
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AuditLogStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val file get() = File(temp.root, "audit.jsonl")

    @Test
    fun writesOnlyStructuredMetadataAsOneJsonObjectPerLine() {
        val entry = AuditRecord(
            timestampMs = 123L,
            operation = AuditOperation.SHELL_COMMAND,
            toolName = "run_shell",
            backend = PrivilegeBackend.ROOT,
            risk = ShellDanger.SAFE,
            outcome = AuditOutcome.SUCCEEDED,
            exitCode = 0,
        )
        AuditLogStore(file).append(entry).getOrThrow()

        val lines = file.readLines()
        assertEquals(1, lines.size)
        val json = JSONObject(lines.single())
        assertEquals(lines.single(), "ROOT", json.getString("backend"))
        assertEquals("SAFE", json.getString("risk"))
        assertEquals(0, json.getInt("exitCode"))
        assertFalse(json.has("command"))
        assertFalse(json.has("arguments"))
        assertFalse(json.has("output"))
        assertEquals(listOf(entry), AuditLogStore(file).readAll().getOrThrow())
    }

    @Test
    fun concurrentStoreInstancesAppendWithoutLosingOrCombiningRecords() {
        val count = 24
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(6)
        try {
            val writers = (1..count).map { index ->
                pool.submit {
                    start.await()
                    AuditLogStore(file).append(
                        AuditRecord(
                            timestampMs = index.toLong(),
                            operation = AuditOperation.TOOL_CALL,
                            toolName = "tool_$index",
                            outcome = AuditOutcome.SUCCEEDED,
                        )
                    ).getOrThrow()
                }
            }
            start.countDown()
            writers.forEach { it.get(5, TimeUnit.SECONDS) }
            val entries = AuditLogStore(file).readAll().getOrThrow()
            assertEquals(count, entries.size)
            assertEquals((1..count).map { "tool_$it" }.toSet(), entries.map { it.toolName }.toSet())
            assertTrue(file.readLines().all { runCatching { JSONObject(it) }.isSuccess })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun intentSurvivesReopenAndAnUnpairedIntentCannotBeClaimedAgain() {
        val store = AuditLogStore(file)
        val intent = ToolInvocationIntent(
            runId = "run-1",
            requestId = "request-1",
            ownerEpoch = 4L,
            invocationId = "invoke-1",
            toolName = "fixture.write",
            argumentDigest = AuditLogStore.digestArguments("{\"value\":1}"),
            approvalRef = "approval-1",
        )

        assertEquals(ToolInvocationAdmission.CLAIMED, store.beginToolInvocation(intent).getOrThrow())
        assertEquals(
            "重新创建 store 后，只有 intent 的调用必须被视为未知并阻止重放",
            ToolInvocationAdmission.UNRESOLVED,
            AuditLogStore(file).beginToolInvocation(intent).getOrThrow(),
        )
        val snapshot = AuditLogStore(file).findToolInvocation("run-1", "invoke-1").getOrThrow()
        assertEquals(intent, snapshot?.intent)
        assertEquals(null, snapshot?.receipt)
        val journalText = File(temp.root, "tool-execution-ledger.jsonl").readText()
        assertTrue("账本只保存参数摘要，不能落盘原参数", !journalText.contains("{\"value\":1}"))
    }

    @Test
    fun matchingTerminalReceiptIsReusedAndConflictingIdentityIsRejected() {
        val store = AuditLogStore(file)
        val intent = ToolInvocationIntent(
            runId = "run-2",
            requestId = "request-2",
            ownerEpoch = 7L,
            invocationId = "invoke-2",
            toolName = "fixture.write",
            argumentDigest = AuditLogStore.digestArguments("{\"value\":2}"),
        )
        val receipt = ToolInvocationReceipt(
            intent = intent,
            outcome = ToolInvocationOutcome.REPORTED_OK,
            receiptDigest = AuditLogStore.digestArguments("{\"status\":\"ok\"}"),
        )

        assertEquals(ToolInvocationAdmission.CLAIMED, store.beginToolInvocation(intent).getOrThrow())
        assertTrue(store.recordToolInvocationReceipt(receipt).getOrThrow())
        assertFalse("同一终态收据重复写入应幂等", AuditLogStore(file).recordToolInvocationReceipt(receipt).getOrThrow())
        assertEquals(
            ToolInvocationAdmission.ALREADY_RECORDED,
            AuditLogStore(file).beginToolInvocation(intent).getOrThrow(),
        )
        assertEquals(
            receipt.copy(receiptCursor = 1L),
            AuditLogStore(file).findToolInvocation("run-2", "invoke-2").getOrThrow()?.receipt,
        )

        val changedArguments = intent.copy(argumentDigest = AuditLogStore.digestArguments("{\"value\":3}"))
        assertEquals(ToolInvocationAdmission.CONFLICT, AuditLogStore(file).beginToolInvocation(changedArguments).getOrThrow())
        val staleOwner = intent.copy(ownerEpoch = intent.ownerEpoch + 1)
        assertEquals(ToolInvocationAdmission.CONFLICT, AuditLogStore(file).beginToolInvocation(staleOwner).getOrThrow())
    }

    @Test
    fun concurrentClaimsForOneInvocationHaveExactlyOneOwner() {
        val intent = ToolInvocationIntent(
            runId = "run-3",
            requestId = "request-3",
            ownerEpoch = 1L,
            invocationId = "invoke-3",
            toolName = "fixture.write",
            argumentDigest = AuditLogStore.digestArguments("{}"),
        )
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val claims = (1..8).map {
                pool.submit<ToolInvocationAdmission> {
                    start.await()
                    AuditLogStore(file).beginToolInvocation(intent).getOrThrow()
                }
            }
            start.countDown()
            val outcomes = claims.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, outcomes.count { it == ToolInvocationAdmission.CLAIMED })
            assertEquals(7, outcomes.count { it == ToolInvocationAdmission.UNRESOLVED })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun incompleteTailMakesJournalFailClosedWithoutAppendingAnotherIntent() {
        val journal = File(temp.root, "tool-execution-ledger.jsonl")
        journal.writeText("{\"phase\":\"INTENT\"}")
        val original = journal.readBytes()
        val intent = ToolInvocationIntent(
            runId = "run-corrupt",
            requestId = "request-corrupt",
            ownerEpoch = 0L,
            invocationId = "invoke-corrupt",
            toolName = "fixture.write",
            argumentDigest = AuditLogStore.digestArguments("{}"),
        )

        assertTrue(AuditLogStore(file).beginToolInvocation(intent).isFailure)
        assertTrue(original.contentEquals(journal.readBytes()))
    }

    @Test
    fun compactionDropsOldestResolvedInvocationsWhilePreservingUnresolvedAndUnknown() {
        val journal = File(temp.root, "tool-execution-ledger.jsonl")
        val store = AuditLogStore(file, maxJournalBytes = 2600L)

        fun intentFor(id: String) = ToolInvocationIntent(
            runId = "run-compact",
            requestId = "request-compact",
            ownerEpoch = 1L,
            invocationId = id,
            toolName = "fixture.write",
            argumentDigest = AuditLogStore.digestArguments(id),
        )
        fun receiptFor(intent: ToolInvocationIntent, outcome: ToolInvocationOutcome = ToolInvocationOutcome.REPORTED_OK) =
            ToolInvocationReceipt(
                intent = intent,
                outcome = outcome,
                receiptDigest = AuditLogStore.digestArguments("receipt:${intent.invocationId}"),
            )

        val resolvedOld = intentFor("inv-resolved-old")
        val unresolved = intentFor("inv-unresolved")
        val unknown = intentFor("inv-unknown")
        val resolvedMid = intentFor("inv-resolved-mid")
        val newest = intentFor("inv-newest")

        assertEquals(ToolInvocationAdmission.CLAIMED, store.beginToolInvocation(resolvedOld).getOrThrow())
        assertTrue(store.recordToolInvocationReceipt(receiptFor(resolvedOld)).getOrThrow())
        assertEquals(ToolInvocationAdmission.CLAIMED, store.beginToolInvocation(unresolved).getOrThrow())
        assertEquals(ToolInvocationAdmission.CLAIMED, store.beginToolInvocation(unknown).getOrThrow())
        assertTrue(store.recordToolInvocationReceipt(receiptFor(unknown, ToolInvocationOutcome.UNKNOWN)).getOrThrow())
        assertEquals(ToolInvocationAdmission.CLAIMED, store.beginToolInvocation(resolvedMid).getOrThrow())
        assertTrue(store.recordToolInvocationReceipt(receiptFor(resolvedMid)).getOrThrow())

        // Trigger compaction past 2600 bytes: oldest resolved pair must be dropped, while unresolved and UNKNOWN stay.
        assertEquals(ToolInvocationAdmission.CLAIMED, store.beginToolInvocation(newest).getOrThrow())
        assertTrue(journal.length() <= 2600L)

        val reopened = AuditLogStore(file, maxJournalBytes = 2600L)
        assertEquals(null, reopened.findToolInvocation("run-compact", "inv-resolved-old").getOrThrow())
        assertEquals(resolvedMid, reopened.findToolInvocation("run-compact", "inv-resolved-mid").getOrThrow()?.intent)
        assertEquals(unresolved, reopened.findToolInvocation("run-compact", "inv-unresolved").getOrThrow()?.intent)
        assertEquals(null, reopened.findToolInvocation("run-compact", "inv-unresolved").getOrThrow()?.receipt)
        assertEquals(
            ToolInvocationOutcome.UNKNOWN,
            reopened.findToolInvocation("run-compact", "inv-unknown").getOrThrow()?.receipt?.outcome,
        )
        assertEquals(ToolInvocationAdmission.UNRESOLVED, reopened.beginToolInvocation(unresolved).getOrThrow())
        assertEquals(newest, reopened.findToolInvocation("run-compact", "inv-newest").getOrThrow()?.intent)

        // Recording the newest receipt must keep receiptCursor strictly monotonic above resolvedMid (3).
        val persistedNewest = reopened.recordToolInvocationReceiptWithCursor(receiptFor(newest)).getOrThrow()
        assertEquals(4L, persistedNewest.receiptCursor)
    }

    @Test
    fun compactionFailsClosedWhenOnlyUnresolvedInvocationsFillJournal() {
        val journal = File(temp.root, "tool-execution-ledger.jsonl")
        val store = AuditLogStore(file, maxJournalBytes = 900L)

        fun intentFor(id: String) = ToolInvocationIntent(
            runId = "run-full",
            requestId = "request-full",
            ownerEpoch = 1L,
            invocationId = id,
            toolName = "fixture.write",
            argumentDigest = AuditLogStore.digestArguments(id),
        )

        assertEquals(ToolInvocationAdmission.CLAIMED, store.beginToolInvocation(intentFor("inv-1")).getOrThrow())
        assertEquals(ToolInvocationAdmission.CLAIMED, store.beginToolInvocation(intentFor("inv-2")).getOrThrow())
        val before = journal.readBytes()

        assertTrue(store.beginToolInvocation(intentFor("inv-3")).isFailure)
        assertTrue(before.contentEquals(journal.readBytes()))
    }

    @Test
    fun snapshotCacheReusesUnchangedJournalAndInvalidatesOnWriteOrExternalChange() {
        val journal = File(temp.root, "tool-execution-ledger.jsonl")
        val store = AuditLogStore(file)
        val first = ToolInvocationIntent(
            runId = "run-cache",
            requestId = "request-cache",
            ownerEpoch = 1L,
            invocationId = "inv-1",
            toolName = "fixture.read",
            argumentDigest = AuditLogStore.digestArguments("1"),
        )
        assertEquals(ToolInvocationAdmission.CLAIMED, store.beginToolInvocation(first).getOrThrow())
        assertEquals(0, store.journalDiskReadCount.get())

        // First read populates cache; second read and another store instance hit the same cache entry.
        assertEquals(first, store.findToolInvocation("run-cache", "inv-1").getOrThrow()?.intent)
        assertEquals(1, store.journalDiskReadCount.get())
        assertEquals(first, store.findToolInvocation("run-cache", "inv-1").getOrThrow()?.intent)
        assertEquals(1, store.journalDiskReadCount.get())

        val secondStore = AuditLogStore(file)
        assertEquals(first, secondStore.findToolInvocation("run-cache", "inv-1").getOrThrow()?.intent)
        assertEquals(0, secondStore.journalDiskReadCount.get())

        // Write invalidates cache so subsequent read re-decodes from disk.
        assertTrue(store.recordToolInvocationReceipt(
            ToolInvocationReceipt(
                intent = first,
                outcome = ToolInvocationOutcome.REPORTED_OK,
                receiptDigest = AuditLogStore.digestArguments("ok"),
            )
        ).getOrThrow())
        assertEquals(
            ToolInvocationOutcome.REPORTED_OK,
            store.findToolInvocation("run-cache", "inv-1").getOrThrow()?.receipt?.outcome,
        )
        assertEquals(2, store.journalDiskReadCount.get())

        // External file length change invalidates cache.
        val externalIntent = first.copy(invocationId = "inv-external")
        val appendedLine = """{"phase":"INTENT","timestampMs":9,"runId":"run-cache","requestId":"request-cache","ownerEpoch":1,"invocationId":"inv-external","toolName":"fixture.read","argumentDigest":"${externalIntent.argumentDigest}","approvalRef":null,"outcome":null,"receiptDigest":null,"receiptCursor":null}""" + "\n"
        journal.appendText(appendedLine)
        assertEquals(externalIntent, store.findToolInvocation("run-cache", "inv-external").getOrThrow()?.intent)
        assertEquals(3, store.journalDiskReadCount.get())
    }
}
