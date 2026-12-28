package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A07 request-identity guard. Transport sequence is scoped to one Binder link
 * and resets after reconnect; it cannot be the durable idempotency key for a
 * side effect. Keep this red until the AIDL, service command and client result
 * all carry an independent requestId.
 */
class PersistentIpcRequestIdentityGuardTest {
    private val aidl = readProjectFile(
        "src/main/aidl/com/example/myapplication/agent/runtime/ipc/IRuntimeWorker.aidl",
    )
    private val service = readProjectFile(
        "src/main/java/com/example/myapplication/agent/runtime/ipc/RuntimeWorkerService.kt",
    )
    private val client = readProjectFile(
        "src/main/java/com/example/myapplication/agent/runtime/ipc/RuntimeWorkerClient.kt",
    )

    private fun declaration(source: String, marker: String): String =
        source.substringAfter(marker).substringBefore("\n    )")

    @Test
    fun binderMutationRequestCarriesIndependentDurableRequestId() {
        assertTrue(
            "IRuntimeWorker.request must carry requestId separately from transport sequence",
            aidl.contains("long sequence") &&
                aidl.contains("String requestId") &&
                aidl.indexOf("String requestId") > aidl.indexOf("long sequence"),
        )
    }

    @Test
    fun serviceAndClientPropagateRequestIdThroughCommandAndResult() {
        val command = declaration(service, "private data class Command(")
        val link = declaration(client, "private data class Link(")
        assertTrue(
            "RuntimeWorkerService must retain requestId in its durable command identity",
            command.contains("requestId"),
        )
        assertTrue(
            "RuntimeWorkerClient must retain an independent requestId with the link",
            link.contains("requestId"),
        )
    }
}
