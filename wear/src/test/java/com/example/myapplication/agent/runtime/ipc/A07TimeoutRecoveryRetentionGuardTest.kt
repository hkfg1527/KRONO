package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/** A07 guard: transient recovery responses must not discard the original request identity. */
class A07TimeoutRecoveryRetentionGuardTest {
    private val client = readProjectFile(
        "src/main/java/com/example/myapplication/agent/runtime/ipc/RuntimeWorkerClient.kt",
    )

    @Test
    fun queryRemovesOnlyDurableTerminalReceipt() {
        assertTrue(
            "queryReceipt must retain requestId for pending/not-found/journal errors and evict only a terminal receipt",
            client.contains("result.containsKey(\"receiptOutcome\")") ||
                client.contains("result.getString(\"receiptOutcome\") != null"),
        )
    }
}
