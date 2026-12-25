package com.example.myapplication.agent

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A04 migration guard: pre-cursor receipt rows remain readable and expose null. */
class ToolInvocationJournalReceiptCursorLegacyTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun legacyReceiptWithoutCursorLoadsAsNull() {
        val audit = File(temp.root, "audit.jsonl")
        val ledger = File(temp.root, "tool-execution-ledger.jsonl")
        val digest = "a".repeat(64)
        val receiptDigest = "b".repeat(64)
        ledger.writeText(
            """
            {"phase":"INTENT","timestampMs":1,"runId":"legacy-run","requestId":"legacy-request","ownerEpoch":1,"invocationId":"legacy-invocation","toolName":"fixture.read","argumentDigest":"$digest","approvalRef":null,"outcome":null,"receiptDigest":null}
            {"phase":"RECEIPT","timestampMs":2,"runId":"legacy-run","requestId":"legacy-request","ownerEpoch":1,"invocationId":"legacy-invocation","toolName":"fixture.read","argumentDigest":"$digest","approvalRef":null,"outcome":"REPORTED_OK","receiptDigest":"$receiptDigest"}
            """.trimIndent() + "\n",
        )

        val state = AuditLogStore(audit)
            .findToolInvocation("legacy-run", "legacy-invocation")
            .getOrThrow()
        assertNotNull(state)
        assertNotNull(state?.receipt)
        assertNull("旧格式没有 receiptCursor 时必须保守读取为 null", state?.receipt?.receiptCursor)
    }
}
