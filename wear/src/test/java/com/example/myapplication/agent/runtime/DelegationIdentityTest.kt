package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DelegationIdentityTest {
    @Test
    fun identityIsStableAndSeparatesParentEdges() {
        val first = DelegationIdentity.create("run-a", "invocation-a")
        assertEquals(first, DelegationIdentity.create("run-a", "invocation-a"))
        assertNotEquals(first.delegationId, DelegationIdentity.create("run-a", "invocation-b").delegationId)
        assertTrue(first.delegationId.startsWith("del1_"))
        assertEquals("invocation-a", first.parentInvocationId)
    }

    @Test
    fun rejectsUnboundedOrBlankIdentity() {
        runCatching { DelegationIdentity.create("", "invocation") }.let { assertTrue(it.isFailure) }
        runCatching { DelegationIdentity.create("run", " ") }.let { assertTrue(it.isFailure) }
        runCatching { DelegationIdentity("bad id", "parent") }.let { assertTrue(it.isFailure) }
    }

    @Test
    fun sameParentIsIdempotentAndDifferentParentsCannotAlias() {
        val first = DelegationIdentity.create("run-a", "parent-a")
        val duplicate = DelegationIdentity.create("run-a", "parent-a")
        val otherParent = DelegationIdentity.create("run-a", "parent-b")
        val otherRun = DelegationIdentity.create("run-b", "parent-a")
        assertEquals(first.delegationId, duplicate.delegationId)
        assertNotEquals(first.delegationId, otherParent.delegationId)
        assertNotEquals(first.delegationId, otherRun.delegationId)
    }
}
