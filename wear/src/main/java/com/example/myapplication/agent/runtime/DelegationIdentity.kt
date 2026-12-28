package com.example.myapplication.agent.runtime

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** Stable opaque identity for one nested-agent delegation edge. */
data class DelegationIdentity(
    val delegationId: String,
    val parentInvocationId: String,
) {
    init {
        require(IDENTIFIER.matches(delegationId)) { "delegationId must be bounded" }
        require(IDENTIFIER.matches(parentInvocationId)) { "parentInvocationId must be bounded" }
    }

    companion object {
        private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")

        fun create(runId: String, parentInvocationId: String): DelegationIdentity {
            require(IDENTIFIER.matches(runId)) { "runId must be bounded" }
            require(IDENTIFIER.matches(parentInvocationId)) { "parentInvocationId must be bounded" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("krono-delegation-v1\u0000$runId\u0000$parentInvocationId".toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return DelegationIdentity("del1_$digest", parentInvocationId)
        }
    }
}
