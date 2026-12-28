package com.example.myapplication.agent.session

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.contract.ConversationBlock
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class SessionBoundedRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val target get() = File(tmp.root, "sessions.txt")

    @Test fun boundedColdReadKeepsThreeConcurrentTasksAndDisclosesImageProjection() {
        val picture = "data:image/png;base64," + "Z".repeat(90_000)
        val turns = List(90) { index ->
            ChatMessage(AgentRole.USER, "旧内容-$index",
                imageDataUrls = if (index == 89) listOf(picture, picture) else emptyList())
        }
        val tasks = List(3) { n ->
            ChatSession(id = "live-$n", title = "任务 $n", createdAt = n.toLong(),
                conversationBlocks = listOf(ConversationBlock.Text("review-$n", "评审保留 $n")),
                history = turns, taskStatus = TaskStatus.WAITING_APPROVAL)
        }
        val store = SessionStore(target)
        store.save(tasks, tasks.first().id).getOrThrow()
        assertTrue(store.lastSaveImagesLimited)
        val cold = requireNotNull(SessionStore(target).load())
        assertTrue(cold.imagesLimited)
        assertEquals(tasks.map { it.id }, cold.sessions.map { it.id })
        assertEquals(tasks.map { it.taskStatus }, cold.sessions.map { it.taskStatus })
        assertEquals(tasks.map { it.conversationBlocks }, cold.sessions.map { it.conversationBlocks })
        assertTrue(cold.sessions.sumOf { task -> task.history.sumOf { msg -> msg.imageDataUrls.sumOf { it.length } } }
            <= SessionCodec.MAX_PERSISTED_IMAGE_CHARS)
        assertTrue(cold.sessions.all { it.history.last().imageCount == 2 })
        val shards = File(tmp.root, "sessions.txt.tasks").listFiles().orEmpty().filter { it.extension == "task" }
        println("SessionStore cold corpus: ${shards.sumOf { it.length() }} immutable shard bytes, ${cold.sessions.size} sessions")
    }

    @Test fun newerImagesDoNotEraseAlreadyDurableBodies() {
        val picture = "old:" + "X".repeat(SessionCodec.MAX_PERSISTED_IMAGE_CHARS / 2 + 1)
        val newPicture = "new:" + "Y".repeat(SessionCodec.MAX_PERSISTED_IMAGE_CHARS / 2 + 1)
        val original = ChatSession(id = "first", title = "original", createdAt = 1,
            conversationBlocks = emptyList(), history = listOf(ChatMessage(AgentRole.USER, "original",
                imageDataUrls = listOf(picture))))
        val first = SessionStore(target)
        first.save(listOf(original), original.id).getOrThrow()
        val owner = SessionStore(target)
        val loaded = requireNotNull(owner.load()).sessions.single()
        val next = loaded.copy(history = loaded.history + ChatMessage(AgentRole.USER, "new", imageDataUrls = listOf(newPicture)))
        val before = target.readBytes()
        assertTrue(owner.save(listOf(next), next.id).isFailure)
        assertArrayEquals(before, target.readBytes())
        assertEquals(listOf(picture), SessionStore(target).load()!!.sessions.single().history.single().imageDataUrls)
    }

    @Test fun excessiveInputOrExistingShardNeverOverwritesDurableIndex() {
        val s = ChatSession(id = "s", title = "old", createdAt = 1, conversationBlocks = emptyList())
        val first = SessionStore(target)
        first.save(listOf(s), s.id).getOrThrow()
        val before = target.readBytes()
        val long = s.copy(history = listOf(ChatMessage(AgentRole.USER, "X".repeat(4 * 1024 * 1024))))
        assertTrue(first.save(listOf(long), s.id).isFailure)
        assertArrayEquals(before, target.readBytes())
        val shard = File(tmp.root, "sessions.txt.tasks").listFiles().orEmpty().single { it.extension == "task" }
        RandomAccessFile(shard, "rw").use { it.setLength(20L * 1024 * 1024) }
        val reopened = SessionStore(target)
        assertNull(reopened.load())
        assertTrue(reopened.lastLoadExceededBudget)
        assertTrue(reopened.save(listOf(s.copy(title = "placeholder")), s.id).isFailure)
        assertArrayEquals(before, target.readBytes())
        assertEquals(20L * 1024 * 1024, shard.length())
    }
}
