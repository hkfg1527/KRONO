package com.example.myapplication.agent.frontier.candidate

import com.example.myapplication.agent.profile.ExecutionProfile
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale

/** Typed, declarative modules a candidate may propose to change. No executable payload is accepted. */
enum class CandidateModule {
    SYSTEM_INSTRUCTION,
    CONTEXT_SELECTION,
    TOOL_RANKING,
    STOP_POLICY,
    PLAN_SELECTION,
    READ_ONLY_SUBAGENT_TOPOLOGY,
}

/** Pre-registered extension points only; manifests cannot declare new hook names or code. */
enum class CandidateHook {
    BEFORE_CONTEXT_PROJECTION,
    TOOL_CANDIDATE_RANKING,
    PLAN_CANDIDATE_RANKING,
    BEFORE_TERMINAL_DECISION,
}

enum class CandidateProvenance {
    FRONTIER_GENERATED,
    HUMAN_AUTHORED,
    IMPORTED_PRE_REGISTERED,
}

data class EngineCompatibility(
    val minApi: Int,
    val maxApi: Int,
) {
    init {
        require(minApi > 0) { "minApi must be positive" }
        require(maxApi >= minApi) { "maxApi must be >= minApi" }
    }
}

/** Candidate declarations are bounded by the v0.4 FRONTIER starting limits. */
data class CandidateResourceBudget(
    val maxModelAttempts: Int,
    val maxToolAttempts: Int,
    val maxParallelTools: Int,
    val maxCandidateBranches: Int,
    val maxSearchDepth: Int,
) {
    init {
        require(maxModelAttempts in 0..MAX_MODEL_ATTEMPTS) { "model attempt budget exceeds the FRONTIER cap" }
        require(maxToolAttempts in 0..MAX_TOOL_ATTEMPTS) { "tool attempt budget exceeds the FRONTIER cap" }
        require(maxParallelTools in 0..MAX_PARALLEL_TOOLS) { "parallel tool budget exceeds the FRONTIER cap" }
        require(maxCandidateBranches in 0..MAX_CANDIDATE_BRANCHES) { "candidate branch budget exceeds the FRONTIER cap" }
        require(maxSearchDepth in 0..MAX_SEARCH_DEPTH) { "search depth exceeds the FRONTIER cap" }
    }

    companion object {
        const val MAX_MODEL_ATTEMPTS = 192
        const val MAX_TOOL_ATTEMPTS = 128
        const val MAX_PARALLEL_TOOLS = 3
        const val MAX_CANDIDATE_BRANCHES = 3
        const val MAX_SEARCH_DEPTH = 2
    }
}

/**
 * Immutable description of a FRONTIER candidate.
 *
 * This is only metadata: policy source, prompts, scripts, credentials, personal conversation,
 * file paths, permissions and arbitrary payload fields are deliberately absent from the type.
 * Candidate execution, evaluation, approval and promotion are separate later-stage concerns.
 */
