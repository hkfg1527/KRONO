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

class ReadingClippingsStoreTest {

    @get:Rule val temp = TemporaryFolder()

    private fun newStore(
        file: File = File(temp.root, "clippings.store"),
        clock: AtomicLong = AtomicLong(1_000L),
        maxEntries: Int = ReadingClippingsStore.MAX_ENTRIES,
        maxTotalBytes: Int = ReadingClippingsStore.MAX_TOTAL_BYTES
    ): ReadingClippingsStore {
        val seq = AtomicInteger(0)
        return ReadingClippingsStore(
            file = file,
            clock = { clock.get() },
            idGenerator = { "clip-${seq.incrementAndGet()}" },
            maxEntries = maxEntries,
            maxTotalBytes = maxTotalBytes
        )
    }

    @Test
    fun saveDeduplicatesByCanonicalUrlAndPersistsAcrossReopen() {
        val file = File(temp.root, "clippings.store")
        val clock = AtomicLong(1_000L)
        val store = newStore(file, clock)

        val first = store.save(
            url = "https://EXAMPLE.COM:443/article?utm_source=rss&b=2&a=1#intro",
            title = "Initial Title",
            excerpt = "First excerpt",
            tags = listOf("Wear", " kotlin ", "WEAR")
        )
        assertEquals("https://example.com/article?a=1&b=2", first.canonicalUrl)
        assertEquals("Initial Title", first.title)
        assertEquals(listOf("wear", "kotlin"), first.tags)
        assertEquals(1_000L, first.savedAtMs)
        assertEquals(1_000L, first.lastOpenedAtMs)

        clock.set(2_000L)
        val updated = store.save(
            url = "https://example.com/article?a=1&b=2&fbclid=xyz#footer",
            title = "   ",
            excerpt = "Updated excerpt",
            tags = listOf("android", "wear")
        )
        assertEquals(first.id, updated.id)
        assertEquals("Initial Title", updated.title)
        assertEquals("Updated excerpt", updated.excerpt)
        assertEquals(listOf("android", "wear"), updated.tags)
        assertEquals(1_000L, updated.savedAtMs)
        assertEquals(2_000L, updated.lastOpenedAtMs)

        val reopened = newStore(file, clock)
        val loaded = reopened.list()
        assertEquals(1, loaded.size)
        assertEquals(updated, loaded.single())
    }

    @Test
    fun scrubsObviousSecretsBeforeTruncationAndDiskWrite() {
        val file = File(temp.root, "clippings.store")
        val store = newStore(file)

        val rawSecretTitle = "Header Authorization: Bearer eyJhbGci.secretToken123 and sk-proj-abcDEF123456789"
        val rawSecretExcerpt = "Use api_key=MY_SUPER_SECRET_999 or \"api_key\": \"json_secret_888\", " +
            "client_secret=cli_sec_777 and sk-ant-api03-abcdef123456. " +
            "password=hunter2 passwd=legacy-pass-44 pwd=private-dir-7. " +
            "password=\"two words here\" passwd: 'legacy token with spaces' pwd=\"private folder name\". " +
            "Keep task-123456 and disk-usage intact."
        val saved = store.save(
            url = "https://example.com/docs?api_key=url_secret_555&topic=auth",
            title = rawSecretTitle,
            excerpt = rawSecretExcerpt,
            tags = listOf("sk-1234567890", "docs")
        )

        val diskText = file.readText(Charsets.UTF_8)
        for (secret in listOf(
            "eyJhbGci.secretToken123",
            "sk-proj-abcDEF123456789",
            "MY_SUPER_SECRET_999",
            "json_secret_888",
            "cli_sec_777",
            "sk-ant-api03-abcdef123456",
            "hunter2",
            "legacy-pass-44",
            "private-dir-7",
            "two words here",
            "legacy token with spaces",
            "private folder name",
            "url_secret_555",
            "sk-1234567890"
        )) {
            assertFalse("Secret leaked to memory model: $secret", saved.toString().contains(secret))
            assertFalse("Secret leaked to disk: $secret", diskText.contains(secret))
        }
        assertTrue(saved.title.contains("Bearer [REDACTED]"))
        assertTrue(saved.excerpt.contains("api_key=[REDACTED]"))
        assertTrue(saved.excerpt.contains("password=[REDACTED]"))
        assertTrue(saved.excerpt.contains("passwd=[REDACTED]"))
        assertTrue(saved.excerpt.contains("pwd=[REDACTED]"))
        assertTrue(saved.excerpt.contains("password=\"[REDACTED]\""))
        assertTrue(saved.excerpt.contains("passwd: '[REDACTED]'"))
        assertTrue(saved.excerpt.contains("pwd=\"[REDACTED]\""))
        assertTrue(saved.excerpt.contains("task-123456"))
        assertTrue(saved.excerpt.contains("disk-usage"))
        assertTrue(saved.canonicalUrl.contains("api_key=[REDACTED]"))
        assertTrue(saved.tags.contains("[REDACTED]"))
        assertTrue(saved.tags.contains("docs"))

        // Idempotency: scrubbing already redacted output must not corrupt it.
        assertEquals(saved.excerpt, ReadingClippingsStore.scrubSecrets(saved.excerpt))

        // Scrubbing runs before truncation even when secret straddles the boundary.
        val padding = "x".repeat(ReadingClippingsStore.MAX_EXCERPT_CHARS - 7) + " "
        val boundarySaved = store.save(
            url = "https://example.com/boundary",
            title = "t".repeat(ReadingClippingsStore.MAX_TITLE_CHARS + 50),
            excerpt = padding + "sk-SECRETBOUNDARY999",
            tags = (1..12).map { "tag-$it-" + "z".repeat(40) }
        )
        assertEquals(ReadingClippingsStore.MAX_TITLE_CHARS, boundarySaved.title.length)
        assertTrue(boundarySaved.excerpt.length <= ReadingClippingsStore.MAX_EXCERPT_CHARS)
        assertFalse(boundarySaved.excerpt.contains("SECRETBOUNDARY"))
        assertEquals(ReadingClippingsStore.MAX_TAGS, boundarySaved.tags.size)
        assertTrue(boundarySaved.tags.all { it.length <= ReadingClippingsStore.MAX_TAG_CHARS })
    }

