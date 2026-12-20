package com.example.myapplication.agent.session

import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.contract.ConversationBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 落盘契约：**写成功与写失败都必须对调用方可观测**。
 *
 * 空 catch 的代价不是"缺一条日志"，而是会话静默丢失：调用方以为合并写落盘了，
 * 下一次启动却只读到更早的快照。所以这里钉死两件事 ——
 * 成功时 [SessionStore.save] 报告成功且能被 [SessionStore.load] 读回；
 * 失败时报告失败（带原因）且不留下半个文件。
 */
class SessionStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun sessions() = listOf(
        ChatSession(
            id = "s1",
            title = "写盘契约",
            createdAt = 1_700_000_000_000L,
            conversationBlocks = listOf(
                ConversationBlock.Text(id = "b1", content = "你好", isUser = true)
            ),
            history = listOf(ChatMessage(role = "user", content = "你好"))
        )
    )

    @Test
    fun `写成功时报告成功且能原样读回`() {
        val store = SessionStore(File(temp.root, "sessions.txt"))

        val result = store.save(sessions(), "s1")

        assertTrue("写成功必须报告成功，实际 $result", result.isSuccess)
        val restored = store.load()
        assertNotNull("写成功的快照必须能被读回", restored)
        val snapshot = restored!!
        assertEquals("s1", snapshot.activeSessionId)
        assertEquals(1, snapshot.sessions.size)
        assertEquals("写盘契约", snapshot.sessions[0].title)
        assertEquals("你好", snapshot.sessions[0].history[0].content)
    }

    @Test
    fun `写盘先落临时文件再原子替换，成功之后不留半成品`() {
        // writeText 直接截断目标文件：写到一半被杀进程，主快照就是半截 JSON —— 全部会话消失。
        // 正确顺序是"写临时文件 → fsync → rename 换位"，任何时刻磁盘上都有一份完整快照。
        val target = File(temp.root, "sessions.txt")
        val store = SessionStore(target)

        assertTrue(store.save(sessions(), "s1").isSuccess)

        val leftovers = temp.root.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertEquals("成功之后不得留下临时文件：$leftovers", emptyList<File>(), leftovers)
        assertEquals("主快照必须是完整编码（不是半截）", "s1", store.load()?.activeSessionId)
    }

    @Test
    fun `主快照损坏时回退到上一份备份而不是当成没有会话`() {
        // 掉电/杀进程最坏的结果是主文件坏掉。此时如果 load 直接返回 null，
        // 用户看到的是"空对话"——所有历史一次性蒸发，且没有任何提示。
        val target = File(temp.root, "sessions.txt")
        val store = SessionStore(target)
        val first = sessions()
        val second = first.map { it.copy(title = "第二次", history = emptyList()) }
        assertTrue(store.save(first, "s1").isSuccess)
        assertTrue(store.save(second, "s1").isSuccess)

        target.writeText("{ 这不是合法快照")

        val restored = store.load()
        assertNotNull("主快照损坏时必须回退到上一份好快照", restored)
        assertEquals("回退读到的应是上一份内容", "写盘契约", restored!!.sessions[0].title)
    }

    @Test
    fun `写失败时调用方能拿到失败及其原因而不是静默丢掉`() {
        // 把父路径先占成一个普通文件：mkdirs 与 writeText 必然失败。
        // 这条构造不依赖权限模型（既不靠 chmod 也不靠 root），在各平台都成立。
        val notADirectory = File(temp.root, "blocked")
        notADirectory.writeText("占位")
        assertTrue("构造前置条件失败：父路径必须是个文件", notADirectory.isFile)

        val store = SessionStore(File(notADirectory, "sessions.txt"))

        val result = store.save(sessions(), "s1")

        assertTrue("写失败必须返回失败，实际 $result", result.isFailure)
        assertNotNull(
            "失败必须带上原因，调用方才能区分'没写成'与'没有会话'",
            result.exceptionOrNull()
        )
        assertNull("写失败不许留下半个快照", store.load())
    }

    @Test
    fun `失败之后障碍消失再写一次必须成功`() {
        // 失败不许把 store 变成"坏掉的一次性对象"：挡住父路径、失败、放开、再写 —— 必须转成功
        val notADirectory = File(temp.root, "blocked")
        notADirectory.writeText("占位")
        assertTrue("构造前置条件失败：父路径必须是个文件", notADirectory.isFile)
        val target = File(notADirectory, "sessions.txt")
        val store = SessionStore(target)
        assertTrue(store.save(sessions(), "s1").isFailure)

        assertTrue("解除障碍", notADirectory.delete())

        val retry = store.save(sessions(), "s1")
        assertTrue("障碍消失后必须能写进去，实际 $retry", retry.isSuccess)
        assertEquals("s1", store.load()?.activeSessionId)
    }

    @Test fun saveIssuesDistinguishSpaceCapacityAndOtherFailures() {
        assertEquals(SessionSaveIssue.CAPACITY, sessionSaveIssue(SessionSnapshotLimitException()))
        assertEquals(SessionSaveIssue.DISK_SPACE, sessionSaveIssue(java.nio.file.FileSystemException(
            "private-path", null, "No space left on device")))
        assertEquals(SessionSaveIssue.OTHER, sessionSaveIssue(java.io.IOException("private-path")))
        assertNull(sessionSaveIssue(null))
    }
}
