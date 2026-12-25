package com.example.myapplication.agent.session

import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SessionProjectionMarkerTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun markerRoundTripsAndRejectsMismatchedRows() {
        val file = File(temp.root, "sessions.txt")
        val store = SessionStore(file)
        val marker = SessionProjectionMarker(
            taskId = "task-1",
            runId = "run-1",
            requestId = "request-1",
            ownerEpoch = 7L,
            invocationId = "invocation-1",
            receiptCursor = 11L,
            evidenceCursor = 19L,
            taskStatus = TaskStatus.INTERRUPTED,
            committedAtMs = 23L,
        )

        store.save(listOf(ChatSession(id = "task-1", taskStatus = TaskStatus.INTERRUPTED)), "task-1").getOrThrow()
        store.saveProjectionMarker(marker).getOrThrow()

        assertEquals(marker, store.loadProjectionMarker("task-1"))
        assertNull(store.loadProjectionMarker("task-2"))
        assertEquals(marker, SessionStore(file).loadProjectionMarker("task-1"))
        store.save(emptyList(), "").getOrThrow()
        assertNull(SessionStore(file).loadProjectionMarker("task-1"))
    }
}
