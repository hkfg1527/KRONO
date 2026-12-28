package com.example.myapplication.agent

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.example.myapplication.agent.contract.AgentMemory
import com.example.myapplication.agent.contract.MemoryFactBook.Status
import com.example.myapplication.agent.remote.ConsoleJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AgentMemoryMigrationTest {
    private val store = FakeSharedPreferences()
    private fun open() = AgentMemory(object : ContextWrapper(null) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = store
    })

    @Test
    fun upgradeKeepsStructuredIdsTimestampsAndNewlinesAndImportsMissingNotesJustOnce() {
        store.edit()
            .putString("long_term_notes", "  Use Metric! \n睡前  开飞行模式\n\n")
            .putString("memory_entries_json", """{"version":1,"entries":[
                {"id":"a","content":"use\nmetric","createdAt":123,"updatedAt":456}
            ]}""")
            .apply()
        val migrated = open().listEntries()
        assertEquals(listOf("use\nmetric", "睡前 开飞行模式"), migrated.map { it.content })
        assertEquals(listOf(0, 1), migrated.map { it.index })
        assertEquals("a", migrated.first().id)
        assertEquals(123L, migrated.first().createdAt)
        assertEquals(456L, migrated.first().updatedAt)
        assertFalse(store.contains("long_term_notes"))
        assertEquals(migrated, open().listEntries())
        assertEquals(migrated.map { it.content }, open().facts())
        assertEquals(1, Regex("use\\nmetric").findAll(open().buildSystemMemoryHeader()).count())
        assertTrue(open().deleteEntry(migrated.last().id))
        assertFalse(open().buildSystemMemoryHeader().contains("睡前"))
    }

    @Test
    fun toolAndManualWritesShareOneLimitOneDedupeRuleAndOneEditableList() {
        val memory = open()
        val manual = memory.addEntry("Prefer\nmetric", maxFacts = 2)!!
        assertEquals(Status.DUPLICATE, memory.rememberFact("prefer Metric!", 2).status)
        val added = memory.rememberFact("wear on   left", 2)
        assertEquals(Status.ADDED, added.status)
        assertEquals(2, added.count)
        assertEquals(listOf("Prefer\nmetric", "wear on left"), open().facts())
        assertEquals(Status.FULL, memory.rememberFact("third", 2).status)
        assertNull(open().addEntry("fourth", maxFacts = 2))
        assertFalse(open().updateEntry(manual.id, "Wear on LEFT."))
        val fromTool = open().listEntries().last()
        assertTrue(open().updateEntry(fromTool.id, "wear on right"))
        assertFalse(memory.buildSystemMemoryHeader().contains("wear on left"))
        assertEquals(listOf("Prefer\nmetric", "wear on right"), open().facts())
        assertNull(open().addEntry("WEAR ON RIGHT!"))
        assertFalse(store.contains("long_term_notes"))
    }

    @Test
    fun oldLibrariesOverTheNewSharedLimitCanStillBeReadAndPrunedWithoutTruncation() {
        val count = AgentPreferences.MAX_MEMORY_FACTS
        val old = (1..count).map { "旧偏好 $it" }
        store.edit()
            .putString("long_term_notes", old.joinToString("\n"))
            .putString("memory_entries_json", """{"version":1,"entries":[{"id":"keep","content":"手写偏好"}]}""")
            .apply()
        assertEquals(listOf("手写偏好") + old, open().facts())
        assertNull(open().addEntry("更多偏好"))
        assertEquals(Status.FULL, open().rememberFact("更多偏好", count).status)
        assertTrue(open().deleteEntry("keep"))
        assertEquals(old, open().facts())
        assertNull(open().addEntry("更多偏好"))
        assertTrue(open().deleteEntry(open().listEntries().last().id))
        assertEquals(Status.ADDED, open().rememberFact("更多偏好", count).status)
    }

    @Test
    fun unreadableOrNewerStorageSurvivesBothMigrationAndAttemptedWrites() {
        for (payload in listOf("{", """{"version":1,"entries":[{"id":"incomplete"}]}""",
            """{"version":3,"entries":[]}""")) {
            store.edit().putString("memory_entries_json", payload).putString("long_term_notes", "旧数据").apply()
            assertNull(open().addEntry("手写"))
            assertEquals("UNAVAILABLE", open().rememberFact("工具写入", 50).status.name)
            assertEquals(payload, store.getString("memory_entries_json", null))
            assertEquals("旧数据", store.getString("long_term_notes", null))
        }
    }

    @Test
    fun candidatesSurviveRestartAndOnlyApprovalMakesOneVisibleToTheModel() {
        val first = open().proposeCandidate("weekday cycling", "activity")
        assertNotNull("候选必须落盘", first)
        assertNull(open().proposeCandidate("Weekday Cycling!", "other"))
        assertNull(open().proposeCandidate("  ", "invalid"))
        val second = open().proposeCandidate("weekend walk", "routine")!!
        assertEquals(listOf(first, second), open().listCandidates())
        assertTrue(open().listEntries().isEmpty())
        assertEquals("", open().longTermNotes)
        assertFalse(open().buildSystemMemoryHeader().contains("weekday cycling"))
        assertTrue(open().reviewCandidate(first!!.id, approve = true))
        assertFalse(open().reviewCandidate(first.id, approve = true))
        assertEquals(first.id, open().listEntries().single().id)
        assertEquals("activity", open().listEntries().single().category)
        assertTrue(open().buildSystemMemoryHeader().contains("weekday cycling"))
        assertNull(open().proposeCandidate("Weekday Cycling!", "activity"))
        assertEquals(listOf(second.copy(index = 0)), open().listCandidates())
        assertTrue(open().reviewCandidate(second.id, approve = false))
        assertTrue(open().listCandidates().isEmpty())
        assertEquals(listOf("weekday cycling"), open().facts())
        assertFalse(open().buildSystemMemoryHeader().contains("weekend walk"))
    }

    @Test
    fun confirmationRechecksCurrentLengthAndCapacityAndKeepsPendingOnRejection() {
        val raw = """{"version":2,"entries":[{"id":"a","content":"saved"}],
            "candidates":[{"id":"b","content":"${"x".repeat(41)}","category":"habit"}]}"""
        store.edit().putString("memory_entries_json", raw).apply()
        assertFalse(open().reviewCandidate("b", approve = true, maxFacts = 1))
        assertFalse(open().reviewCandidate("b", approve = true, maxLength = 40))
        assertEquals("b", open().listCandidates().single().id)
        assertEquals(listOf("saved"), open().facts())
        assertTrue(open().reviewCandidate("b", approve = true, maxLength = 41))
        assertEquals(listOf("saved", "x".repeat(41)), open().facts())
    }

    @Test
    fun candidateDisappearsWhenItsContentIsExplicitlyRemembered() {
        store.edit().putString("memory_entries_json", """{"version":2,"entries":[],
            "candidates":[{"id":"one","content":"walk"},{"id":"two","content":"read"}]}""").apply()
        assertEquals(Status.ADDED, open().rememberFact("WALK!", 50).status)
        assertEquals(listOf("two"), open().listCandidates().map { it.id })
        assertNotNull(open().addEntry("Read"))
        assertTrue(open().listCandidates().isEmpty())
        assertEquals(listOf("WALK!", "Read"), open().facts())
    }

    @Test
    fun concurrentManualAndToolWritesSurviveAcrossInstances() {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..20).map { index ->
                pool.submit {
                    start.await()
                    if (index % 2 == 0) assertNotNull(open().addEntry("note $index"))
                    else assertEquals(Status.ADDED, open().rememberFact("note $index", 50).status)
                }
            }
            start.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals((1..20).map { "note $it" }.toSet(), open().facts().toSet())
            assertEquals((0..19).toList(), open().listEntries().map { it.index })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun writingConfirmedMemoryPreservesPendingQueueWithoutInjectingIt() {
        val raw = """{"version":2,"entries":[{"id":"a","content":"confirmed","category":"habit"}],
            "candidates":[{"id":"b","content":"pending","category":"location"}]}"""
        store.edit().putString("memory_entries_json", raw).apply()
        assertEquals(listOf("confirmed"), open().facts())
        assertFalse(open().buildSystemMemoryHeader().contains("pending"))
        assertEquals(Status.ADDED, open().rememberFact("another", 2).status)
        val saved = ConsoleJson.parseObject(store.getString("memory_entries_json", "")!!)!!
        assertEquals(1, (saved["candidates"] as List<*>).size)
        assertEquals("habit", ((saved["entries"] as List<*>).first() as Map<*, *>)["category"])
        assertEquals("location", ((saved["candidates"] as List<*>).first() as Map<*, *>)["category"])
        assertFalse(open().buildSystemMemoryHeader().contains("pending"))
        open().clearLongTermMemory()
        assertFalse(store.contains("memory_entries_json"))
    }

    @Test
    fun bloatedLegacyNotesAndStructuredEntriesAreBoundedOnDecodeAndPersisted() {
        val manyLegacy = (1..300).joinToString("\n") { "旧条目 $it" }
        store.edit().putString("long_term_notes", manyLegacy).commit()

        val loaded = open().listEntries()
        assertEquals(AgentMemory.MAX_LEGACY_ENTRIES, loaded.size)
        assertFalse("迁移后应移除膨胀的 legacy 键", store.contains("long_term_notes"))
        assertEquals(AgentMemory.MAX_LEGACY_ENTRIES, open().listEntries().size)

        // Oversized single line and oversized structured v1 payload stay strictly within total byte budget.
        val hugeLine = "长".repeat(AgentMemory.MAX_LEGACY_TOTAL_BYTES)
        val entriesJson = (0 until 80).joinToString(",") { i ->
            """{"id":"e$i","content":"${"汉".repeat(400)}-$i"}"""
        }
        store.edit()
            .putString("memory_entries_json", """{"version":1,"entries":[{"id":"huge","content":"$hugeLine"},$entriesJson]}""")
            .commit()

        val bounded = open().listEntries()
        val totalUtf8Bytes = bounded.sumOf { it.content.toByteArray(Charsets.UTF_8).size }
        assertTrue("解码结果必须非空（跳过单条超限保留后续小条）", bounded.isNotEmpty())
        assertTrue("解码条数不得超过 MAX_LEGACY_ENTRIES", bounded.size <= AgentMemory.MAX_LEGACY_ENTRIES)
        assertTrue("解码总字节不得超过 MAX_LEGACY_TOTAL_BYTES: $totalUtf8Bytes", totalUtf8Bytes <= AgentMemory.MAX_LEGACY_TOTAL_BYTES)
        assertFalse("巨型单条必须被丢弃", bounded.any { it.id == "huge" })
        // Persisted payload is now bounded too, so subsequent reads do not re-parse bloat.
        assertEquals(bounded, open().listEntries())
    }
}
