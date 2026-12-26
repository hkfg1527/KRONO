package com.example.myapplication.agent.workspace

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OwnerArtifactArchiveTest {
    @get:Rule val tmp = TemporaryFolder()
    private val root get() = File(tmp.root, "archive")
    private val authorize: (() -> Unit) -> Boolean = { it(); true }

    @Test fun searchAndRemovalAreBoundToVerifiedCopies() {
        val archive = OwnerArtifactArchive(root)
        val first = archive.retain("same.txt", "苹果".toByteArray(), authorize)
        val second = archive.retain("same.txt", "Pear".toByteArray(), authorize)
        assertEquals(listOf(second), archive.items("pear"))
        assertEquals(2, archive.items("same").size)
        assertFalse(archive.remove(first.copy(id = "../invalid")))
        assertFalse(archive.remove(first.copy(bytes = 0)))
        assertTrue(archive.remove(first))
        assertFalse(archive.remove(first))
        assertEquals(listOf(second), archive.items())
    }

    @Test fun noDefaultRetentionAndExpiredCopyIsNotExportableAfterRestart() {
        var now = 400L
        val first = OwnerArtifactArchive(root) { now }
        assertTrue(first.items().isEmpty())
        assertFalse(root.exists())
        val file = first.retain("readme.txt", "园林🌱".toByteArray(), authorize)
        val second = OwnerArtifactArchive(root) { now }
        assertEquals(listOf(file), second.items())
        assertEquals("园林🌱", second.open(file.id)?.use { it.data.decodeToString() })
        now += 7 * 24 * 60 * 60 * 1000L
        assertNull(second.open(file.id))
        assertEquals(1, second.clearExpired())
        assertTrue(second.items().isEmpty())
    }

    @Test fun rejectsUnknownTypesOversizeAndRevocationBeforePublication() {
        val store = OwnerArtifactArchive(root)
        val text = "synthetic".toByteArray()
        assertTrue(runCatching { store.retain("fixture.exe", text, authorize) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { store.retain("fixture.txt", ByteArray(256 * 1024 + 1), authorize) }
            .exceptionOrNull() is IOException)
        assertFalse(root.exists())
        assertTrue(runCatching { store.retain("fixture.txt", text) { false } }.exceptionOrNull() is CancellationException)
        assertTrue(store.items().isEmpty())
        assertFalse(root.list().orEmpty().any { it.endsWith(".tmp") })
        repeat(8) { store.retain("fixture.txt", text, authorize) }
        assertTrue(runCatching { store.retain("fixture.txt", text, authorize) }.exceptionOrNull() is IOException)
        assertEquals(8, store.items().size)
    }

    @Test fun refusesSameSizeDamageAndPreservesUnrelatedFileDuringSweep() {
        val store = OwnerArtifactArchive(root)
        val item = store.retain("fixture.csv", "field,value".toByteArray(), authorize)
        val unknown = File(root, "unrelated").apply { writeText("leave alone") }
        java.io.RandomAccessFile(File(root, "${item.id}.artifact"), "rw").use {
            it.seek(it.length() - 1); it.write('x'.code)
        }
        assertNull(store.open(item.id))
        assertTrue(store.items().isEmpty())
        assertEquals(0, store.clearExpired())
        assertEquals("leave alone", unknown.readText())
    }
}
