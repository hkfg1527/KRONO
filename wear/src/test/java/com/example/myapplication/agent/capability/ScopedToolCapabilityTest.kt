package com.example.myapplication.agent.capability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ScopedToolCapabilityTest {
    private val baseScope = ScopedToolCapability.Scope(
        runId = "run-1",
        requestId = "request-1",
        ownerEpoch = 4L,
        toolName = "fs.write",
        invocationId = "inv1_0123456789abcdef",
    )

    @Test
    fun issueRejectsAnyPermissionOutsideParentCeiling() {
        val capability = ScopedToolCapability.issue(
            scope = baseScope,
            permissions = setOf("workspace_write", "root_execute"),
            permissionCeiling = setOf("workspace_write"),
            issuedAtElapsedMs = 100L,
            ttlMs = 1_000L,
        )

        assertNull("capability creation cannot expand the caller's permission ceiling", capability)
    }

    @Test
    fun exactScopeConsumesOnceAndCannotBeReplayed() {
        val capability = issue()

        assertTrue(capability.consume(baseScope, setOf("workspace_write"), nowElapsedMs = 101L))
        assertFalse(capability.consume(baseScope, setOf("workspace_write"), nowElapsedMs = 102L))
        assertTrue(capability.isConsumed)
    }

    @Test
    fun concurrentReplayHasExactlyOneWinner() {
        val capability = issue()
        val ready = CountDownLatch(2)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val attempts = List(2) {
                executor.submit<Boolean> {
                    ready.countDown()
                    check(release.await(5, TimeUnit.SECONDS)) { "consume gate timed out" }
                    capability.consume(baseScope, setOf("workspace_write"), nowElapsedMs = 101L)
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            release.countDown()
            assertEquals(1, attempts.count { it.get(5, TimeUnit.SECONDS) })
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun everyIdentityAndToolScopeMismatchFailsClosedWithoutConsuming() {
        val variants = listOf(
            baseScope.copy(runId = "run-2"),
            baseScope.copy(requestId = "request-2"),
            baseScope.copy(ownerEpoch = 5L),
            baseScope.copy(toolName = "fs.read"),
            baseScope.copy(invocationId = "inv1_abcdef0123456789"),
        )

        for (wrongScope in variants) {
            val capability = issue()
            assertFalse("scope mismatch must be rejected: $wrongScope",
                capability.consume(wrongScope, setOf("workspace_write"), nowElapsedMs = 101L))
            assertFalse(capability.isConsumed)
        }
    }

    @Test
    fun revocationAndExpiryRejectConsumption() {
        val revoked = issue()
        revoked.revoke()
        assertFalse(revoked.consume(baseScope, setOf("workspace_write"), nowElapsedMs = 101L))
        assertTrue(revoked.isRevoked)

        val expired = issue()
        assertFalse("expiry is exclusive at the deadline",
            expired.consume(baseScope, setOf("workspace_write"), nowElapsedMs = 1_100L))
        assertFalse(expired.isConsumed)
    }

    @Test
    fun consumptionBeforeIssueTimeFailsClosedWithoutConsuming() {
        val capability = issue()

        assertFalse("a capability cannot be consumed before its monotonic issue time",
            capability.consume(baseScope, setOf("workspace_write"), nowElapsedMs = 99L))
        assertFalse(capability.isConsumed)
        assertTrue(capability.consume(baseScope, setOf("workspace_write"), nowElapsedMs = 100L))
    }

    @Test
    fun permissionSetCanOnlyShrinkAndRequiredGrantMustRemainPresent() {
        val capability = issue(permissions = setOf("workspace_read", "workspace_write"))

        assertFalse("required permission absent after narrowing", capability.consume(
            baseScope, setOf("root_execute"), nowElapsedMs = 101L,
        ))
        assertTrue(capability.narrowPermissionsTo(setOf("workspace_read")))
        assertEquals(setOf("workspace_read"), capability.permissions)
        assertFalse("a later scope cannot widen the capability", capability.narrowPermissionsTo(
            setOf("workspace_read", "workspace_write"),
        ))
        assertEquals(setOf("workspace_read"), capability.permissions)
        assertFalse(capability.consume(baseScope, setOf("workspace_write"), nowElapsedMs = 102L))
        assertTrue(capability.consume(baseScope, setOf("workspace_read"), nowElapsedMs = 102L))
    }

    @Test
    fun invalidScopesPermissionsAndLifetimeAreRejectedAtIssueTime() {
        assertNull(ScopedToolCapability.issue(
            scope = baseScope.copy(runId = "bad run"),
            permissions = setOf("workspace_read"),
            permissionCeiling = setOf("workspace_read"),
            issuedAtElapsedMs = 100L,
            ttlMs = 1_000L,
        ))
        assertNull(ScopedToolCapability.issue(
            scope = baseScope,
            permissions = setOf("bad permission"),
            permissionCeiling = setOf("bad permission"),
            issuedAtElapsedMs = 100L,
            ttlMs = 1_000L,
        ))
        assertNull(ScopedToolCapability.issue(
            scope = baseScope,
            permissions = setOf("workspace_write"),
            permissionCeiling = setOf("workspace_write"),
            issuedAtElapsedMs = -1L,
            ttlMs = 1_000L,
        ))
        assertNull(ScopedToolCapability.issue(
            scope = baseScope,
            permissions = setOf("workspace_write"),
            permissionCeiling = setOf("workspace_write"),
            issuedAtElapsedMs = 100L,
            ttlMs = 0L,
        ))
        assertNull(ScopedToolCapability.issue(
            scope = baseScope,
            permissions = setOf("workspace_write"),
            permissionCeiling = setOf("workspace_write"),
            issuedAtElapsedMs = 100L,
            ttlMs = ScopedToolCapability.MAX_TTL_MS + 1L,
        ))
        assertNotNull(issue())
    }

    private fun issue(
        permissions: Set<String> = setOf("workspace_write"),
        issuedAtElapsedMs: Long = 100L,
        ttlMs: Long = 1_000L,
    ): ScopedToolCapability = requireNotNull(ScopedToolCapability.issue(
        scope = baseScope,
        permissions = permissions,
        permissionCeiling = setOf("workspace_read", "workspace_write", "root_execute"),
        issuedAtElapsedMs = issuedAtElapsedMs,
        ttlMs = ttlMs,
    ))
}
