package com.example.myapplication.agent.session

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.contract.ConversationBlock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SessionTaskPersistenceTest {
    @get:Rule val temp = TemporaryFolder()
    private val file get() = File(temp.root, "sessions.txt")
    private fun task(id: String, title: String = id) = ChatSession(
        id = id, title = title, createdAt = 123L, conversationBlocks = emptyList()
    )

    @Test fun taskPhasesAndErrorReceiptsSurviveReload() {
        val records = TaskStatus.entries.mapIndexed { n, status ->
            task("task-$n").copy(taskStatus = status, history = listOf(
                ChatMessage(AgentRole.ASSISTANT, toolCalls = listOf(ToolCall("id", "clock", "{}"))),
                ChatMessage(AgentRole.TOOL, "result", toolCallId = "id", name = "clock", toolError = n % 2 == 0)
            ))
        }
        SessionStore(file).save(records, records.first().id).getOrThrow()
        val recovered = SessionStore(file).load()!!.sessions
        assertEquals(TaskStatus.entries, recovered.map { it.taskStatus })
        assertEquals(records, recovered)
    }

    @Test fun unchangedSavePreservesPriorGoodGenerationAndCorruptionOnlyRollsBackOneTask() {
        val store = SessionStore(file)
        val old = listOf(task("a", "first"), task("b", "before"))
        val current = listOf(task("a", "broken"), task("b", "after"))
        store.save(old, "a").getOrThrow()
        store.save(current, "b").getOrThrow()
        store.save(current, "b").getOrThrow()
        val broken = temp.root.walkTopDown().single { it.extension == "task" && it.readText().contains("YnJva2Vu") }
        broken.writeText("truncated")
        val restarted = SessionStore(file)
        val recovered = restarted.load()!!
        assertEquals(listOf("first", "after"), recovered.sessions.map { it.title })
        restarted.save(recovered.sessions, recovered.activeSessionId).getOrThrow()
        assertEquals(recovered, SessionStore(file).load())
    }

    @Test fun sameTaskConcurrentEditReportsConflictAndKeepsNewerVersion() {
        val store = SessionStore(file)
        store.save(listOf(task("a")), "a").getOrThrow()
        val stale = SessionStore(file)
        stale.load()
        store.save(listOf(task("a", "new")), "a").getOrThrow()
        assertTrue(stale.save(listOf(task("a", "stale")), "a").isFailure)
        assertEquals("new", store.load()!!.sessions.single().title)
    }

    @Test fun imagesAcrossShardsShareOneMemoryBudget() {
        val image = "X".repeat(SessionCodec.MAX_PERSISTED_IMAGE_CHARS / 2 + 1)
        val records = listOf("a", "b").map { id ->
            task(id).copy(history = listOf(ChatMessage(AgentRole.USER, id, imageDataUrls = listOf(image))))
        }
        SessionStore(file).save(records, "b").getOrThrow()
        val messages = SessionStore(file).load()!!.sessions.flatMap { it.history }
        assertEquals(1, messages.sumOf { it.imageDataUrls.size })
        assertEquals(listOf(1, 1), messages.map { it.imageCount })
        assertEquals(listOf("a", "b"), messages.map { it.content })
    }

    @Test fun pairedParallelCallsAndTimelineSurviveRestartWithoutReorderingOrInventingReceipts() {
        val calls = listOf(ToolCall("id-1", "lookup", "{\"query\":\"🙂\\t\"}"), ToolCall("id-2", "time", "{}"))
        val answer = ChatMessage(
            AgentRole.ASSISTANT, toolCalls = calls, reasoningContent = "检查\t资料\n",
            promptTokens = 12, completionTokens = 7, finishReason = "tool_calls"
        )
        val history = listOf(
            ChatMessage(AgentRole.USER, "查一下"), answer,
            ChatMessage(AgentRole.TOOL, "12:00", toolCallId = "id-2", name = "time"),
            ChatMessage(AgentRole.TOOL, "多行\n\t🙂", toolCallId = "id-1", name = "lookup"),
            ChatMessage(AgentRole.ASSISTANT, "已完成")
        )
        val blocks = listOf(
            ConversationBlock.Text("user", "查一下", isUser = true),
            ConversationBlock.Thought("think", "检查\t资料\n", 320, startedAtMs = 420),
            ConversationBlock.ToolCall("a", "lookup", calls.first().arguments, "两项\t结果"),
            ConversationBlock.ToolCall("b", "time", "{}", "12:00"),
            ConversationBlock.Text("answer", "已完成")
        )
        val complete = task("a").copy(conversationBlocks = blocks, history = history)
        val partial = task("b").copy(history = history.take(3), conversationBlocks = listOf(
            ConversationBlock.ToolCall("pending", "lookup", "{}", isExecuting = true)
        ))
        SessionStore(file).save(listOf(complete, partial), "b").getOrThrow()
        val snapshot = SessionStore(file).load()!!
        assertEquals(history, snapshot.sessions[0].history)
        assertEquals(blocks, snapshot.sessions[0].conversationBlocks)
        assertEquals(partial, snapshot.sessions[1])
        assertEquals("b", snapshot.activeSessionId)
    }

    @Test fun upgradingV1OrV2PreservesHistoryAndKeepsPayloadOutsideTheIndex() {
        for (version in listOf("v1", "v2")) {
            val legacy = File(temp.root, "$version.txt")
            legacy.writeText("$version\nS\ta\t123\tb2xk\nH\tuser\taGVsbG8=\nB\tu\taGVsbG8=\nA\ta\n")
            val store = SessionStore(legacy)
            val before = store.load()!!
            assertEquals("hello", before.sessions.single().history.single().content)
            store.save(before.sessions + task("b"), "a").getOrThrow()
            assertFalse("索引不得复制对话正文", legacy.readText().contains("aGVsbG8="))
            val reopened = SessionStore(legacy).load()!!
            assertEquals(before.sessions.single(), reopened.sessions.first())
            assertEquals("a", reopened.activeSessionId)
        }
    }

    @Test fun v2BackupMigratesImagePlaceholdersAndAssistantReasoningAfterACorruptMainSnapshot() {
        file.writeText("corrupt")
        File(temp.root, "sessions.txt.bak").writeText(
            "v2\nS\ta\t123\tb2xk\nH\tuser\taGVsbG8=\t2\t\taW1hZ2U=\n" +
                "H\tassistant\tb2s=\t0\tdGhpbms=\t\nB\tu\taGVsbG8=\t2\nA\ta\n"
        )
        val store = SessionStore(file)
        val loaded = store.load()!!
        val session = loaded.sessions.single()
        assertEquals(2, session.history.first().imageCount)
        assertEquals(listOf("image"), session.history.first().imageDataUrls)
        assertEquals("think", session.history.last().reasoningContent)
        assertEquals(2, (session.conversationBlocks.single() as ConversationBlock.Text).imageCount)
        store.save(loaded.sessions, loaded.activeSessionId).getOrThrow()
        assertEquals(loaded, SessionStore(file).load())
    }

    @Test fun savingOnlyOneChangedTaskDoesNotRewriteItsNeighbour() {
        val store = SessionStore(file)
        val first = task("a")
        val neighbour = task("../unsafe-id").copy(history = listOf(ChatMessage(AgentRole.USER, "hello")))
        store.save(listOf(first, neighbour), "a").getOrThrow()
        val shards = temp.root.walkTopDown().filter { it.isFile && it.extension == "task" }.toList()
        assertEquals("各任务独立分片，任务名不得当作路径", 2, shards.size)
        val unchanged = shards.single { it.readText().contains("aGVsbG8=") }
        assertTrue(unchanged.setLastModified(1_700_000_000_000L))
        val time = unchanged.lastModified()
        store.save(listOf(first.copy(title = "new"), neighbour), "a").getOrThrow()
        assertEquals(time, unchanged.lastModified())
        assertEquals(neighbour, SessionStore(file).load()!!.sessions.last())
    }

    @Test fun twoWritersCanSaveDisjointTasksFromTheSameSnapshot() {
        SessionStore(file).save(listOf(task("a"), task("b")), "a").getOrThrow()
        val first = SessionStore(file)
        val second = SessionStore(file)
        val left = first.load()!!.sessions
        val right = second.load()!!.sessions
        first.save(listOf(left[0].copy(title = "A"), left[1]), "a").getOrThrow()
        second.save(listOf(right[0], right[1].copy(title = "B")), "b").getOrThrow()
        val fresh = SessionStore(file).load()!!
        assertEquals(listOf("A", "B"), fresh.sessions.map { it.title })
        assertEquals("b", fresh.activeSessionId)
    }

    @Test fun concurrentWritersDoNotLoseTasksOrLeakTemporaryFiles() {
        val pool = Executors.newFixedThreadPool(3)
        try {
            val writes = (1..6).map { index ->
                pool.submit<Unit> {
                    val id = "task-$index"
                    SessionStore(file).save(listOf(task(id)), id).getOrThrow()
                }
            }
            writes.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals((1..6).map { "task-$it" }.toSet(), SessionStore(file).load()!!.sessions.map { it.id }.toSet())
            assertFalse(temp.root.walkTopDown().any { it.extension == "tmp" })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun deletedTasksCannotReturnThroughAStaleWriterOrBackup() {
        val store = SessionStore(file)
        store.save(listOf(task("a"), task("b")), "a").getOrThrow()
        val stale = SessionStore(file)
        val prior = stale.load()!!
        store.save(listOf(task("b")), "b").getOrThrow()
        stale.save(prior.sessions, "a").getOrThrow()
        assertEquals(listOf("b"), SessionStore(file).load()!!.sessions.map { it.id })
        store.save(emptyList(), "").getOrThrow()
        assertNull(SessionStore(file).load())
        file.writeText("broken")
        assertNull(SessionStore(file).load())
    }

    @Test fun staleEmptySnapshotCannotEraseNewRowsItNeverRead() {
        val stale = SessionStore(file)
        val first = task("first")
        stale.save(listOf(first), "first").getOrThrow()
        SessionStore(file).save(listOf(task("unseen")), "unseen").getOrThrow()
        stale.save(emptyList(), "").getOrThrow()
        assertEquals(listOf("unseen"), SessionStore(file).load()!!.sessions.map { it.id })
    }

    @Test fun staleRecoveryDeletionCannotEraseAnEditedTask() {
        val stale = SessionStore(file)
        stale.save(listOf(task("first"), task("second")), "first").getOrThrow()
        assertNotNull(stale.loadRecovered("first"))
        val latest = SessionStore(file)
        val updated = latest.loadRecovered("first")!!.copy(title = "newer")
        latest.saveRecovered(listOf(updated), "first").getOrThrow()
        val before = file.readBytes()
        assertTrue(stale.saveRecovered(emptyList(), "second", setOf("first")).isFailure)
        assertArrayEquals(before, file.readBytes())
        assertEquals(updated, SessionStore(file).loadRecovered("first"))
    }
}
