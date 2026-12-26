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

    @Test
    fun `旧格式主快照健康时不读取超额或损坏的备份快照`() {
        val target = File(temp.root, "sessions.txt")
        val backup = File(temp.root, "sessions.txt.bak")
        val legacy = sessions().map { it.copy(title = "主快照旧格式") }
        val legacyBytes = SessionCodec.encode(legacy, "s1").toByteArray(Charsets.UTF_8)
        target.writeBytes(legacyBytes)
        // 超过单次恢复预算的损坏备份不应拖垮健康主快照
        backup.writeBytes(ByteArray(1_024) { 'x'.code.toByte() })

        val store = SessionStore(target, { _, _ -> }, maxRestoreBytes = legacyBytes.size.toLong() + 128L)
        val restored = store.load()

        assertNotNull("健康旧格式主快照不得因备份超额而失败", restored)
        assertEquals("主快照旧格式", restored!!.sessions.single().title)
        assertEquals(false, store.lastLoadExceededBudget)
    }

    @Test
    fun `损坏主快照回退到旧格式备份时受聚合读取预算限制`() {
        val target = File(temp.root, "sessions.txt")
        val backup = File(temp.root, "sessions.txt.bak")
        val primaryBytes = ByteArray(600) { 'x'.code.toByte() }
        val legacyBytes = SessionCodec.encode(sessions(), "s1").toByteArray(Charsets.UTF_8)
        target.writeBytes(primaryBytes)
        backup.writeBytes(legacyBytes)

        val store = SessionStore(
            file = target,
            onWrite = { _, _ -> },
            maxRestoreBytes = primaryBytes.size.toLong() + legacyBytes.size.toLong() - 1L,
        )

        assertNull("主备份总读取超过预算时必须拒绝恢复", store.load())
        assertTrue(store.lastLoadExceededBudget)
        assertTrue(store.lastLoadNeedsRecovery)
    }

    @Test
    fun `现代主索引缺分片回退到旧格式备份时共享聚合读取预算`() {
        val target = File(temp.root, "sessions.txt")
        val backup = File(temp.root, "sessions.txt.bak")
        val s1 = ChatSession(
            id = "s1",
            title = "主分片健康",
            createdAt = 1L,
            conversationBlocks = emptyList(),
            history = listOf(com.example.myapplication.agent.ChatMessage(role = "user", content = "A".repeat(400))),
        )
        val s2 = ChatSession(
            id = "s2",
            title = "主分片缺失",
            createdAt = 2L,
            conversationBlocks = emptyList(),
            history = listOf(com.example.myapplication.agent.ChatMessage(role = "user", content = "B".repeat(400))),
        )
        val writer = SessionStore(target)
        assertTrue(writer.save(listOf(s1, s2), "s1").isSuccess)
        val legacyBackupBytes = SessionCodec.encode(listOf(s1, s2), "s1").toByteArray(Charsets.UTF_8)
        backup.writeBytes(legacyBackupBytes)

        val indexLines = target.readLines(Charsets.UTF_8).drop(1).filter { it.isNotBlank() }
        val s1Entry = indexLines.first {
            String(java.util.Base64.getDecoder().decode(it.substringBefore('\t')), Charsets.UTF_8) == "s1"
        }.split('\t')
        val s2Entry = indexLines.first {
            String(java.util.Base64.getDecoder().decode(it.substringBefore('\t')), Charsets.UTF_8) == "s2"
        }.split('\t')
        val shardsDir = File(temp.root, "sessions.txt.tasks")
        val s1Shard = File(shardsDir, s1Entry[1] + ".task")
        val s2Shard = File(shardsDir, s2Entry[1] + ".task")
        assertTrue(s2Shard.delete())

        val tightBudget = target.length() + s1Shard.length() + legacyBackupBytes.size.toLong() - 1L
        val reader = SessionStore(target, { _, _ -> }, maxRestoreBytes = tightBudget)
        assertNull("主分片加旧备份总字节超预算时必须拒绝", reader.load())
        assertTrue(reader.lastLoadExceededBudget)
        assertTrue(reader.lastLoadNeedsRecovery)
    }

    @Test
    fun `旧格式内联快照重编码超过预算时拒绝加载`() {
        val target = File(temp.root, "sessions.txt")
        val many = (1..20).map { idx ->
            ChatSession(
                id = "sess-$idx",
                title = "会话$idx",
                createdAt = idx.toLong(),
                conversationBlocks = emptyList(),
                history = listOf(com.example.myapplication.agent.ChatMessage(role = "user", content = "hi-$idx")),
            )
        }
        val legacyBytes = SessionCodec.encode(many, "sess-1").toByteArray(Charsets.UTF_8)
        target.writeBytes(legacyBytes)

        // 原始文件恰好等于预算，但逐会话拆分成独立 v3 分片后头尾开销使总编码字节超预算
        val rejecting = SessionStore(target, { _, _ -> }, maxRestoreBytes = legacyBytes.size.toLong())
        assertNull(rejecting.load())
        assertTrue(rejecting.lastLoadExceededBudget)
        assertTrue(rejecting.lastLoadNeedsRecovery)

        val accepting = SessionStore(target)
        assertEquals(20, accepting.load()?.sessions?.size)
        assertEquals(false, accepting.lastLoadExceededBudget)
    }
}
