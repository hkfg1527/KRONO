package com.example.myapplication.agent

import org.junit.Assert.*
import org.junit.Test

class LiveToolGateTest {
    @Test fun compatibilityCannotBypassDeniedRulesOrKnownDurableAuditFailure() {
        val allowed = LiveToolPolicyStamp("ASK", "fixture", "id", emptyList(), auditRequired = true)
        assertEquals("tool_denied", liveToolRefusal(null, allowed.copy(rule = "DENY"), true))
        assertEquals("tool_audit_unavailable", liveToolRefusal(null, allowed, false))
        val sampledAtAdmission = allowed.copy(settings = listOf("online"))
        assertEquals("tool_permission_changed",
            liveToolRefusal(sampledAtAdmission, sampledAtAdmission.copy(settings = listOf("revoked")), true))
        assertNull(liveToolRefusal(allowed, allowed, null)) // standalone no-sink compatibility only
    }
    @Test fun savedApprovalCannotAuthorizeAChangedRouteOrPermissionAndAuditIsRequired() {
        for (name in listOf("root", "mcp", "search", "extension")) {
            val ready = LiveToolPolicyStamp("ASK", name, "identity", listOf("on"), auditRequired = true)
            assertNull(liveToolRefusal(ready, ready, true))
            assertEquals("tool_denied", liveToolRefusal(ready, ready.copy(rule = "DENY"), true))
            assertEquals("tool_permission_changed", liveToolRefusal(ready, ready.copy(settings = listOf("off")), true))
            assertEquals("tool_permission_changed", liveToolRefusal(ready, ready.copy(identity = "new"), true))
            assertEquals("tool_audit_unavailable", liveToolRefusal(ready, ready, false))
            assertNull(liveToolRefusal(ready.copy(auditRequired = false), ready.copy(auditRequired = false), false))
        }
    }
}
