package com.example.myapplication.agent.frontier.candidate

import com.example.myapplication.agent.profile.ExecutionProfile
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CandidateManifestStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun manifestAndMetadataSurviveStoreRecreation() {
        val file = File(temp.root, "frontier-candidates.bin")
        val manifest = sampleManifest()
        val first = FileCandidateManifestStore(file, clockMs = { 100L })

        val saved = first.put(manifest).getOrThrow()
        val loaded = FileCandidateManifestStore(file, clockMs = { 200L }).load(manifest.candidateId).getOrThrow()

        assertEquals(CandidateRecordStatus.DRAFT, saved.status)
        assertEquals(100L, saved.updatedAtEpochMillis)
        assertEquals(saved.status, loaded?.status)
        assertEquals(saved.updatedAtEpochMillis, loaded?.updatedAtEpochMillis)
        assertEquals(saved.manifest.candidateId, loaded?.manifest?.candidateId)
        assertEquals(manifest.immutableContentHash, loaded?.manifest?.immutableContentHash)
        assertTrue(loaded!!.manifest.verifyContentHash())
    }

    @Test
    fun identicalInsertIsIdempotentAndDifferentHashCannotReplaceCandidate() {
        val file = File(temp.root, "frontier-candidates.bin")
        val store = FileCandidateManifestStore(file, clockMs = { 100L })
        val original = sampleManifest()
        val initial = store.put(original).getOrThrow()
        val bytesBeforeConflict = file.readBytes()
        val conflicting = sampleManifest(baseVersion = "policy-8")

        val repeated = store.put(original).getOrThrow()
        assertEquals(initial.status, repeated.status)
        assertEquals(initial.updatedAtEpochMillis, repeated.updatedAtEpochMillis)
        assertTrue(store.put(conflicting).isFailure)
        assertFalse(initial.manifest.immutableContentHash == conflicting.immutableContentHash)
        assertTrue(bytesBeforeConflict.contentEquals(file.readBytes()))
        assertEquals(original.immutableContentHash, store.load(original.candidateId).getOrThrow()?.manifest?.immutableContentHash)
    }

    @Test
    fun capacityFailureLeavesExistingFileUnchanged() {
        val file = File(temp.root, "frontier-candidates.bin")
        val store = FileCandidateManifestStore(file, maxEntries = 2, clockMs = { 100L })
        store.put(sampleManifest(candidateId = "cand_first_001")).getOrThrow()
        store.put(sampleManifest(candidateId = "cand_second_02")).getOrThrow()
        val before = file.readBytes()

        val result = store.put(sampleManifest(candidateId = "cand_third_003"))

        assertTrue(result.isFailure)
        assertTrue(before.contentEquals(file.readBytes()))
        assertEquals(2, store.loadAll().getOrThrow().size)
    }

    @Test
    fun corruptStoreFailsClosedAndIsNotOverwrittenByLaterPut() {
        val file = File(temp.root, "frontier-candidates.bin")
        val store = FileCandidateManifestStore(file, clockMs = { 100L })
        store.put(sampleManifest()).getOrThrow()
        val corrupted = file.readBytes().also { bytes -> bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte() }
        file.writeBytes(corrupted)

        assertTrue(store.loadAll().isFailure)
        assertTrue(store.put(sampleManifest(candidateId = "cand_next_001")).isFailure)
        assertTrue(corrupted.contentEquals(file.readBytes()))
    }

    @Test
    fun duplicateCandidateIdsInAWellFormedStoreFailClosed() {
        val file = File(temp.root, "frontier-candidates.bin")
        FileCandidateManifestStore(file).put(sampleManifest()).getOrThrow()
        val original = file.readBytes()
        val magic = "KRONO-CANDIDATE-STORE".toByteArray(Charsets.US_ASCII)
        val payload = original.copyOfRange(0, original.size - 32)
        val recordOffset = magic.size + Int.SIZE_BYTES * 2
        val record = payload.copyOfRange(recordOffset, payload.size)
        val duplicatedPayloadBuffer = ByteArrayOutputStream()
        DataOutputStream(duplicatedPayloadBuffer).use { output ->
            output.write(magic)
            output.writeInt(1)
            output.writeInt(2)
            output.write(record)
            output.write(record)
        }
        val duplicatedPayload = duplicatedPayloadBuffer.toByteArray()
        val duplicated = duplicatedPayload + MessageDigest.getInstance("SHA-256").digest(duplicatedPayload)
        file.writeBytes(duplicated)

        assertTrue(FileCandidateManifestStore(file).loadAll().isFailure)
        assertTrue(FileCandidateManifestStore(file).put(sampleManifest(candidateId = "cand_other_001")).isFailure)
        assertTrue(duplicated.contentEquals(file.readBytes()))
    }

    @Test
    fun statusUpdatesAreCompareAndSetAndCannotSkipReviewStages() {
        val file = File(temp.root, "frontier-candidates.bin")
        val store = FileCandidateManifestStore(file, clockMs = { 100L })
        val manifest = sampleManifest()
        val draft = store.put(manifest).getOrThrow()

        val validated = store.transitionStatus(
            candidateId = manifest.candidateId,
            immutableContentHash = manifest.immutableContentHash,
            expectedStatus = CandidateRecordStatus.DRAFT,
            nextStatus = CandidateRecordStatus.STATIC_VALIDATED,
        ).getOrThrow()

        assertEquals(CandidateRecordStatus.STATIC_VALIDATED, validated.status)
        assertTrue(validated.updatedAtEpochMillis > draft.updatedAtEpochMillis)
        val beforeRejectedUpdates = file.readBytes()
        assertTrue(store.transitionStatus(
            manifest.candidateId,
            "0".repeat(64),
            CandidateRecordStatus.STATIC_VALIDATED,
            CandidateRecordStatus.REPLAYED,
        ).isFailure)
        assertTrue(store.transitionStatus(
            manifest.candidateId,
            manifest.immutableContentHash,
            CandidateRecordStatus.DRAFT,
            CandidateRecordStatus.STATIC_VALIDATED,
        ).isFailure)
        assertTrue(store.transitionStatus(
            manifest.candidateId,
            manifest.immutableContentHash,
            CandidateRecordStatus.STATIC_VALIDATED,
            CandidateRecordStatus.AVAILABLE,
        ).isFailure)
        assertTrue(store.transitionStatus(
            manifest.candidateId,
            manifest.immutableContentHash,
            CandidateRecordStatus.STATIC_VALIDATED,
            CandidateRecordStatus.LIVE_EVAL_AUTHORIZED,
        ).isFailure)
        assertTrue(beforeRejectedUpdates.contentEquals(file.readBytes()))
        assertEquals(CandidateRecordStatus.STATIC_VALIDATED, store.load(manifest.candidateId).getOrThrow()?.status)
    }

    @Test
    fun independentInstancesSerializeConcurrentInsertsWithoutLosingRows() {
        val file = File(temp.root, "frontier-candidates.bin")
        val workers = Executors.newFixedThreadPool(4)

        try {
            val writes = (0 until 20).map { index ->
                workers.submit {
                    FileCandidateManifestStore(file).put(
                        sampleManifest(candidateId = "cand_job_${index.toString().padStart(3, '0')}")
                    ).getOrThrow()
                }
            }
            writes.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }

        assertEquals(20, FileCandidateManifestStore(file).loadAll().getOrThrow().size)
    }

    private fun sampleManifest(
        candidateId: String = "cand_context_a1",
        baseVersion: String = "policy-7",
    ): CandidateManifest = CandidateManifest.create(
        candidateId = candidateId,
        baseVersion = baseVersion,
        policySchemaVersion = 1,
        engineCompatibility = EngineCompatibility(3, 5),
        intendedProfiles = listOf(ExecutionProfile.FRONTIER),
        changedModules = listOf(CandidateModule.CONTEXT_SELECTION),
        allowedHooks = listOf(CandidateHook.BEFORE_CONTEXT_PROJECTION),
        dependencies = listOf("policy_context_v2"),
        conflicts = emptyList(),
        declaredResources = CandidateResourceBudget(40, 24, 2, 2, 1),
        fixtureSetId = "fixture_public_01",
        verifierVersion = 2,
        provenance = CandidateProvenance.FRONTIER_GENERATED,
        createdAtEpochMillis = 1_700_000_000_000L,
    )
}
