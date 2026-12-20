package com.example.myapplication.agent.session

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class SessionLegacyMigrationTest {
    @get:Rule val temp = TemporaryFolder()
    private val file get() = File(temp.root, "sessions.txt")
    private val staged get() = File(temp.root, "sessions.txt.legacy-staging/sessions.txt")
    private fun prepare(includeUnknown: Boolean = false) {
        val encode = Base64.getEncoder()
        val body = encode.encodeToString("夜".repeat(350_000).toByteArray())
        file.bufferedWriter().use { w ->
            w.appendLine("v2")
            repeat(7) {
                w.appendLine("S\troom-$it\t$it\t")
                w.appendLine("H\tuser\t$body")
                if (includeUnknown && it == 5) w.appendLine("X\tdo not drop this")
            }
            w.appendLine("A\troom-5")
        }
    }

    private fun hash() = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()

    @Test fun verifiesBatchesAcrossRestartsWithoutTouchingOriginal() {
        prepare()
        val initialHash = hash()
        assertEquals(LegacyMigrationBatch(2, 7, false), SessionStore(file).prepareLegacyMigrationBatch(2).getOrThrow())
        assertFalse(staged.exists())
        val cancelled = SessionStore(file).prepareLegacyMigrationBatch(2) { true }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
        assertEquals(LegacyMigrationBatch(6, 7, false), SessionStore(file).prepareLegacyMigrationBatch(4).getOrThrow())
        assertFalse(staged.exists())
        assertEquals(LegacyMigrationBatch(7, 7, true), SessionStore(file).prepareLegacyMigrationBatch(2).getOrThrow())
        val result = SessionStore(staged)
        assertEquals("room-5", result.recoveryHead().activeSessionId)
        assertEquals(7, result.recoveryPage(0, 12).entries.size)
        assertEquals(350_000, result.loadRecovered("room-6")!!.history.single().content!!.length)
        assertEquals(initialHash, hash())
    }

    @Test fun preflightIsReadOnlyReportsSpaceAndFencesAStaleConfirmation() {
        prepare()
        val store = SessionStore(file)
        val blocked = checkNotNull(store.legacyMigrationPreflight(freeBytes = { 0 }))
        assertEquals(7, blocked.total)
        assertFalse(blocked.canStart)
        assertFalse(blocked.hasStaging)
        assertEquals(listOf("sessions.txt"), temp.root.list().orEmpty().toList())
        val ready = checkNotNull(store.legacyMigrationPreflight(freeBytes = { Long.MAX_VALUE }))
        assertTrue(ready.canStart)
        assertEquals("sessions.txt.legacy-staging/sessions.txt", ready.candidateLocation)
        java.io.RandomAccessFile(file, "rw").use {
            it.seek(file.length() - 2); it.write('3'.code)
        }
        assertTrue(store.prepareLegacyMigrationBatch(1, ready.fingerprint).isFailure)
        assertFalse(checkNotNull(staged.parentFile).exists())
    }

    @Test fun independentVerifierComparesTheSourceAndRefusesTamperedCandidate() {
        prepare()
        val store = SessionStore(file)
        assertEquals(LegacyCandidateCheck.Missing, store.verifyLegacyCandidate())
        store.prepareLegacyMigrationBatch(4).getOrThrow()
        assertEquals(LegacyCandidateCheck.Missing, store.verifyLegacyCandidate())
        store.prepareLegacyMigrationBatch(4).getOrThrow()
        val initial = hash()
        assertEquals(LegacyCandidateCheck.Verified(7, 0, 0, 0), store.verifyLegacyCandidate())
        val index = staged.readBytes()
        val shard = checkNotNull(File(staged.parentFile, "sessions.txt.tasks").listFiles())
            .first { it.name.endsWith(".task") }
        java.io.RandomAccessFile(shard, "rw").use { it.seek(2); it.write('x'.code) }
        assertEquals(LegacyCandidateCheck.Invalid, store.verifyLegacyCandidate())
        assertArrayEquals(index, staged.readBytes())
        assertEquals(initial, hash())
        java.io.RandomAccessFile(file, "rw").use { it.seek(file.length() - 2); it.write('3'.code) }
        assertEquals(LegacyCandidateCheck.SourceChanged, store.verifyLegacyCandidate())
    }

    @Test fun unrecognizedSourceAndChangedBytesNeverPublishCandidate() {
        prepare(includeUnknown = true)
        assertTrue(SessionStore(file).prepareLegacyMigrationBatch(2).exceptionOrNull() is IOException)
        assertFalse(staged.exists())
        prepare()
        SessionStore(file).prepareLegacyMigrationBatch(2).getOrThrow()
        java.io.RandomAccessFile(file, "rw").use {
            it.seek(file.length() - 2); it.write('3'.code)
        }
        assertTrue(SessionStore(file).prepareLegacyMigrationBatch(2).exceptionOrNull() is IOException)
        assertFalse(staged.exists())
    }
}
