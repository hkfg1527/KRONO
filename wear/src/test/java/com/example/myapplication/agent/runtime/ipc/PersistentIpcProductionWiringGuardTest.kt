package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A07 production wiring red light.
 *
 * [PersistentIpcReceiptJournalTest] proves the journal's isolated claim and
 * terminal-receipt contract. It cannot prove that a Binder request reaches
 * that journal before a runtime side effect, or that the terminal response is
 * recorded before it is delivered to the client. Keep this guard until the
 * RuntimeWorkerService and its owner dependencies are wired through the
 * durable request identity path.
 */
class PersistentIpcProductionWiringGuardTest {
    private val dependencies = readProjectFile(
        "src/main/java/com/example/myapplication/agent/RuntimeDependencies.kt",
    )
    private val service = readProjectFile(
        "src/main/java/com/example/myapplication/agent/runtime/ipc/RuntimeWorkerService.kt",
    )

    @Test
    fun runtimeOwnerProvidesOnePersistentIpcJournal() {
        assertTrue(
            "RuntimeDependencies must own the persistent IPC receipt journal",
            dependencies.contains("PersistentIpcReceiptJournal") &&
                dependencies.contains("ipcReceiptJournal") &&
                dependencies.contains("ipc-receipts"),
        )
    }

    @Test
    fun binderServiceClaimsAndRecordsEachDurableRequest() {
        assertTrue(
            "RuntimeWorkerService must claim a durable request before dispatch and record its terminal response",
            service.contains("PersistentIpcReceiptJournal") &&
                service.contains(".claim(") &&
                service.contains(".recordTerminal(") &&
                service.contains("requestId"),
        )
    }
}
