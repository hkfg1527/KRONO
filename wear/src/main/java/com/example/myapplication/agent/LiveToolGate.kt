package com.example.myapplication.agent

/** Permission state captured before review and sampled again after audit.
 * The stamp never contains raw command text, credentials, or tool output. */
internal data class LiveToolPolicyStamp(
    val rule: String,
    val route: String,
    val identity: String,
    val settings: List<String>,
    val auditRequired: Boolean,
    val memoryWriteEpoch: String? = null,
)

internal fun liveToolRefusal(prepared: LiveToolPolicyStamp?, current: LiveToolPolicyStamp, auditOk: Boolean? = null): String? =
    when {
        current.rule == "DENY" -> "tool_denied"
        prepared != null && prepared != current -> "tool_permission_changed"
        current.auditRequired && auditOk == false -> "tool_audit_unavailable"
        else -> null
    }