class CandidateManifest private constructor(
    val candidateId: String,
    val baseVersion: String,
    val policySchemaVersion: Int,
    val engineCompatibility: EngineCompatibility,
    intendedProfiles: Collection<ExecutionProfile>,
    changedModules: Collection<CandidateModule>,
    allowedHooks: Collection<CandidateHook>,
    dependencies: Collection<String>,
    conflicts: Collection<String>,
    val declaredResources: CandidateResourceBudget,
    val fixtureSetId: String,
    val verifierVersion: Int,
    val provenance: CandidateProvenance,
    val createdAtEpochMillis: Long,
    val immutableContentHash: String,
) {
    val intendedProfiles: List<ExecutionProfile> = immutableEnumList(intendedProfiles, "intendedProfiles")
    val changedModules: List<CandidateModule> = immutableEnumList(changedModules, "changedModules")
    val allowedHooks: List<CandidateHook> = immutableEnumList(allowedHooks, "allowedHooks")
    val dependencies: List<String> = immutableIdList(dependencies, POLICY_ID, "dependencies")
    val conflicts: List<String> = immutableIdList(conflicts, POLICY_ID, "conflicts")

    init {
        require(CANDIDATE_ID.matches(candidateId) && !looksSensitive(candidateId)) {
            "candidateId must be an opaque candidate identifier"
        }
        require(VERSION_ID.matches(baseVersion) && !looksSensitive(baseVersion)) {
            "baseVersion must be a safe version identifier"
        }
        require(policySchemaVersion > 0) { "policySchemaVersion must be positive" }
        require(this.intendedProfiles.isNotEmpty()) { "at least one intended profile is required" }
        require(this.changedModules.isNotEmpty()) { "at least one typed module must be declared" }
        require(this.dependencies.intersect(this.conflicts.toSet()).isEmpty()) {
            "the same policy cannot be both a dependency and a conflict"
        }
        require(FIXTURE_ID.matches(fixtureSetId) && !looksSensitive(fixtureSetId)) {
            "fixtureSetId must be a safe opaque fixture identifier"
        }
        require(verifierVersion > 0) { "verifierVersion must be positive" }
        require(createdAtEpochMillis > 0L) { "createdAtEpochMillis must be positive" }
        require(HASH.matches(immutableContentHash)) { "immutableContentHash must be lowercase SHA-256 hex" }
    }

    /** Recomputes the canonical hash so persisted data can be checked before it is trusted. */
    fun verifyContentHash(): Boolean = constantTimeEquals(
        immutableContentHash,
        computeHash(
            candidateId = candidateId,
            baseVersion = baseVersion,
            policySchemaVersion = policySchemaVersion,
            engineCompatibility = engineCompatibility,
            intendedProfiles = intendedProfiles,
            changedModules = changedModules,
            allowedHooks = allowedHooks,
            dependencies = dependencies,
            conflicts = conflicts,
            declaredResources = declaredResources,
            fixtureSetId = fixtureSetId,
            verifierVersion = verifierVersion,
            provenance = provenance,
            createdAtEpochMillis = createdAtEpochMillis,
        ),
    )

    override fun toString(): String =
        "CandidateManifest(candidateId=$candidateId, baseVersion=$baseVersion, hash=$immutableContentHash)"

    companion object {
        private val CANDIDATE_ID = Regex("^cand_[a-z0-9][a-z0-9_-]{3,43}$")
        private val POLICY_ID = Regex("^policy_[a-z0-9][a-z0-9._-]{0,47}$")
        private val FIXTURE_ID = Regex("^fixture_[a-z0-9][a-z0-9_-]{0,47}$")
        private val VERSION_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
        private val HASH = Regex("^[0-9a-f]{64}$")
        private val SENSITIVE_MARKERS = Regex(
            "(?i)(sk-[a-z0-9]{16,}|AIza[0-9A-Za-z_-]{20,}|gh[pousr]_[A-Za-z0-9_]{20,}|bearer|password|api[-_]?key|secret|credential)",
        )

        fun create(
            candidateId: String,
            baseVersion: String,
            policySchemaVersion: Int,
            engineCompatibility: EngineCompatibility,
            intendedProfiles: Collection<ExecutionProfile>,
            changedModules: Collection<CandidateModule>,
            allowedHooks: Collection<CandidateHook>,
            dependencies: Collection<String>,
            conflicts: Collection<String>,
            declaredResources: CandidateResourceBudget,
            fixtureSetId: String,
            verifierVersion: Int,
            provenance: CandidateProvenance,
            createdAtEpochMillis: Long,
        ): CandidateManifest {
            val profiles = immutableEnumList(intendedProfiles, "intendedProfiles")
            val modules = immutableEnumList(changedModules, "changedModules")
            val hooks = immutableEnumList(allowedHooks, "allowedHooks")
            val deps = immutableIdList(dependencies, POLICY_ID, "dependencies")
            val conflictsCopy = immutableIdList(conflicts, POLICY_ID, "conflicts")
            val contentHash = computeHash(
                candidateId = candidateId,
                baseVersion = baseVersion,
                policySchemaVersion = policySchemaVersion,
                engineCompatibility = engineCompatibility,
                intendedProfiles = profiles,
                changedModules = modules,
                allowedHooks = hooks,
                dependencies = deps,
                conflicts = conflictsCopy,
                declaredResources = declaredResources,
                fixtureSetId = fixtureSetId,
                verifierVersion = verifierVersion,
                provenance = provenance,
                createdAtEpochMillis = createdAtEpochMillis,
            )
            return CandidateManifest(
                candidateId,
                baseVersion,
                policySchemaVersion,
                engineCompatibility,
                profiles,
                modules,
                hooks,
                deps,
                conflictsCopy,
                declaredResources,
                fixtureSetId,
                verifierVersion,
                provenance,
                createdAtEpochMillis,
                contentHash,
            )
        }

        /** Rebuilds persisted declarations and rejects any hash mismatch. */
        fun restore(
            candidateId: String,
            baseVersion: String,
            policySchemaVersion: Int,
            engineCompatibility: EngineCompatibility,
            intendedProfiles: Collection<ExecutionProfile>,
            changedModules: Collection<CandidateModule>,
            allowedHooks: Collection<CandidateHook>,
            dependencies: Collection<String>,
            conflicts: Collection<String>,
            declaredResources: CandidateResourceBudget,
            fixtureSetId: String,
            verifierVersion: Int,
            provenance: CandidateProvenance,
            createdAtEpochMillis: Long,
            immutableContentHash: String,
        ): CandidateManifest {
            val calculated = create(
                candidateId,
                baseVersion,
                policySchemaVersion,
                engineCompatibility,
                intendedProfiles,
                changedModules,
                allowedHooks,
                dependencies,
                conflicts,
                declaredResources,
                fixtureSetId,
                verifierVersion,
                provenance,
                createdAtEpochMillis,
            )
            require(constantTimeEquals(immutableContentHash, calculated.immutableContentHash)) {
                "persisted candidate hash does not match its content"
            }
            return calculated
        }

        private inline fun <reified T : Enum<T>> immutableEnumList(values: Collection<T>, field: String): List<T> {
            require(values.size == values.toSet().size) { "$field must not contain duplicate values" }
            return Collections.unmodifiableList(values.sortedBy { it.name })
        }

        private fun immutableIdList(values: Collection<String>, pattern: Regex, field: String): List<String> {
            require(values.size == values.toSet().size) { "$field must not contain duplicate values" }
            values.forEach { value ->
                require(pattern.matches(value) && !looksSensitive(value)) {
                    "$field must contain only pre-registered opaque identifiers"
                }
            }
            return Collections.unmodifiableList(values.sorted())
        }

        private fun looksSensitive(value: String): Boolean = SENSITIVE_MARKERS.containsMatchIn(value)

        private fun computeHash(
            candidateId: String,
            baseVersion: String,
            policySchemaVersion: Int,
            engineCompatibility: EngineCompatibility,
            intendedProfiles: List<ExecutionProfile>,
            changedModules: List<CandidateModule>,
            allowedHooks: List<CandidateHook>,
            dependencies: List<String>,
            conflicts: List<String>,
            declaredResources: CandidateResourceBudget,
            fixtureSetId: String,
            verifierVersion: Int,
            provenance: CandidateProvenance,
            createdAtEpochMillis: Long,
        ): String {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                out.writeString("KRONO-FRONTIER-CANDIDATE")
                out.writeInt(1) // canonical encoding version
                out.writeString(candidateId)
                out.writeString(baseVersion)
                out.writeInt(policySchemaVersion)
                out.writeInt(engineCompatibility.minApi)
                out.writeInt(engineCompatibility.maxApi)
                out.writeEnumNames(intendedProfiles.map { it.name })
                out.writeEnumNames(changedModules.map { it.name })
                out.writeEnumNames(allowedHooks.map { it.name })
                out.writeStrings(dependencies)
                out.writeStrings(conflicts)
                out.writeInt(declaredResources.maxModelAttempts)
                out.writeInt(declaredResources.maxToolAttempts)
                out.writeInt(declaredResources.maxParallelTools)
                out.writeInt(declaredResources.maxCandidateBranches)
                out.writeInt(declaredResources.maxSearchDepth)
                out.writeString(fixtureSetId)
                out.writeInt(verifierVersion)
                out.writeString(provenance.name)
                out.writeLong(createdAtEpochMillis)
            }
            return MessageDigest.getInstance("SHA-256")
                .digest(bytes.toByteArray())
                .joinToString(separator = "") { byte -> "%02x".format(Locale.ROOT, byte.toInt() and 0xff) }
        }

        private fun DataOutputStream.writeString(value: String) {
            val encoded = value.toByteArray(Charsets.UTF_8)
            writeInt(encoded.size)
            write(encoded)
        }

        private fun DataOutputStream.writeStrings(values: List<String>) {
            writeInt(values.size)
            values.forEach { value -> writeString(value) }
        }

        private fun DataOutputStream.writeEnumNames(values: List<String>) = writeStrings(values.sorted())

        private fun constantTimeEquals(left: String, right: String): Boolean = MessageDigest.isEqual(
            left.toByteArray(Charsets.US_ASCII),
            right.toByteArray(Charsets.US_ASCII),
        )
    }
}
