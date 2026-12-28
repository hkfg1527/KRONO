package com.example.myapplication.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DurableInvocationIdentityTest {
    private val digestA = "a".repeat(64)
    private val digestB = "b".repeat(64)

    @Test
    fun identityIsDeterministicAcrossReconstructionAndHasBoundedOpaqueShape() {
        val first = create()
        val restored = create()

        assertEquals(first, restored)
        assertTrue(first.matches(Regex("^inv1_[a-f0-9]{64}$")))
    }

    @Test
    fun everyLogicalScopeAndCallFieldSeparatesInvocationIds() {
        val variants = listOf(
            create(),
            create(runId = "run-2"),
            create(turnOrdinal = 2),
            create(callOrdinal = 1),
            create(providerCallId = "provider-call-2"),
            create(toolName = "read_file"),
            create(argumentDigest = digestB),
        )

        assertEquals("run, turn, call, provider ID, tool, and argument digest scope the ID", 7,
            variants.toSet().size)
    }

    @Test
    fun missingProviderIdStillProducesStableIdentity() {
        val first = create(providerCallId = null)
        val restored = create(providerCallId = null)

        assertEquals(first, restored)
        assertFalse(first == create(providerCallId = "provider-call-1"))
    }

    @Test
    fun fieldEncodingAvoidsAmbiguousConcatenationAndDoesNotExposeInputs() {
        val first = create(providerCallId = "x", toolName = "Ab")
        val second = create(providerCallId = "xA", toolName = "b")
        val privacyId = create()

        assertFalse("different field boundaries must remain distinct", first == second)
        assertFalse(privacyId.contains("run-secret"))
        assertFalse(privacyId.contains("provider-secret"))
        assertFalse(privacyId.contains("run_shell"))
        assertFalse(privacyId.contains(digestA))
    }

    @Test
    fun invalidIdentityComponentsAreRejected() {
        assertTrue(runCatching { create(runId = "") }.isFailure)
        assertTrue(runCatching { create(turnOrdinal = 0) }.isFailure)
        assertTrue(runCatching { create(callOrdinal = -1) }.isFailure)
        assertTrue(runCatching { create(providerCallId = " ") }.isFailure)
        assertTrue(runCatching { create(toolName = "bad tool") }.isFailure)
        assertTrue(runCatching { create(argumentDigest = "not-a-sha256") }.isFailure)
    }

    private fun create(
        runId: String = "run-secret-1",
        turnOrdinal: Int = 1,
        callOrdinal: Int = 0,
        providerCallId: String? = "provider-secret-1",
        toolName: String = "run_shell",
        argumentDigest: String = digestA,
    ): String = DurableInvocationIdentity.create(
        runId = runId,
        turnOrdinal = turnOrdinal,
        callOrdinal = callOrdinal,
        providerCallId = providerCallId,
        toolName = toolName,
        argumentDigest = argumentDigest,
    )
}
