package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.runtime.ipc.RuntimeHistoryWire
import com.example.myapplication.agent.session.SessionCodec
import com.example.myapplication.agent.session.SessionStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class RuntimeHistoryRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun all623SummariesAreReachableAndTheOldestCanBeOpenedWithoutLosingSelection() = runTest {
        val store = SessionStore(File(temp.newFolder(), "sessions.txt"))
        val sessions = List(623) { i ->
            ChatSession(id = "id-$i", title = "Room $i", createdAt = i.toLong(),
                history = listOf(ChatMessage(AgentRole.USER, "private-content-$i",
                    imageDataUrls = listOf("data:image/png;base64,private-$i"), imageCount = 1)),
                conversationBlocks = listOf(ConversationBlock.Text("blocks-$i", "private-content-$i")))
        }
        store.save(sessions, sessions.first().id).getOrThrow()
        val owner = AgentRuntime(store, { error("browsing must not instantiate a model") },
            scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler))
        try {
            val traversed = mutableListOf<String>()
            var offset: Int? = 0
            while (offset != null) {
                val page = checkNotNull(owner.historyPage(offset))
                val payload = RuntimeHistoryWire.encode(page)
                assertFalse(payload.contains("private-"))
                val received = checkNotNull(RuntimeHistoryWire.decode(payload))
                assertTrue(received.sessions.size <= RuntimeHistoryPaging.PAGE_SIZE)
                assertTrue(received.sessions.all { it.history.isEmpty() && it.conversationBlocks.isEmpty() })
                traversed += received.sessions.map(ChatSession::id)
                offset = received.nextOffset
            }
            assertEquals(sessions.map(ChatSession::id), traversed)
            assertEquals("id-0", owner.state.value.activeSessionId)
            assertTrue(owner.openHistorySession(traversed.last()))
            assertEquals("id-622", owner.state.value.activeSessionId)
            assertEquals("private-content-622", owner.state.value.activeSession.history.single().content)
        } finally { owner.shutdown() }
    }

    @Test fun laterRequestsOrLeaseRevocationPreventAnOlderSelectionFromCommitting() = runTest {
        val owner = AgentRuntime(null, { error("browsing must not instantiate a model") },
            scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler))
        try {
            val first = owner.state.value.activeSessionId
            val second = owner.createSession("other").id
            val stale = checkNotNull(owner.beginHistorySelection(first))
            assertTrue(owner.openHistorySession(second))
            assertFalse(stale())
            assertEquals(second, owner.state.value.activeSessionId)
            var authorized = true
            val delayed = checkNotNull(owner.beginHistorySelection(first) { authorized })
            authorized = false
            assertFalse(delayed())
            assertEquals(second, owner.state.value.activeSessionId)
        } finally { owner.shutdown() }
    }

    @Test fun writableShardRecoveryMergesNewEditsWithoutTreatingUnloadedOrBrokenRowsAsDeleted() = runTest {
        val dir = temp.newFolder()
        val file = File(dir, "sessions.txt")
        val store = SessionStore(file)
        val originals = listOf(
            ChatSession(id = "selected", title = "First room"),
            ChatSession(id = "broken", title = "Damaged storage"),
            ChatSession(id = "tail", title = "Unread history"),
        )
        store.save(originals, originals.first().id).getOrThrow()
        val originalIndex = file.readBytes()
        val key = Base64.getEncoder().encodeToString("broken".encodeToByteArray())
        val hash = file.readLines().single { it.startsWith("$key\t") }.split('\t')[1]
        val oversized = File(dir, "sessions.txt.tasks/$hash.task")
        val oversizedLength = 5L * 1024 * 1024
        RandomAccessFile(oversized, "rw").use { it.setLength(oversizedLength) }

        val owner = AgentRuntime(store, { error("history must not launch tools") },
            scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler))
        val id: String
        try {
            assertTrue(owner.state.value.historyRecoveryActive)
            val page = checkNotNull(owner.historyPage(0))
            val projected = checkNotNull(RuntimeHistoryWire.decode(RuntimeHistoryWire.encode(page)))
            assertTrue("broken" in projected.unavailableSessionIds)
            assertEquals(HistoryRecoveryStatus.TOO_LARGE, projected.recoveryStatus["broken"])
            assertFalse(owner.openHistorySession("broken"))
            var leaseChecks = 0
            val revokedWhileLoading = checkNotNull(owner.beginHistorySelection("tail") { ++leaseChecks == 1 })
            assertFalse(revokedWhileLoading())
            assertEquals(2, leaseChecks)
            assertEquals("selected", owner.state.value.activeSessionId)
            id = owner.createSession("Continued safely").id
            assertTrue(owner.switchSession(id))
        } finally { owner.shutdown() }

        val reopened = SessionStore(file)
        assertEquals("Continued safely", reopened.loadRecovered(id)?.title)
        assertEquals("Unread history", reopened.loadRecovered("tail")?.title)
        assertEquals(oversizedLength, oversized.length())
        assertArrayEquals(originalIndex, File(dir, "sessions.txt.recovery-original").readBytes())
    }

    @Test fun recoveryBrowsingDoesNotSynthesizeTasksOrWriteIdleLegacyPreviewBack() = runTest {
        val dir = temp.newFolder()
        val file = File(dir, "sessions.txt")
        val sessions = List(12) { n ->
            ChatSession(id = "legacy-$n", title = "History $n", createdAt = n.toLong(),
                taskStatus = TaskStatus.WAITING_APPROVAL,
                history = listOf(ChatMessage(AgentRole.USER, "fixture-$n:" + "x".repeat(539_000))))
        }
        // Deliberately over the old 8 MiB single-file restore limit, but individually valid rows.
        val baseline = SessionCodec.encode(sessions, sessions.first().id).encodeToByteArray()
        assertTrue(baseline.size > 8 * 1024 * 1024)
        file.writeBytes(baseline)
        val owner = AgentRuntime(SessionStore(file), { error("recovery must not replay") },
            scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler))
        try {
            assertTrue(checkNotNull(owner.historyPage(0)).limited)
            for (session in sessions) {
                assertTrue(session.id, owner.openHistorySession(session.id))
                assertEquals(TaskStatus.INTERRUPTED, owner.state.value.activeSession.taskStatus)
                assertEquals(null, owner.state.value.activeTask.pendingApproval)
                assertTrue(owner.state.value.sessions.size <= 2)
            }
        } finally { owner.shutdown() }
        assertArrayEquals(baseline, file.readBytes())
        assertFalse(File(dir, "sessions.txt.bak").exists())
    }

    @Test fun backupOnlyAndOversizedLegacyOwnersNeverAcceptWritesOrDispatch() = runTest {
        for (legacy in listOf(false, true)) {
            val dir = temp.newFolder()
            val file = File(dir, "sessions.txt")
            val backup = File(dir, "sessions.txt.bak")
            val first = ChatSession(id = "first", title = "First")
            val second = ChatSession(id = "second", title = "Second")
            if (legacy) {
                val key = Base64.getEncoder()
                fun text(value: String) = key.encodeToString(value.toByteArray())
                file.bufferedWriter().use { w ->
                    w.appendLine("v2")
                    w.appendLine("S\tsecond\t1\t${text("Second")}")
                    w.appendLine("H\tuser\t${text("x".repeat(6_400_000))}")
                    w.appendLine("S\tfirst\t2\t${text("First")}")
                    w.appendLine("A\tfirst")
                }
            } else {
                val seed = SessionStore(file)
                seed.save(listOf(first, second), "first").getOrThrow()
                seed.save(listOf(first, second), "second").getOrThrow()
                file.writeText("damaged primary")
            }
            val before = file.readBytes()
            val oldBackup = if (backup.exists()) backup.readBytes() else null
            val owner = AgentRuntime(SessionStore(file), { error("Read-only must not open a gateway") },
                scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler))
            try {
                val initial = owner.state.value
                assertTrue(initial.historyReadOnly)
                assertFalse(initial.sessionSaveFailed)
                assertFalse(owner.startTask("first", "would change title", emptyList()))
                assertFalse(owner.compactSession("first"))
                assertTrue(runCatching { owner.createSession("must not be created") }.isFailure)
                owner.deleteSession("first")
                owner.pruneExpiredSessionsAsync(Long.MAX_VALUE)
                assertEquals(initial, owner.state.value)
                assertNotNull(owner.historyPage(0))
                assertTrue(owner.openHistorySession("first"))
            } finally {
                owner.shutdown()
            }
            assertArrayEquals(before, file.readBytes())
            if (oldBackup != null) assertArrayEquals(oldBackup, backup.readBytes())
            else assertFalse(backup.exists())
        }
    }

    @Test fun noRecoverableIndexAllowsOnlyAnInMemoryRoomAndLeavesOriginalBytesAlone() = runTest {
        val dir = temp.newFolder()
        val file = File(dir, "sessions.txt").apply { writeText("invalid index fixture") }
        val before = file.readBytes()
        val owner = AgentRuntime(SessionStore(file), { error("Read-only must not open a gateway") },
            scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler))
        val filesAfterReading = dir.walk().map { it.relativeTo(dir).path }.toSet()
        try {
            assertTrue(owner.state.value.historyReadOnly)
            assertTrue(owner.state.value.sessionSaveFailed)
            val draftRoom = owner.createSession("Temporary")
            assertTrue(owner.state.value.sessions.any { it.id == draftRoom.id })
            assertFalse(owner.startTask(draftRoom.id, "must not dispatch", emptyList()))
        } finally { owner.shutdown() }
        assertArrayEquals(before, file.readBytes())
        assertFalse(File(dir, "sessions.txt.bak").exists())
        assertEquals(filesAfterReading, dir.walk().map { it.relativeTo(dir).path }.toSet())
        assertTrue(File(dir, "sessions.txt.tasks").list().orEmpty().isEmpty())
    }

    @Test fun cursorGenerationFollowsInsertDeleteAndSelectionAndCrossesTheWire() = runTest {
        val owner = AgentRuntime(null, { error("pagination must not start a model") },
            scope = backgroundScope, ioDispatcher = StandardTestDispatcher(testScheduler))
        try {
            repeat(15) { owner.createSession("Room $it") }
            val first = checkNotNull(owner.historyPage(0))
            val second = checkNotNull(owner.historyPage(checkNotNull(first.nextOffset)))
            assertEquals(first.generation, second.generation)
            assertTrue(first.sessions.map { it.id }.intersect(second.sessions.map { it.id }.toSet()).isEmpty())
            val created = owner.createSession("newest")
            val inserted = checkNotNull(owner.historyPage(12))
            assertNotEquals(second.generation, inserted.generation)
            assertTrue(owner.switchSession(created.id))
            val selected = checkNotNull(owner.historyPage(12))
            assertNotEquals(inserted.generation, selected.generation)
            owner.deleteSession(created.id)
            val deleted = checkNotNull(owner.historyPage(12))
            assertNotEquals(selected.generation, deleted.generation)
            assertEquals(deleted.generation, RuntimeHistoryWire.decode(RuntimeHistoryWire.encode(deleted))?.generation)
        } finally {
            owner.shutdown()
        }
    }
}
