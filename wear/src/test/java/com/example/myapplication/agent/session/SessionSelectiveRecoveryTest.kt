package com.example.myapplication.agent.session

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.contract.ConversationBlock
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionSelectiveRecoveryTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = File(folder.root, "sessions.txt")
    private val bak get() = File(folder.root, "sessions.txt.bak")
    private val shards get() = File(folder.root, "sessions.txt.tasks").apply { mkdirs() }

    private fun task(id: String, text: String = id) = ChatSession(
        id, "恢复 $id", 71, listOf(ConversationBlock.Text("timeline-$id", "原样")), listOf(ChatMessage(AgentRole.USER, text))
    )

    private fun key(id: String) = Base64.getEncoder().encodeToString(id.toByteArray())
    private fun shard(task: ChatSession): String {
        val payload = SessionCodec.encode(listOf(task), task.id).toByteArray()
        val name = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(payload))
        File(shards, "$name.task").writeBytes(payload)
        return name
    }

    private fun index(out: File, active: String, rows: Map<String, String>) {
        out.bufferedWriter().use { writer ->
            writer.appendLine("task-index-v1\t${key(active)}\t${rows.size}")
            rows.forEach { (id, ref) -> writer.appendLine("${key(id)}\t$ref\t0") }
        }
    }

    @Test fun overSixteenMiBIsPagedWhileResumingWritesPreservesOffscreenAndDamagedRefs() {
        val large = "L".repeat(2_450_000)
        val refs = (0 until 6).associate { n -> "task-$n" to shard(task("task-$n", large)) }.toMutableMap()
        refs["oversized"] = shard(task("oversized"))
        val oversized = File(shards, refs.getValue("oversized") + ".task")
        RandomAccessFile(oversized, "rw").use { it.setLength(4L * 1024 * 1024 + 1) }
        refs["damaged"] = shard(task("damaged"))
        File(shards, refs.getValue("damaged") + ".task").writeText("partial")
        index(file, "task-5", refs)
        index(bak, "task-0", refs.filterKeys { it == "task-0" })
        val oldIndex = file.readBytes()
        val oldBackup = bak.readBytes()
        val fromStart = SessionStore(file)
        assertNull(fromStart.load())
        assertTrue(fromStart.lastLoadNeedsRecovery)
        assertEquals(SessionRecoveryHead("task-5", inlineOnly = false), fromStart.recoveryHead())
        val one = fromStart.recoveryPage(0, 8)
        val next = requireNotNull(one.nextOffset)
        assertTrue(next in 1..5)
        assertEquals("task-5", one.activeSessionId)
        assertEquals(RecoveryAvailability.AVAILABLE, one.entries.first().availability)
        val two = fromStart.recoveryPage(next, 8)
        assertNull(two.nextOffset)
        assertEquals((0 until 6).map { "task-$it" } + listOf("oversized", "damaged"),
            (one.entries + two.entries).map { it.id })
        assertEquals(RecoveryAvailability.TOO_LARGE, two.entries.first { it.id == "oversized" }.availability)
        assertEquals(RecoveryAvailability.DAMAGED, two.entries.first { it.id == "damaged" }.availability)
        assertNull(fromStart.loadRecovered("oversized"))
        assertNull(fromStart.loadRecovered("damaged"))
        assertArrayEquals(oldIndex, file.readBytes())
        assertArrayEquals(oldBackup, bak.readBytes())
        assertEquals(large, fromStart.loadRecovered("task-5")!!.history.single().content)
        val touched = requireNotNull(fromStart.loadRecovered("task-0"))
        assertTrue(fromStart.saveRecovered(listOf(touched.copy(title = "恢复后保存"), task("new")), "task-5").isSuccess)
        val restarted = SessionStore(file)
        assertEquals("恢复后保存", restarted.loadRecovered("task-0")!!.title)
        assertEquals(large, restarted.loadRecovered("task-5")!!.history.single().content)
        assertEquals("task-5", restarted.recoveryPage(5, 3).activeSessionId)
        assertArrayEquals(oldBackup, bak.readBytes())
        assertArrayEquals(oldIndex, File(folder.root, "sessions.txt.recovery-original").readBytes())
        assertTrue(refs.values.all { File(shards, "$it.task").exists() })
    }

    @Test fun backupFallbackIsReadOnlyUntilEditedAndReadFailureDoesNotRepairFiles() {
        val main = shard(task("a", "new"))
        val backup = shard(task("a", "previous"))
        index(file, "a", linkedMapOf("a" to main))
        index(bak, "a", linkedMapOf("a" to backup))
        File(shards, "$main.task").writeText("interrupted")
        val originalIndex = file.readBytes()
        val originalBackup = bak.readBytes()
        val owner = SessionStore(file)
        assertNotNull(owner.load())
        assertTrue(owner.lastLoadNeedsRecovery)
        assertArrayEquals(originalIndex, file.readBytes())
        val page = owner.recoveryPage(0, 16)
        assertEquals(RecoveryAvailability.BACKUP, page.entries.single().availability)
        assertEquals(RecoveryAvailability.DAMAGED, page.entries.single().primaryIssue)
        val prior = owner.loadRecovered("a")!!
        assertEquals("previous", prior.history.single().content)
        assertTrue(owner.saveRecovered(listOf(prior), "a").isSuccess)
        assertArrayEquals(originalIndex, file.readBytes())
        assertArrayEquals(originalBackup, bak.readBytes())
        file.writeText("invalid primary")
        val readOnly = SessionStore(file)
        assertTrue(readOnly.recoveryPage(0, 16).inlineOnly)
        assertEquals(SessionRecoveryHead("a", inlineOnly = true), readOnly.recoveryHead())
        assertEquals("previous", readOnly.loadRecovered("a")!!.history.single().content)
        assertTrue(readOnly.saveRecovered(listOf(prior.copy(title = "no")), "a").isFailure)
        assertEquals("invalid primary", file.readText())
        assertArrayEquals(originalBackup, bak.readBytes())
    }

    @Test fun largeLegacyCanOpenATailRecordWithoutRewritingOrAllocatingWholeFile() {
        val longBody = key("L".repeat(2_500_000))
        file.bufferedWriter().use { writer ->
            writer.appendLine("v2")
            for (n in 0..5) {
                writer.appendLine("S\tlegacy-$n\t123\t${key("旧会话 $n")}")
                writer.appendLine("H\tuser\t$longBody")
            }
            writer.appendLine("A\tlegacy-5")
        }
        val owner = SessionStore(file)
        assertNull(owner.load())
        assertTrue(file.length() > 16L * 1024 * 1024)
        val last = owner.recoveryPage(5, 4)
        assertTrue(last.inlineOnly)
        assertEquals("legacy-5", last.activeSessionId)
        assertEquals("旧会话 5", last.entries.single().title)
        assertEquals(2_500_000, owner.loadRecovered("legacy-5")!!.history.single().content!!.length)
        val before = file.length()
        assertTrue(owner.saveRecovered(listOf(task("new")), "new").isFailure)
        assertEquals(before, file.length())
        assertFalse(bak.exists())
    }

    @Test fun boundedLegacyMigrationKeepsExactOriginalAlongsideNewShards() {
        val legacy = "v2\nS\told\t123\t${key("旧会话")}\nH\tuser\t${key("保持原样")}\nA\told\n"
        file.writeText(legacy)
        val store = SessionStore(file)
        val restored = store.load()!!
        assertFalse(store.lastLoadNeedsRecovery)
        assertEquals("保持原样", restored.sessions.single().history.single().content)
        store.save(restored.sessions + task("new"), "old").getOrThrow()
        assertEquals(legacy, File(folder.root, "sessions.txt.legacy-original").readText())
        val reopened = SessionStore(file).load()!!
        assertEquals(listOf("old", "new"), reopened.sessions.map { it.id })
        assertEquals(restored.sessions.single(), reopened.sessions.first())
    }

    @Test fun explicitRemovalDoesNotReturnThroughBackupOrUnopenedSelectionOnlyWrite() {
        val refs = listOf("a", "b", "c").associateWith { shard(task(it)) }
        index(file, "a", refs)
        index(bak, "b", refs)
        val originalBackup = bak.readBytes()
        val store = SessionStore(file)
        // Switching active selection alone does not delete anything, even before opening bodies.
        store.saveRecovered(emptyList(), "c").getOrThrow()
        assertEquals(listOf("a", "b", "c"), SessionStore(file).recoveryPage(0, 10).entries.map { it.id })
        store.saveRecovered(emptyList(), "c", setOf("b")).getOrThrow()
        assertEquals(listOf("a", "c"), SessionStore(file).recoveryPage(0, 10).entries.map { it.id })
        assertArrayEquals(originalBackup, bak.readBytes())
        file.writeText("interrupted primary")
        val rebooted = SessionStore(file)
        assertTrue(rebooted.recoveryPage(0, 10).inlineOnly)
        assertNull(rebooted.loadRecovered("b"))
        assertEquals(listOf("a", "c"), rebooted.recoveryPage(0, 10).entries.map { it.id })
    }

    @Test fun interruptedTemporaryIndexAndStaleWriterLeaveCommittedIndexUntouched() {
        val original = shard(task("a", "hello"))
        index(file, "a", linkedMapOf("a" to original))
        val stale = SessionStore(file)
        val read = stale.loadRecovered("a")!!
        File(folder.root, "sessions.txt.tmp").writeText("partial pointer")
        val restarted = SessionStore(file)
        assertEquals("hello", restarted.loadRecovered("a")!!.history.single().content)
        val changed = restarted.loadRecovered("a")!!.copy(title = "new owner")
        restarted.saveRecovered(listOf(changed), "a").getOrThrow()
        assertTrue(stale.saveRecovered(listOf(read.copy(title = "stale")), "a").isFailure)
        assertEquals("new owner", SessionStore(file).loadRecovered("a")!!.title)
        assertTrue(File(shards, "$original.task").isFile)
    }

    @Test fun mixedCatalogAcrossThreePagesKeepsUnrelatedSourcesByteExact() {
        val ids = listOf("healthy", "missing", "backup", "oversized", "damaged", "last")
        val refs = ids.associateWith { shard(task(it)) }
        File(shards, "${refs.getValue("missing")}.task").delete()
        File(shards, "${refs.getValue("backup")}.task").writeText("broken primary")
        File(shards, "${refs.getValue("damaged")}.task").writeText("broken without backup")
        RandomAccessFile(File(shards, "${refs.getValue("oversized")}.task"), "rw")
            .use { it.setLength(4L * 1024 * 1024 + 1) }
        index(file, "last", refs)
        index(bak, "backup", mapOf("backup" to shard(task("backup", "fallback"))))
        fun digest(path: File) = path.inputStream().use { stream ->
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
            hash.digest().toList()
        }
        val sourceHashes = (shards.listFiles().orEmpty().toList() + bak).associateWith(::digest)
        val owner = SessionStore(file)
        val pages = listOf(0, 2, 4).map { owner.recoveryPage(it, 2) }
        assertEquals(listOf(2, 4, null), pages.map { it.nextOffset })
        assertEquals(ids, pages.flatMap { it.entries.map(SessionRecoveryEntry::id) })
        assertEquals(listOf(
            RecoveryAvailability.AVAILABLE, RecoveryAvailability.DAMAGED,
            RecoveryAvailability.BACKUP, RecoveryAvailability.TOO_LARGE,
            RecoveryAvailability.DAMAGED, RecoveryAvailability.AVAILABLE,
        ), pages.flatMap { it.entries.map(SessionRecoveryEntry::availability) })
        assertEquals("fallback", owner.loadRecovered("backup")!!.history.single().content)
        assertNull(owner.loadRecovered("missing"))
        assertNull(owner.loadRecovered("damaged"))
        val changed = requireNotNull(owner.loadRecovered("healthy")).copy(title = "Only this row changes")
        owner.saveRecovered(listOf(changed), "last").getOrThrow()
        val restarted = SessionStore(file)
        assertEquals(changed, restarted.loadRecovered("healthy"))
        assertEquals("last", restarted.recoveryHead().activeSessionId)
        assertEquals(sourceHashes, sourceHashes.keys.associateWith(::digest))
        assertFalse(File(shards, "${refs.getValue("missing")}.task").exists())
    }

    @Test fun callerWithoutLoadCannotReplaceUnreadablePrimaryWithBackupBasedWrites() {
        val hash = shard(task("a"))
        index(bak, "a", mapOf("a" to hash))
        file.writeText("broken primary")
        val previous = bak.readBytes()
        assertTrue(SessionStore(file).save(listOf(task("new")), "new").isFailure)
        assertEquals("broken primary", file.readText())
        assertArrayEquals(previous, bak.readBytes())
    }

    @Test fun titleSearchDoesNotMaterializeTranscriptEvenInOversizedShard() {
        val a = task("a", "private text not to search").copy(title = "观星桥")
        val b = task("b").copy(title = "竹径")
        val refs = mapOf(a.id to shard(a), b.id to shard(b))
        index(file, a.id, refs)
        RandomAccessFile(File(shards, "${refs.getValue(a.id)}.task"), "rw")
            .use { it.setLength(5L * 1024 * 1024) }
        val store = SessionStore(file)
        val matching = store.recoveryTitleSearch("星桥", 0, 2)
        assertEquals(listOf("a"), matching.entries.map { it.id })
        assertEquals(RecoveryAvailability.TOO_LARGE, matching.entries.single().availability)
        assertNull(store.loadRecovered("a"))
        assertTrue(store.recoveryTitleSearch("private text", 0, 2).entries.isEmpty())
        assertEquals("b", store.recoveryTitleSearch("竹", 0, 2).entries.single().id)
    }
}
