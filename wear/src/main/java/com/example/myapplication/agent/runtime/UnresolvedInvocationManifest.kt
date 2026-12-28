package com.example.myapplication.agent.runtime

import java.security.MessageDigest
import java.util.Collections

/** The observation phase of an invocation that still needs reconciliation. */
enum class InvocationObservationPhase {
    REQUESTED,
    RESULT,
    UNKNOWN,
}

/**
 * Metadata-only evidence for one unresolved tool invocation.
 *
 * This deliberately has no prompt, arguments, output, credential, or payload field. It is
 * a value contract for the Runtime owner; persistence and Runtime wiring stay outside this
 * isolated type until the evidence cursor contract is frozen.
 */
data class UnresolvedInvocation(
    val runId: String,
    val requestId: String,
    val ownerEpoch: Long,
    val invocationId: String,
    val toolName: String,
    val phase: InvocationObservationPhase,
    val evidenceCursor: Long? = null,
    val detailCode: String? = null,
) {
    init {
        require(IDENTIFIER.matches(runId)) { "runId must be a bounded opaque identifier" }
        require(IDENTIFIER.matches(requestId)) { "requestId must be a bounded opaque identifier" }
        require(IDENTIFIER.matches(invocationId)) { "invocationId must be a bounded opaque identifier" }
        require(TOOL_NAME.matches(toolName)) { "toolName must be a bounded identifier" }
        require(ownerEpoch >= 0L) { "ownerEpoch must be non-negative" }
        require(evidenceCursor == null || evidenceCursor >= 0L) {
            "evidenceCursor must be non-negative"
        }
        require(detailCode == null || DETAIL_CODE.matches(detailCode)) {
            "detailCode must be a bounded identifier"
        }
    }

    companion object {
        private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        private val TOOL_NAME = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        private val DETAIL_CODE = Regex("^[A-Za-z0-9_.:-]{1,64}$")
    }
}

/**
 * Immutable, bounded metadata for one or more unresolved invocations from the same run.
 *
 * The constructor sorts and validates all rows before exposing the snapshot, so a failed
 * candidate never produces a partially populated manifest. [manifestRef] is deterministic
 * metadata only and is persisted by the Runtime checkpoint as a bounded
 * [manifestRef]. The manifest never authorizes replay; it only identifies the
 * unresolved set that still requires durable receipt reconciliation.
 */
class UnresolvedInvocationManifest private constructor(
    val runId: String,
    val requestId: String,
    val ownerEpoch: Long,
    entries: List<UnresolvedInvocation>,
) {
    val entries: List<UnresolvedInvocation> = Collections.unmodifiableList(
        entries.sortedBy { it.invocationId }.toList(),
    )
    val manifestRef: String = digest(canonicalBytes(runId, requestId, ownerEpoch, this.entries))

    init {
        require(this.entries.isNotEmpty()) { "unresolved manifest must contain at least one row" }
        require(this.entries.size <= MAX_ENTRIES) {
            "unresolved manifest exceeds $MAX_ENTRIES rows"
        }
        require(IDENTIFIER.matches(runId)) { "runId must be a bounded opaque identifier" }
        require(IDENTIFIER.matches(requestId)) { "requestId must be a bounded opaque identifier" }
        require(ownerEpoch >= 0L) { "ownerEpoch must be non-negative" }
        require(this.entries.all { it.runId == runId }) { "manifest rows must share runId" }
        require(this.entries.all { it.requestId == requestId }) { "manifest rows must share requestId" }
        require(this.entries.all { it.ownerEpoch == ownerEpoch }) {
            "manifest rows must share ownerEpoch"
        }
        require(this.entries.map { it.invocationId }.toSet().size == this.entries.size) {
            "manifest invocation IDs must be unique"
        }
    }

    companion object {
        const val MAX_ENTRIES = 8
        private val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")

        fun create(rows: Collection<UnresolvedInvocation>): UnresolvedInvocationManifest {
            require(rows.isNotEmpty()) { "unresolved manifest must contain at least one row" }
            require(rows.size <= MAX_ENTRIES) { "unresolved manifest exceeds $MAX_ENTRIES rows" }
            val first = rows.first()
            return UnresolvedInvocationManifest(
                runId = first.runId,
                requestId = first.requestId,
                ownerEpoch = first.ownerEpoch,
                entries = rows.toList(),
            )
        }

        private fun canonicalBytes(
            runId: String,
            requestId: String,
            ownerEpoch: Long,
            rows: List<UnresolvedInvocation>,
        ): ByteArray = buildString {
            append(runId).append('|').append(requestId).append('|').append(ownerEpoch)
            rows.forEach { row ->
                append('|').append(row.invocationId)
                    .append('|').append(row.toolName)
                    .append('|').append(row.phase.name)
                    .append('|').append(row.evidenceCursor ?: "")
                    .append('|').append(row.detailCode ?: "")
            }
        }.toByteArray(Charsets.UTF_8)

        private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }
}
