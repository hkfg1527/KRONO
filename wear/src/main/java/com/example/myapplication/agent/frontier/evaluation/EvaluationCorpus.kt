package com.example.myapplication.agent.frontier.evaluation

import com.example.myapplication.agent.frontier.candidate.CandidateManifest
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Collections

enum class EvaluationSplit {
    TRAIN,
    DEV,
    HOLDOUT,
}

/** Opaque index only; this type cannot carry prompts, conversations, credentials or fixture bodies. */
data class EvaluationCaseRef(
    val caseId: String,
    val leakageGroupId: String,
    val split: EvaluationSplit,
)

sealed interface EvaluationCorpusIssue {
    data object InvalidCandidateManifest : EvaluationCorpusIssue
    data object InvalidCorpusId : EvaluationCorpusIssue
    data class InvalidCaseId(val caseId: String) : EvaluationCorpusIssue
    data class InvalidLeakageGroupId(val leakageGroupId: String) : EvaluationCorpusIssue
    data class DuplicateCaseId(val caseId: String) : EvaluationCorpusIssue
    data class SplitLeakage(
        val leakageGroupId: String,
        val splits: Set<EvaluationSplit>,
    ) : EvaluationCorpusIssue
    data class EmptySplit(val split: EvaluationSplit) : EvaluationCorpusIssue
}

sealed interface EvaluationCorpusBuildResult {
    data class Valid(val corpus: EvaluationCorpus) : EvaluationCorpusBuildResult
    data class Invalid(val issues: List<EvaluationCorpusIssue>) : EvaluationCorpusBuildResult
}

/**
 * Immutable metadata-only corpus index pinned to one candidate manifest hash.
 * Case payloads are resolved only by a separate fake fixture runner and are never stored here.
 */
class EvaluationCorpus private constructor(
    val corpusId: String,
    val candidateManifestHash: String,
    val fixtureSetId: String,
    cases: Collection<EvaluationCaseRef>,
) {
    val cases: List<EvaluationCaseRef> = immutableList(cases)
    val contentHash: String = computeHash(corpusId, candidateManifestHash, fixtureSetId, this.cases)

    companion object {
        private val CORPUS_ID = Regex("^corpus_[a-z0-9][a-z0-9_-]{0,47}$")
        private val CASE_ID = Regex("^case_[a-z0-9][a-z0-9_-]{0,47}$")
        private val GROUP_ID = Regex("^group_[a-z0-9][a-z0-9_-]{0,47}$")
        private val SENSITIVE_MARKERS = Regex(
            "(?i)(sk-[a-z0-9]{16,}|AIza[0-9A-Za-z_-]{20,}|gh[pousr]_[A-Za-z0-9_]{20,}|bearer|password|api[-_]?key|secret|credential)",
        )

        fun create(
            candidateManifest: CandidateManifest,
            corpusId: String,
            cases: Collection<EvaluationCaseRef>,
        ): EvaluationCorpusBuildResult {
            val issues = mutableListOf<EvaluationCorpusIssue>()
            if (!candidateManifest.verifyContentHash()) {
                issues += EvaluationCorpusIssue.InvalidCandidateManifest
            }
            if (!isSafeOpaqueId(corpusId, CORPUS_ID)) issues += EvaluationCorpusIssue.InvalidCorpusId

            cases.sortedBy(EvaluationCaseRef::caseId).forEach { case ->
                if (!isSafeOpaqueId(case.caseId, CASE_ID)) {
                    issues += EvaluationCorpusIssue.InvalidCaseId(case.caseId)
                }
                if (!isSafeOpaqueId(case.leakageGroupId, GROUP_ID)) {
                    issues += EvaluationCorpusIssue.InvalidLeakageGroupId(case.leakageGroupId)
                }
            }
            cases.groupingBy(EvaluationCaseRef::caseId)
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .sorted()
                .forEach { issues += EvaluationCorpusIssue.DuplicateCaseId(it) }

            cases.groupBy(EvaluationCaseRef::leakageGroupId)
                .toSortedMap()
                .forEach { (groupId, groupCases) ->
                    val splits = EvaluationSplit.values().filterTo(LinkedHashSet()) { split ->
                        groupCases.any { it.split == split }
                    }
                    if (splits.size > 1) {
                        issues += EvaluationCorpusIssue.SplitLeakage(
                            leakageGroupId = groupId,
                            splits = immutableSet(splits),
                        )
                    }
                }
            EvaluationSplit.values().forEach { split ->
                if (cases.none { it.split == split }) issues += EvaluationCorpusIssue.EmptySplit(split)
            }

            if (issues.isNotEmpty()) {
                return EvaluationCorpusBuildResult.Invalid(immutableList(issues))
            }
            val stableCases = cases.sortedWith(
                compareBy<EvaluationCaseRef> { it.split.ordinal }.thenBy(EvaluationCaseRef::caseId),
            )
            return EvaluationCorpusBuildResult.Valid(
                EvaluationCorpus(
                    corpusId = corpusId,
                    candidateManifestHash = candidateManifest.immutableContentHash,
                    fixtureSetId = candidateManifest.fixtureSetId,
                    cases = stableCases,
                ),
            )
        }

        private fun isSafeOpaqueId(value: String, pattern: Regex): Boolean =
            pattern.matches(value) && !SENSITIVE_MARKERS.containsMatchIn(value)

        private fun computeHash(
            corpusId: String,
            manifestHash: String,
            fixtureSetId: String,
            cases: List<EvaluationCaseRef>,
        ): String {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { output ->
                output.writeString("KRONO-FRONTIER-EVALUATION-CORPUS")
                output.writeInt(1)
                output.writeString(corpusId)
                output.writeString(manifestHash)
                output.writeString(fixtureSetId)
                output.writeInt(cases.size)
                cases.forEach { case ->
                    output.writeString(case.caseId)
                    output.writeString(case.leakageGroupId)
                    output.writeString(case.split.name)
                }
            }
            return MessageDigest.getInstance("SHA-256")
                .digest(bytes.toByteArray())
                .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
        }

        private fun DataOutputStream.writeString(value: String) {
            val encoded = value.toByteArray(Charsets.UTF_8)
            writeInt(encoded.size)
            write(encoded)
        }
    }
}

private fun <T> immutableList(values: Collection<T>): List<T> =
    Collections.unmodifiableList(ArrayList(values))

private fun <T> immutableSet(values: Collection<T>): Set<T> =
    Collections.unmodifiableSet(LinkedHashSet(values))
