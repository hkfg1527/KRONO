package com.example.myapplication.agent.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SearchHistoryStoreTest {

    @get:Rule val temp = TemporaryFolder()

    private fun newStore(
        file: File = File(temp.root, "history.store"),
        initialOptOut: Boolean = false,
        clock: AtomicLong = AtomicLong(1_000L),
        maxEntries: Int = SearchHistoryStore.MAX_ENTRIES
    ): SearchHistoryStore {
        val seq = AtomicInteger(0)
        return SearchHistoryStore(
            file = file,
            initialOptOut = initialOptOut,
            clock = { clock.get() },
            idGenerator = { "hist-${seq.incrementAndGet()}" },
            maxEntries = maxEntries
        )
    }

    @Test
    fun deduplicatesNormalizedQueriesIncrementsHitCountAndPersists() {
        val file = File(temp.root, "history.store")
        val clock = AtomicLong(100L)
        val store = newStore(file, clock = clock)

        val first = store.record("  Wear   OS   Compose ")
        assertNotNull(first)
        assertEquals("Wear OS Compose", first!!.query)
        assertEquals("wear os compose", first.normalizedQuery)
        assertEquals(1, first.hitCount)
        assertEquals(100L, first.createdAtMs)
        assertEquals(100L, first.lastUsedAtMs)

        clock.set(250L)
        val second = store.record("wear os compose")
        assertNotNull(second)
        assertEquals(first.id, second!!.id)
        assertEquals("wear os compose", second.query)
        assertEquals(2, second.hitCount)
        assertEquals(100L, second.createdAtMs)
        assertEquals(250L, second.lastUsedAtMs)

        assertNull(store.record("   "))

        val reopened = newStore(file, clock = clock)
        assertEquals(listOf(second), reopened.list())
    }

    @Test
    fun optOutIsNoOpWithoutWritingDiskAndPersistsToggleAcrossReopen() {
        val file = File(temp.root, "optout.store")
        val store = newStore(file, initialOptOut = true)

        assertTrue(store.isOptedOut())
        assertNull(store.record("private search"))
        assertFalse("record() while opted out must not create file", file.exists())

        // Opt back in, record one query, then opt out and verify no write on record.
        store.setOptOut(false)
        assertFalse(store.isOptedOut())
        val saved = store.record("allowed query")
        assertNotNull(saved)
        assertTrue(file.exists())

        store.setOptOut(true)
        val bytesBefore = file.readBytes()
        assertNull(store.record("must not persist"))
        assertTrue("record() while opted out must not alter file bytes", bytesBefore.contentEquals(file.readBytes()))

        val reopened = newStore(file, initialOptOut = false)
        assertTrue("Persisted optOut=true must survive reopen", reopened.isOptedOut())
        assertNull(reopened.record("still blocked"))
        assertEquals(listOf(saved), reopened.list())
    }

    @Test
    fun pinsProtectEntriesFromLruEvictionAndCapHoldsWhenAllPinned() {
        val clock = AtomicLong(1L)
        val store = newStore(clock = clock)

        val entries = (1..SearchHistoryStore.MAX_ENTRIES).map { i ->
            clock.set(i.toLong())
            store.record("query $i")!!
        }
        assertEquals(SearchHistoryStore.MAX_ENTRIES, store.list().size)

        // Pin the oldest entry (query 1).
        val pinned = store.pin(entries[0].id, true)
        assertNotNull(pinned)
        assertTrue(pinned!!.pinned)

        // Recording query 51 must evict query 2 (oldest unpinned), never query 1.
        clock.set(100L)
        val added = store.record("query 51")!!
        val ids = store.list().map { it.id }.toSet()
        assertEquals(SearchHistoryStore.MAX_ENTRIES, ids.size)
        assertTrue(entries[0].id in ids)
        assertFalse(entries[1].id in ids)
        assertTrue(added.id in ids)

        // Pinned entries appear first in list()
        assertEquals(entries[0].id, store.list().first().id)

        // When all slots are pinned, new non-duplicate entries cannot evict pinned entries.
        val allPinnedStore = newStore(file = File(temp.root, "all_pinned.store"), clock = clock, maxEntries = 2)
        val p1 = allPinnedStore.record("alpha")!!
        val p2 = allPinnedStore.record("beta")!!
        allPinnedStore.pin(p1.id, true)
        allPinnedStore.pin(p2.id, true)
        assertNull(allPinnedStore.record("gamma"))
        assertEquals(setOf(p1.id, p2.id), allPinnedStore.list().map { it.id }.toSet())
        // Re-recording an existing pinned query still increments hitCount.
        clock.set(200L)
        val bumped = allPinnedStore.record("alpha")
        assertNotNull(bumped)
        assertEquals(2, bumped!!.hitCount)
    }

    @Test
    fun filterRemoveAndClearKeepPinnedWorkAndLeaveNoTempFiles() {
        val file = File(temp.root, "ops.store")
        val clock = AtomicLong(10L)
        val store = newStore(file, clock = clock)

        val a = store.record("wear watch battery")!!
        clock.set(20L)
        val b = store.record("compose animation")!!
        clock.set(30L)
        val c = store.record("wear tiles")!!
        store.pin(a.id, true)

        assertEquals(listOf(a.id, c.id), store.list(queryFilter = "WEAR").map { it.id })
        assertEquals(listOf(b.id), store.list(queryFilter = "animation").map { it.id })

        assertTrue(store.remove(b.id))
        assertFalse(store.remove(b.id))

        store.clear(keepPinned = true)
        assertEquals(listOf(a.id), store.list().map { it.id })

        store.clear(keepPinned = false)
        assertTrue(store.list().isEmpty())

        val leftovers = temp.root.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("Unexpected temp files: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun scrubsSecretsAndDetectsCorruptedFile() {
        val file = File(temp.root, "secret_hist.store")
        val store = newStore(file)
        val entry = store.record(
            "debug Bearer tok_abc123 sk-proj-999999999 api_key=hidden_val " +
                "password=hunter2 passwd=legacy-pass-44 pwd=private-dir-7 " +
                "password=\"two words here\""
        )!!
        val disk = file.readText(Charsets.UTF_8)
        for (secret in listOf(
            "tok_abc123",
            "sk-proj-999999999",
            "hidden_val",
            "hunter2",
            "legacy-pass-44",
            "private-dir-7",
            "two words here"
        )) {
            assertFalse("Secret leaked to search history model: $secret", entry.query.contains(secret))
            assertFalse("Secret leaked to search history disk: $secret", disk.contains(secret))
        }
        assertTrue(entry.query.contains("Bearer [REDACTED]"))
        assertTrue(entry.query.contains("password=[REDACTED]"))
        assertTrue(entry.query.contains("passwd=[REDACTED]"))
        assertTrue(entry.query.contains("pwd=[REDACTED]"))
        assertTrue(entry.query.contains("password=\"[REDACTED]\""))

        file.writeText(disk.replace("debug", "tampr"), Charsets.UTF_8)
        val reopened = newStore(file)
        assertTrue(runCatching { reopened.list() }.exceptionOrNull() is IllegalStateException)
    }
}
