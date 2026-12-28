package com.example.myapplication.agent.runtime.ipc

import org.junit.Assert.*
import org.junit.Test

class WorkerSnapshotReadyTest {
    @Test fun evenAValidHandshakeDoesNotAuthorizeCommandsBeforeSnapshot() {
        val first = WorkerSnapshotReady()
        assertFalse(first.awaitSettlement(0))
        assertFalse(first.hasSnapshot)
        first.close() // offline / revoked, wake any pending entry
        assertTrue(first.awaitSettlement(0))
        first.acceptSnapshot() // delayed reply from closed generation
        assertFalse(first.hasSnapshot)
        val replacement = WorkerSnapshotReady()
        assertFalse(replacement.awaitSettlement(0))
        replacement.acceptSnapshot()
        replacement.acceptSnapshot()
        assertTrue(replacement.awaitSettlement(0))
        assertTrue(replacement.hasSnapshot)
        replacement.close()
        assertFalse(replacement.hasSnapshot)
    }
}
