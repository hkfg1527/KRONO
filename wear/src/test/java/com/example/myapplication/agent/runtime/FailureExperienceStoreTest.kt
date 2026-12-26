package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FailureExperienceStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun recordFailureNormalizesCollapsesSecretsAndPersistsAcrossReload() {
        val file = tempFolder.newFile("failures.jsonl").apply { delete() }
        var now = 1_760_000_000_000L
        val store = FailureExperienceStore(file) { now }

        val first = store.recordFailure(
            toolName = "Web_Search",
            errorCode = "HTTP_502",
            reason = "gateway timeout after 5000ms Bearer eyJhbGciOiJIUzI1NiJ9.aaa.bbb",
        ).getOrThrow()

        now = 1_760_000_005_000L
        val second = store.recordFailure(
            toolName = "web_search",
            errorCode = "http_502",
            reason = "gateway timeout after 9000ms Bearer eyJhbGciOiJIUzI1NiJ9.ccc.ddd",
        ).getOrThrow()

        assertEquals(first.signatureKey, second.signatureKey)
        assertEquals(2, second.occurrenceCount)
        assertEquals(1_760_000_000_000L, second.firstSeenAtMs)
        assertEquals(1_760_000_005_000L, second.lastSeenAtMs)
        assertFalse(second.sampleReason.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(second.sampleReason.contains("[REDACTED_TOKEN]"))
        assertNull(second.remediationHint)
        assertFalse(second.approvedByUser)
        assertFalse(second.autoAppliesToPrompt)

        val rawText = file.readText(Charsets.UTF_8)
        assertFalse(rawText.contains("eyJhbGciOiJIUzI1NiJ9"))

        val reloaded = FailureExperienceStore(file) { now }
        val loaded = reloaded.lookup("web_search", "http_502")
        assertEquals(1, loaded.size)
        assertEquals(2, loaded.first().occurrenceCount)
        assertEquals(1_760_000_000_000L, loaded.first().firstSeenAtMs)
        assertEquals(1_760_000_005_000L, loaded.first().lastSeenAtMs)
    }

    @Test
    fun sampleReasonIsTruncatedTo160CharsAndJsonSpecialCharsRoundTrip() {
        val file = tempFolder.newFile("failures_escape.jsonl").apply { delete() }
        val store = FailureExperienceStore(file) { 100L }
        val trickyReason = "quote \"hello\" slash \\ path 中文\n" + "a".repeat(220)

        val entry = store.recordFailure("read_file", "io_error", trickyReason).getOrThrow()
        assertTrue(entry.sampleReason.length <= FailureExperienceStore.MAX_SAMPLE_REASON_CHARS)
        assertTrue(entry.sampleReason.contains("quote \"hello\""))
        assertTrue(entry.sampleReason.contains("中文"))

        val reloaded = FailureExperienceStore(file) { 200L }.findByKey(entry.signatureKey)
        assertEquals(entry, reloaded)
    }

    @Test
    fun approveAndRevokeHintEnforceManualGateAndScrubSecrets() {
        val file = tempFolder.newFile("failures_hints.jsonl").apply { delete() }
        val store = FailureExperienceStore(file) { 1000L }
        val entry = store.recordFailure("web_fetch", "timeout", "socket timed out").getOrThrow()

        assertTrue(store.approvedHintsFor("web_fetch").isEmpty())

        val approved = store.approveHint(
            entry.signatureKey,
            "Retry once with smaller query; never pass api_key=SECRET123456",
        ).getOrThrow()
        assertTrue(approved.approvedByUser)
        assertFalse(approved.autoAppliesToPrompt)
        assertNotNull(approved.remediationHint)
        assertFalse(approved.remediationHint!!.contains("SECRET123456"))
        assertEquals(1, store.approvedHintsFor("web_fetch").size)

        assertTrue(store.revokeHint(entry.signatureKey).getOrThrow())
        val afterRevoke = store.findByKey(entry.signatureKey)
        assertNotNull(afterRevoke)
        assertFalse(afterRevoke!!.approvedByUser)
        assertNull(afterRevoke.remediationHint)
        assertTrue(store.approvedHintsFor("web_fetch").isEmpty())
    }

    @Test
    fun catalogEnforcesMaxEntriesAndEvictsOldestUnapprovedFirst() {
        val file = tempFolder.newFile("failures_cap.jsonl").apply { delete() }
        val store = FailureExperienceStore(file) { 1000L }

        val first = store.recordFailure("tool_0", "err_0", "pattern 0", timestampMs = 1L).getOrThrow()
        store.approveHint(first.signatureKey, "Keep this approved hint").getOrThrow()

        for (i in 1 until FailureExperienceStore.MAX_ENTRIES) {
            store.recordFailure("tool_$i", "err_$i", "pattern $i", timestampMs = 100L + i).getOrThrow()
        }
        assertEquals(FailureExperienceStore.MAX_ENTRIES, store.size())

        store.recordFailure("tool_overflow", "err_overflow", "pattern overflow", timestampMs = 999L).getOrThrow()

        assertEquals(FailureExperienceStore.MAX_ENTRIES, store.size())
        assertNotNull("approved entry must not be evicted before unapproved ones", store.findByKey(first.signatureKey))
        assertNull(
            "oldest unapproved entry should be evicted first",
            store.findByKey(FailureExperienceStore.computeSignatureKey("tool_1", "err_1", "pattern 1")),
        )
        assertNotNull(
            store.findByKey(FailureExperienceStore.computeSignatureKey("tool_overflow", "err_overflow", "pattern overflow")),
        )
    }

    @Test
    fun topFailuresRemoveAndClearWorkDeterministically() {
        val file = tempFolder.newFile("failures_ops.jsonl").apply { delete() }
        val store = FailureExperienceStore(file) { 1000L }

        val a = store.recordFailure("tool_a", "err", "one", timestampMs = 10L).getOrThrow()
        val b = store.recordFailure("tool_b", "err", "two", timestampMs = 20L).getOrThrow()
        store.recordFailure("tool_b", "err", "two", timestampMs = 30L).getOrThrow()
        store.recordFailure("tool_b", "err", "two", timestampMs = 40L).getOrThrow()
        val c = store.recordFailure("tool_c", "err", "three", timestampMs = 50L).getOrThrow()

        val top2 = store.topFailures(2)
        assertEquals(listOf(b.signatureKey, c.signatureKey), top2.map { it.signatureKey })

        assertTrue(store.remove(b.signatureKey).getOrThrow())
        assertFalse(store.remove(b.signatureKey).getOrThrow())
        assertNull(store.findByKey(b.signatureKey))
        assertEquals(2, store.size())

        store.clear().getOrThrow()
        assertEquals(0, store.size())
        assertTrue(store.topFailures(5).isEmpty())
        assertNull(store.findByKey(a.signatureKey))
    }

    @Test(expected = IllegalArgumentException::class)
    fun entryRejectsUnapprovedRemediationHint() {
        FailureExperienceEntry(
            signatureKey = "tool:err:0123456789ab",
            toolName = "tool",
            errorCode = "err",
            occurrenceCount = 1,
            firstSeenAtMs = 1L,
            lastSeenAtMs = 2L,
            sampleReason = "reason",
            remediationHint = "sneaky unapproved hint",
            approvedByUser = false,
        )
    }
}
