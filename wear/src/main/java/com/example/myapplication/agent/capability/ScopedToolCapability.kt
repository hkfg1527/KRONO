package com.example.myapplication.agent.capability

import java.util.Collections
import java.util.LinkedHashSet

/**
 * Short-lived, single-use, fail-closed permission for one tool invocation.
 *
 * This local value object does not execute tools or replace the existing registry, root,
 * policy, or approval checks. Its only authority is the permission set explicitly issued
 * beneath a caller-supplied ceiling. The set can be narrowed, never expanded.
 */
class ScopedToolCapability private constructor(
    val scope: Scope,
    permissions: Set<String>,
    private val issuedAtElapsedMs: Long,
    val expiresAtElapsedMs: Long,
) {
    /** A single tool invocation's complete authorization identity. */
    data class Scope(
        val runId: String,
        val requestId: String,
        val ownerEpoch: Long,
        val toolName: String,
        val invocationId: String,
    )

    private val lock = Any()
    private var currentPermissions: Set<String> = permissions.toSet()
    private var consumed = false
    private var revoked = false

    /** Defensive, immutable snapshot of the capability's current permissions. */
    val permissions: Set<String>
        get() = synchronized(lock) { Collections.unmodifiableSet(LinkedHashSet(currentPermissions)) }

    val isConsumed: Boolean
        get() = synchronized(lock) { consumed }

    val isRevoked: Boolean
        get() = synchronized(lock) { revoked }

    /** Removes authority. Attempting to add even one permission is rejected atomically. */
    fun narrowPermissionsTo(allowedPermissions: Set<String>): Boolean = synchronized(lock) {
        val requested = allowedPermissions.toSet()
        if (consumed || revoked || requested.any { !PERMISSION.matches(it) }) return false
        if (!currentPermissions.containsAll(requested)) return false
        currentPermissions = requested
        true
    }

    /** Permanently invalidates this capability before or after a failed consume attempt. */
    fun revoke() = synchronized(lock) {
        revoked = true
    }

    /**
     * Atomically checks exact scope, expiry, required permission and one-shot state.
     * A rejected request leaves the capability unused, so a caller may retry only with the
     * same exact scope and a permission that remains inside the narrowed set.
     */
    fun consume(
        expectedScope: Scope,
        requiredPermissions: Set<String>,
        nowElapsedMs: Long,
    ): Boolean = synchronized(lock) {
        if (consumed || revoked || nowElapsedMs < issuedAtElapsedMs || nowElapsedMs >= expiresAtElapsedMs) {
            return false
        }
        if (expectedScope != scope || !validScope(expectedScope)) return false
        val required = requiredPermissions.toSet()
        if (required.isEmpty() || required.any { !PERMISSION.matches(it) }) return false
        if (!currentPermissions.containsAll(required)) return false
        consumed = true
        true
    }

    companion object {
        /** Max lifetime keeps stale approvals from silently becoming long-lived grants. */
        const val MAX_TTL_MS: Long = 5 * 60 * 1000L

        /**
         * Creates a capability only when its requested grants are already inside the
         * caller's active permission ceiling. Invalid scope, clock values, or TTL fail closed.
         */
        fun issue(
            scope: Scope,
            permissions: Set<String>,
            permissionCeiling: Set<String>,
            issuedAtElapsedMs: Long,
            ttlMs: Long,
        ): ScopedToolCapability? {
            val requested = permissions.toSet()
            val ceiling = permissionCeiling.toSet()
            if (!validScope(scope) || issuedAtElapsedMs < 0L || ttlMs !in 1L..MAX_TTL_MS) return null
            if (requested.isEmpty() || requested.any { !PERMISSION.matches(it) }) return null
            if (ceiling.any { !PERMISSION.matches(it) } || !ceiling.containsAll(requested)
            ) return null
            if (issuedAtElapsedMs > Long.MAX_VALUE - ttlMs) return null
            return ScopedToolCapability(scope, requested, issuedAtElapsedMs, issuedAtElapsedMs + ttlMs)
        }

        private fun validScope(scope: Scope): Boolean =
            IDENTIFIER.matches(scope.runId) && IDENTIFIER.matches(scope.requestId) &&
                scope.runId != scope.requestId && scope.ownerEpoch >= 0L &&
                TOOL_NAME.matches(scope.toolName) && IDENTIFIER.matches(scope.invocationId)

        private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        private val TOOL_NAME = Regex("^[A-Za-z][A-Za-z0-9_.:-]{0,127}$")
        private val PERMISSION = Regex("^[a-z][a-z0-9_.:-]{0,63}$")
    }
}
