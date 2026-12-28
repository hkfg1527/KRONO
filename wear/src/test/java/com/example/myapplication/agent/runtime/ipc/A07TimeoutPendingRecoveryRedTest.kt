package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A07 recovery regression guards. These source contracts keep timeout recovery
 * read-only and require Pending failures to become an explicit UNKNOWN terminal
 * projection.
 */
class A07TimeoutPendingRecoveryRedTest {
    private val client = readProjectFile(
        "src/main/java/com/example/myapplication/agent/runtime/ipc/RuntimeWorkerClient.kt",
    )
    private val reply = readProjectFile(
        "src/main/java/com/example/myapplication/agent/runtime/ipc/RuntimeWorkerReply.kt",
    )

    @Test
    fun timeoutMustKeepARequestIdRecoveryQueryInsteadOfOnlyDroppingLocalReply() {
        assertTrue(
            "A timeout must retain a durable requestId and provide a read-only recovery query",
            client.contains("requestId") &&
                (client.contains("recoverRequest") || client.contains("queryReceipt")),
        )
    }

    @Test
    fun pendingAwaitFailureMustProjectUnknownTerminalState() {
        assertTrue(
            "Pending await exceptions must become an explicit UNKNOWN terminal result",
            reply.contains("RuntimeResultUnknown") &&
                reply.contains("catch") &&
                reply.contains("onResult"),
        )
    }
}