    @Test
    fun searchListRemoveAndClearBehaveAccurately() {
        val clock = AtomicLong(100L)
        val store = newStore(clock = clock)

        val a = store.save("https://example.com/a", "Wear Compose", "Guide to Material 3", listOf("wear", "ui"))
        clock.set(200L)
        val b = store.save("https://example.com/b", "Coroutines", "Structured concurrency", listOf("kotlin"))
        clock.set(300L)
        val c = store.save("https://example.com/c", "Wear Tiles", "Tile layout tips", listOf("wear", "tiles"))

        assertEquals(listOf(c.id, b.id, a.id), store.list().map { it.id })
        assertEquals(listOf(c.id, b.id), store.list(limit = 2).map { it.id })
        assertEquals(emptyList<ReadingClipping>(), store.list(limit = 0))

        assertEquals(listOf(c.id, a.id), store.search(tag = "WEAR").map { it.id })
        assertEquals(listOf(b.id), store.search(query = "CONCURRENCY").map { it.id })
        assertEquals(listOf(a.id), store.search(query = "material", tag = "wear").map { it.id })
        assertEquals(emptyList<ReadingClipping>(), store.search(query = "material", tag = "kotlin"))

        assertTrue(store.remove(b.id))
        assertFalse(store.remove(b.id))
        assertNull(store.get(b.id))
        assertEquals(2, store.list().size)

        store.clear()
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun enforcesMaxEntriesAndMaxTotalBytesViaLruEviction() {
        val file = File(temp.root, "lru.store")
        val clock = AtomicLong(1L)
        val store = newStore(file, clock)

        val savedIds = mutableListOf<String>()
        for (i in 1..ReadingClippingsStore.MAX_ENTRIES) {
            clock.set(i.toLong())
            savedIds += store.save("https://example.com/item/$i", "Title $i", "Body $i").id
        }
        assertEquals(ReadingClippingsStore.MAX_ENTRIES, store.list().size)

        // Touch item 1 so item 2 becomes the least-recently-used entry.
        clock.set(500L)
        val touched = store.get(savedIds.first())
        assertNotNull(touched)
        assertEquals(500L, touched!!.lastOpenedAtMs)

        // Adding item 65 must evict item 2, keeping item 1.
        clock.set(501L)
        val added = store.save("https://example.com/item/65", "Title 65", "Body 65")
        val remainingIds = store.list(limit = ReadingClippingsStore.MAX_ENTRIES + 10).map { it.id }.toSet()
        assertEquals(ReadingClippingsStore.MAX_ENTRIES, remainingIds.size)
        assertTrue(savedIds[0] in remainingIds)
        assertFalse(savedIds[1] in remainingIds)
        assertTrue(added.id in remainingIds)

        // Byte-budget eviction: small store evicts oldest entries until encoded bytes fit.
        val tinyFile = File(temp.root, "tiny.store")
        val tinyClock = AtomicLong(10L)
        val tinyStore = newStore(tinyFile, tinyClock, maxEntries = 64, maxTotalBytes = 1024)
        val bigBody = "a".repeat(260)
        val c1 = tinyStore.save("https://example.com/1", "One", bigBody)
        tinyClock.set(20L)
        val c2 = tinyStore.save("https://example.com/2", "Two", bigBody)
        tinyClock.set(30L)
        val c3 = tinyStore.save("https://example.com/3", "Three", bigBody)
        assertTrue("File exceeded budget: ${tinyFile.length()}", tinyFile.length() <= 1024L)
        val keptIds = tinyStore.list().map { it.id }.toSet()
        assertFalse(c1.id in keptIds)
        assertTrue(c3.id in keptIds)
        assertTrue(keptIds.size <= 2 && (c2.id in keptIds || keptIds.size == 1))
    }

    @Test
    fun detectsChecksumTamperingAndLeavesNoLeftoverTempFiles() {
        val file = File(temp.root, "checked.store")
        val store = newStore(file)
        store.save("https://example.com/safe", "Safe", "Integrity checked")

        val leftovers = temp.root.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("Unexpected temp files: $leftovers", leftovers.isEmpty())

        val original = file.readText(Charsets.UTF_8)
        file.writeText(original.replace("Integrity checked", "Tampered  content"), Charsets.UTF_8)
        val reopened = newStore(file)
        val err = runCatching { reopened.list() }.exceptionOrNull()
        assertTrue("Expected corruption failure, got $err", err is IllegalStateException)
    }

    @Test
    fun rejectsInvalidUrlsAndTreatsEmptyFileAsEmptyStore() {
        val emptyFile = temp.newFile("empty.store")
        val store = newStore(emptyFile)
        assertTrue(store.list().isEmpty())
        assertTrue(runCatching { store.save("ftp://example.com/x", "t", "e") }.isFailure)
        assertTrue(runCatching { store.save("   ", "t", "e") }.isFailure)
    }
}
