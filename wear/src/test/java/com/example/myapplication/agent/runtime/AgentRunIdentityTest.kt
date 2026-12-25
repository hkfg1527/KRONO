package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunIdentityTest {

    @Test
    fun factoryCreatesOpaqueUniqueRunAndRequestIds() {
        val first = AgentRunIdentity.create(ownerEpoch = 7L)
        val second = AgentRunIdentity.create(ownerEpoch = 7L)

        assertEquals(7L, first.ownerEpoch)
        assertEquals(7L, second.ownerEpoch)
        assertNotEquals(first.runId, first.requestId)
        assertNotEquals(first.runId, second.runId)
        assertNotEquals(first.requestId, second.requestId)
        listOf(first.runId, first.requestId, second.runId, second.requestId).forEach { id ->
            assertTrue(id.length in 1..128)
            assertTrue(id.all { it.isLetterOrDigit() || it in "_.:-" })
        }
    }

    @Test
    fun acceptsIdentifierLengthBoundaryAndZeroOwnerEpoch() {
        val longestId = "a".repeat(128)
        val identity = AgentRunIdentity(longestId, "request-1", ownerEpoch = 0L)

        assertEquals(longestId, identity.runId)
        assertEquals("request-1", identity.requestId)
        assertEquals(0L, identity.ownerEpoch)
    }

    @Test
    fun rejectsBlankOversizedOrUnsafeIdsAndNegativeOwnerEpoch() {
        assertTrue(runCatching { AgentRunIdentity("", "request-1", 0L) }.isFailure)
        assertTrue(runCatching { AgentRunIdentity("run-1", "", 0L) }.isFailure)
        assertTrue(runCatching { AgentRunIdentity("same-id", "same-id", 0L) }.isFailure)
        assertTrue(runCatching { AgentRunIdentity("a".repeat(129), "request-1", 0L) }.isFailure)
        assertTrue(runCatching { AgentRunIdentity("run-1", "request/1", 0L) }.isFailure)
        assertTrue(runCatching { AgentRunIdentity("run-1", "request-1", -1L) }.isFailure)
    }
}
