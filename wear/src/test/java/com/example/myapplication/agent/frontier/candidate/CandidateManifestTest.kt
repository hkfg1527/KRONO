package com.example.myapplication.agent.frontier.candidate

import com.example.myapplication.agent.profile.ExecutionProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateManifestTest {
    @Test
    fun canonicalHashIgnoresInputCollectionOrder() {
        val first = CandidateManifest.create(
            candidateId = "cand_context_a1",
            baseVersion = "policy-7",
            policySchemaVersion = 1,
            engineCompatibility = EngineCompatibility(minApi = 3, maxApi = 5),
            intendedProfiles = listOf(ExecutionProfile.HIGH, ExecutionProfile.FRONTIER),
            changedModules = listOf(CandidateModule.CONTEXT_SELECTION, CandidateModule.TOOL_RANKING),
            allowedHooks = listOf(CandidateHook.TOOL_CANDIDATE_RANKING),
            dependencies = listOf("policy_context_v2", "policy_schema_v1"),
            conflicts = listOf("policy_context_legacy"),
            declaredResources = CandidateResourceBudget(40, 24, 2, 2, 1),
            fixtureSetId = "fixture_public_01",
            verifierVersion = 2,
            provenance = CandidateProvenance.FRONTIER_GENERATED,
            createdAtEpochMillis = 1_700_000_000_000L,
        )
        val reordered = CandidateManifest.create(
            candidateId = "cand_context_a1",
            baseVersion = "policy-7",
            policySchemaVersion = 1,
            engineCompatibility = EngineCompatibility(minApi = 3, maxApi = 5),
            intendedProfiles = listOf(ExecutionProfile.FRONTIER, ExecutionProfile.HIGH),
            changedModules = listOf(CandidateModule.TOOL_RANKING, CandidateModule.CONTEXT_SELECTION),
            allowedHooks = listOf(CandidateHook.TOOL_CANDIDATE_RANKING),
            dependencies = listOf("policy_schema_v1", "policy_context_v2"),
            conflicts = listOf("policy_context_legacy"),
            declaredResources = CandidateResourceBudget(40, 24, 2, 2, 1),
            fixtureSetId = "fixture_public_01",
            verifierVersion = 2,
            provenance = CandidateProvenance.FRONTIER_GENERATED,
            createdAtEpochMillis = 1_700_000_000_000L,
        )

        assertEquals(first.immutableContentHash, reordered.immutableContentHash)
        assertTrue(first.verifyContentHash())
    }

    @Test
    fun manifestDefensivelyCopiesCollectionsAndExposesReadOnlyDeclarations() {
        val modules = mutableListOf(CandidateModule.CONTEXT_SELECTION)
        val dependencies = mutableListOf("policy_context_v2")
        val manifest = CandidateManifest.create(
            candidateId = "cand_context_a1",
            baseVersion = "policy-7",
            policySchemaVersion = 1,
            engineCompatibility = EngineCompatibility(3, 5),
            intendedProfiles = listOf(ExecutionProfile.FRONTIER),
            changedModules = modules,
            allowedHooks = emptyList(),
            dependencies = dependencies,
            conflicts = emptyList(),
            declaredResources = CandidateResourceBudget(40, 24, 2, 2, 1),
            fixtureSetId = "fixture_public_01",
            verifierVersion = 2,
            provenance = CandidateProvenance.HUMAN_AUTHORED,
            createdAtEpochMillis = 1_700_000_000_000L,
        )
        val originalHash = manifest.immutableContentHash

        modules += CandidateModule.PLAN_SELECTION
        dependencies += "policy_unexpected"

        assertEquals(listOf(CandidateModule.CONTEXT_SELECTION), manifest.changedModules)
        assertEquals(listOf("policy_context_v2"), manifest.dependencies)
        assertEquals(originalHash, manifest.immutableContentHash)
        assertTrue(manifest.verifyContentHash())
        assertTrue(runCatching {
            (manifest.changedModules as MutableList<CandidateModule>).add(CandidateModule.PLAN_SELECTION)
        }.isFailure)
    }

    @Test
    fun persistedManifestRejectsHashMismatch() {
        val valid = sampleManifest()

        val restored = CandidateManifest.restore(
            candidateId = valid.candidateId,
            baseVersion = valid.baseVersion,
            policySchemaVersion = valid.policySchemaVersion,
            engineCompatibility = valid.engineCompatibility,
            intendedProfiles = valid.intendedProfiles,
            changedModules = valid.changedModules,
            allowedHooks = valid.allowedHooks,
            dependencies = valid.dependencies,
            conflicts = valid.conflicts,
            declaredResources = valid.declaredResources,
            fixtureSetId = valid.fixtureSetId,
            verifierVersion = valid.verifierVersion,
            provenance = valid.provenance,
            createdAtEpochMillis = valid.createdAtEpochMillis,
            immutableContentHash = valid.immutableContentHash,
        )

        assertEquals(valid.immutableContentHash, restored.immutableContentHash)
        assertTrue(restored.verifyContentHash())
        assertTrue(runCatching {
            CandidateManifest.restore(
                candidateId = valid.candidateId,
                baseVersion = valid.baseVersion,
                policySchemaVersion = valid.policySchemaVersion,
                engineCompatibility = valid.engineCompatibility,
                intendedProfiles = valid.intendedProfiles,
                changedModules = valid.changedModules,
                allowedHooks = valid.allowedHooks,
                dependencies = valid.dependencies,
                conflicts = valid.conflicts,
                declaredResources = valid.declaredResources,
                fixtureSetId = valid.fixtureSetId,
                verifierVersion = valid.verifierVersion,
                provenance = valid.provenance,
                createdAtEpochMillis = valid.createdAtEpochMillis,
                immutableContentHash = "0".repeat(64),
            )
        }.isFailure)
    }

    @Test
    fun unsafeIdentifiersAndResourceEscalationAreRejected() {
        assertTrue(runCatching { sampleManifest(candidateId = "cand_../../prompt") }.isFailure)
        assertTrue(runCatching { sampleManifest(candidateId = "cand_sk-aaaaaaaaaaaaaaaaaaaa") }.isFailure)
        assertTrue(runCatching { sampleManifest(baseVersion = "private chat text") }.isFailure)
        assertTrue(runCatching { sampleManifest(fixtureSetId = "fixture_api-key-secret") }.isFailure)
        assertTrue(runCatching {
            sampleManifest(dependencies = listOf("../secret"))
        }.isFailure)
        assertTrue(runCatching {
            sampleManifest(resources = CandidateResourceBudget(193, 24, 2, 2, 1))
        }.isFailure)
        assertTrue(runCatching {
            sampleManifest(resources = CandidateResourceBudget(40, 24, 4, 2, 1))
        }.isFailure)
        assertTrue(runCatching {
            sampleManifest(resources = CandidateResourceBudget(40, 129, 2, 2, 1))
        }.isFailure)
    }

    private fun sampleManifest(
        candidateId: String = "cand_context_a1",
        dependencies: List<String> = listOf("policy_context_v2"),
        resources: CandidateResourceBudget = CandidateResourceBudget(40, 24, 2, 2, 1),
        baseVersion: String = "policy-7",
        fixtureSetId: String = "fixture_public_01",
    ): CandidateManifest = CandidateManifest.create(
        candidateId = candidateId,
        baseVersion = baseVersion,
        policySchemaVersion = 1,
        engineCompatibility = EngineCompatibility(3, 5),
        intendedProfiles = listOf(ExecutionProfile.FRONTIER),
        changedModules = listOf(CandidateModule.CONTEXT_SELECTION),
        allowedHooks = listOf(CandidateHook.BEFORE_CONTEXT_PROJECTION),
        dependencies = dependencies,
        conflicts = emptyList(),
        declaredResources = resources,
        fixtureSetId = fixtureSetId,
        verifierVersion = 2,
        provenance = CandidateProvenance.FRONTIER_GENERATED,
        createdAtEpochMillis = 1_700_000_000_000L,
    )
}
