package com.example.myapplication.agent.runtime

import java.util.UUID

/**
 * Opaque identity for one model-facing run. The session remains the durable owner;
 * this value only correlates one execution, its user request, and its runtime epoch.
 */
data class AgentRunIdentity(
    val runId: String,
    val requestId: String,
    val ownerEpoch: Long,
) {
    init {
        require(IDENTIFIER.matches(runId)) { "runId must be a bounded opaque identifier" }
        require(IDENTIFIER.matches(requestId)) { "requestId must be a bounded opaque identifier" }
        require(runId != requestId) { "runId and requestId must be distinct" }
        require(ownerEpoch >= 0L) { "ownerEpoch must be non-negative" }
    }

    companion object {
        /** Creates fresh opaque identifiers; no prompt, session ID, or user content is used. */
        fun create(ownerEpoch: Long): AgentRunIdentity {
            val runId = UUID.randomUUID().toString()
            var requestId: String
            do {
                requestId = UUID.randomUUID().toString()
            } while (requestId == runId)
            return AgentRunIdentity(runId = runId, requestId = requestId, ownerEpoch = ownerEpoch)
        }

        private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
    }
}
