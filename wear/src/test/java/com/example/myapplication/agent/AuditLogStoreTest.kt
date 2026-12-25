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
}
