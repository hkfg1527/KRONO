package com.example.myapplication.agent.runtime

import java.security.MessageDigest
import java.util.Locale

/** Result of scrubbing secrets from a single string. */
data class RedactionResult(
    val text: String,
    val redactionCount: Int,
    val truncated: Boolean,
)

/**
 * Lightweight, shareable trace step input compatible with [HarnessEvent] and higher-level
 * runtime records. Prompts, raw tool arguments, and credentials must never be passed as
 * unredacted payload expectations; every text field is still scrubbed defensively.
 */
data class TraceStep(
    val sequence: Long,
    val kind: HarnessEventKind,
    val timestampMs: Long,
    val stopReason: HarnessStopReason? = null,
    val toolName: String? = null,
    val detailCode: String? = null,
    val toolOutcome: HarnessToolOutcome? = null,
    val invocationId: String? = null,
    val summary: String? = null,
    val isRetry: Boolean = false,
)

/** Bounded, secret-scrubbed step inside a [RedactedTrace]. */
data class RedactedTraceStep(
    val sequence: Long,
    val offsetMs: Long,
    val kind: HarnessEventKind,
    val stopReason: HarnessStopReason? = null,
    val toolName: String? = null,
    val detailCode: String? = null,
    val toolOutcome: HarnessToolOutcome? = null,
    val invocationRef: String? = null,
    val summary: String? = null,
    val isRetry: Boolean = false,
)

/** Bounded, secret-scrubbed trace snapshot suitable for sharing and offline diffing. */
data class RedactedTrace(
    val traceId: String,
    val steps: List<RedactedTraceStep>,
    val totalSteps: Int,
    val truncatedStepCount: Int,
    val durationMs: Long,
    val retryCount: Int,
    val terminalKind: HarnessEventKind?,
    val terminalStopReason: HarnessStopReason?,
    val toolNames: List<String>,
    val outcomeCounts: Map<HarnessToolOutcome, Int>,
    val redactionCount: Int,
    val truncated: Boolean,
)

/** Change in terminal stop reason between baseline and candidate traces. */
data class StopReasonChange(
    val from: HarnessStopReason?,
    val to: HarnessStopReason?,
) {
    fun format(): String = "${from?.name ?: "NONE"} -> ${to?.name ?: "NONE"}"
}

/** Exact count delta for one [HarnessToolOutcome]. */
data class OutcomeDelta(
    val outcome: HarnessToolOutcome,
    val baselineCount: Int,
    val candidateCount: Int,
    val delta: Int,
)

/** Deterministic regression signals surfaced by [TraceReplayDiff.diffTraces]. */
enum class TraceRegressionFlag {
    NEW_FAILURE,
    STOP_REASON_REGRESSED,
    EXTRA_RETRIES,
    ADDED_DESTRUCTIVE_OR_WRITE_TOOL,
    NEW_UNKNOWN_TOOL_OUTCOME,
    NEW_DECLINED_TOOL_OUTCOME,
    MISSING_TERMINAL_EVENT,
}

/** Exact delta report comparing a baseline [RedactedTrace] to a candidate [RedactedTrace]. */
data class TraceDiff(
    val baselineTraceId: String,
    val candidateTraceId: String,
    val stepDelta: Int,
    val durationDeltaMs: Long,
    val retryDelta: Int,
    val addedTools: List<String>,
    val removedTools: List<String>,
    val stopReasonChanged: StopReasonChange?,
    val outcomeDeltas: List<OutcomeDelta>,
    val regressionFlags: List<TraceRegressionFlag>,
    val destructiveOrWriteToolsAdded: List<String>,
)

/**
 * Pure-Kotlin secret scrubber, bounded replay formatter (#67), and deterministic
 * trace diff calculator (#68).
 */
object TraceReplayDiff {
    const val DEFAULT_MAX_STEPS = 200
    const val DEFAULT_MAX_LINE_CHARS = 160
    const val DEFAULT_MAX_MARKDOWN_CHARS = 8_192
    const val MAX_TRACE_ID_CHARS = 64

    private const val DUPLICATE_CALL_DETAIL = "duplicate_call"
    private const val TRUNCATION_SUFFIX = "…[truncated]"
    private const val MARKDOWN_TRUNCATION_SUFFIX = "\n...[output truncated]"

    private val NON_TOOL_DETAIL_CODES = setOf(
        "duplicate_call",
        "tool_result_unknown",
        "completed",
        "failed",
        "cancelled",
        "error",
        "budget_exhausted",
        "duplicate_spin",
        "execution_in_progress",
        "invalid_image_attachment",
        "missing_api_key",
        "model_request_failed",
        "model_cancelled",
        "tool_cancelled",
        "approval_cancelled",
        "tool_budget_exceeded",
    )

    private val DESTRUCTIVE_OR_WRITE_EXACT_TOOLS = setOf(
        "shell",
        "run_shell",
        "root_shell",
        "root_diagnose",
        "shizuku_shell",
        "workspace_script",
        "write_file",
        "edit_file",
        "delete_file",
        "remove_file",
        "create_calendar_event",
        "set_alarm",
        "start_timer",
        "copy_to_clipboard",
        "clipboard",
        "rm",
        "mv",
        "chmod",
        "chown",
        "exec",
        "execute",
        "install_app",
        "uninstall_app",
        "send_message",
        "send_email",
        "http_post",
        "http_put",
        "http_delete",
        "reset",
        "wipe",
        "clear_data",
        "reboot",
        "shutdown",
        "factory_reset",
    )

    private val DESTRUCTIVE_OR_WRITE_PREFIXES = listOf(
        "write_",
        "delete_",
        "remove_",
        "rm_",
        "edit_",
        "modify_",
        "update_",
        "create_",
        "drop_",
        "wipe_",
        "exec_",
        "run_",
        "root_",
        "shizuku_",
        "shell_",
        "install_",
        "uninstall_",
        "send_",
        "post_",
        "put_",
        "patch_",
        "kill_",
        "stop_",
        "clear_",
        "reset_",
        "format_",
        "set_",
    )

    private val CONTROL_CHARS = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")
    private val LINE_BREAKS = Regex("[\\r\\n]+")
    private val BEARER_TOKEN = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{6,}")
    private val BASIC_AUTH = Regex("(?i)\\bBasic\\s+[A-Za-z0-9+/=]{8,}")
    private val KNOWN_API_KEYS = Regex(
        "\\b(?:sk-[A-Za-z0-9_-]{12,}|AIza[0-9A-Za-z_-]{20,}|gh[pousr]_[A-Za-z0-9_]{16,}|AKIA[0-9A-Z]{16})\\b",
    )
    private val KV_SECRET = Regex(
        "(?i)(\"?(?:api[-_]?key|access[-_]?token|refresh[-_]?token|auth[-_]?token|id[-_]?token|" +
            "secret[-_]?key|client[-_]?secret|password|passwd|pwd|passcode|pin|access[-_]?code|" +
            "verification[-_]?code|otp|token|secret)\"?\\s*[:=]\\s*)" +
            "(\"[^\"]*\"|'[^']*'|[^\\s,;&}\"']+)",
    )
    private val ZH_SECRET = Regex(
        "(验证码|访问码|密码|口令|密钥)(\\s*[=:：]?\\s*)([^\\s,，;；\"']+)",
    )
    private val BASE64_CANDIDATE = Regex("[A-Za-z0-9+/=_-]{32,}")

    /** Convert metadata-only [HarnessEvent] records into a bounded, scrubbed [RedactedTrace]. */
    fun redactEvents(
        traceId: String,
        events: List<HarnessEvent>,
        maxSteps: Int = DEFAULT_MAX_STEPS,
        maxLineChars: Int = DEFAULT_MAX_LINE_CHARS,
    ): RedactedTrace {
        val steps = events.map { event ->
            val inferredTool = if (
                event.kind == HarnessEventKind.TOOL_REQUESTED ||
                event.kind == HarnessEventKind.TOOL_RESULT_RECORDED
            ) {
                event.detailCode?.takeIf { it !in NON_TOOL_DETAIL_CODES }
            } else {
                null
            }
            TraceStep(
                sequence = event.sequence,
                kind = event.kind,
                timestampMs = event.timestampMs,
                stopReason = event.stopReason,
                toolName = inferredTool,
                detailCode = event.detailCode,
                toolOutcome = event.toolOutcome,
                invocationId = event.invocationId,
            )
        }
        return redactSteps(traceId, steps, maxSteps, maxLineChars)
    }

    /** Convert [TraceStep] records into a bounded, secret-scrubbed [RedactedTrace]. */
    fun redactSteps(
        traceId: String,
        steps: List<TraceStep>,
        maxSteps: Int = DEFAULT_MAX_STEPS,
        maxLineChars: Int = DEFAULT_MAX_LINE_CHARS,
    ): RedactedTrace {
        require(maxSteps > 0) { "maxSteps must be positive" }
        require(maxLineChars >= 32) { "maxLineChars must be at least 32" }

        var redactions = 0
        var anyTruncated = false

        val idResult = redactSecrets(traceId.ifBlank { "trace" }, MAX_TRACE_ID_CHARS)
        redactions += idResult.redactionCount
        if (idResult.truncated) anyTruncated = true

        val ordered = steps.sortedBy { it.sequence }
        val baseTimeMs = ordered.firstOrNull()?.timestampMs ?: 0L
        val lastTimeMs = ordered.maxOfOrNull { it.timestampMs } ?: baseTimeMs
        val durationMs = (lastTimeMs - baseTimeMs).coerceAtLeast(0L)

        var retryCount = 0
        val seenRequestedInvocations = HashSet<String>()
        val failedToolsPendingRetry = HashSet<String>()
        val toolNamesSet = linkedSetOf<String>()
        val outcomeCounts = linkedMapOf<HarnessToolOutcome, Int>()
        val redactedSteps = ArrayList<RedactedTraceStep>(minOf(ordered.size, maxSteps))

        for (step in ordered) {
            val isToolEvent = step.kind == HarnessEventKind.TOOL_REQUESTED ||
                step.kind == HarnessEventKind.TOOL_RESULT_RECORDED
            val rawTool = step.toolName?.takeIf { it.isNotBlank() }
                ?: if (isToolEvent) step.detailCode?.takeIf { it !in NON_TOOL_DETAIL_CODES } else null
            val toolKey = rawTool?.trim()?.lowercase(Locale.ROOT)
            val detailLower = step.detailCode?.trim()?.lowercase(Locale.ROOT)

            val detectedRetry = step.isRetry ||
                detailLower == DUPLICATE_CALL_DETAIL ||
                (detailLower != null && detailLower.contains("retry")) ||
                (step.kind == HarnessEventKind.TOOL_REQUESTED &&
                    step.invocationId != null &&
                    !seenRequestedInvocations.add(step.invocationId)) ||
                (step.kind == HarnessEventKind.TOOL_REQUESTED &&
                    toolKey != null &&
                    toolKey in failedToolsPendingRetry)

            if (detectedRetry) retryCount++

            if (step.kind == HarnessEventKind.TOOL_RESULT_RECORDED && toolKey != null) {
                when (step.toolOutcome) {
                    HarnessToolOutcome.FAILED -> failedToolsPendingRetry += toolKey
                    HarnessToolOutcome.REPORTED_OK -> failedToolsPendingRetry.remove(toolKey)
                    else -> Unit
                }
            } else if (step.kind == HarnessEventKind.TASK_STOPPED || step.kind == HarnessEventKind.TASK_FAILED) {
                failedToolsPendingRetry.clear()
            }

            if (step.toolOutcome != null) {
                outcomeCounts[step.toolOutcome] = (outcomeCounts[step.toolOutcome] ?: 0) + 1
            }

            val cleanTool = rawTool?.let {
                val scrubbed = redactSecrets(it, maxLineChars)
                redactions += scrubbed.redactionCount
                if (scrubbed.truncated) anyTruncated = true
                scrubbed.text
            }
            if (cleanTool != null && cleanTool.isNotBlank() && isToolEvent) {
                toolNamesSet += cleanTool
            }

            if (redactedSteps.size < maxSteps) {
                val cleanDetail = step.detailCode?.let {
                    val scrubbed = redactSecrets(it, maxLineChars)
                    redactions += scrubbed.redactionCount
                    if (scrubbed.truncated) anyTruncated = true
                    scrubbed.text
                }
                val cleanSummary = step.summary?.let {
                    val scrubbed = redactSecrets(it, maxLineChars)
                    redactions += scrubbed.redactionCount
                    if (scrubbed.truncated) anyTruncated = true
                    scrubbed.text
                }
                val invocationRef = step.invocationId?.takeIf { it.isNotBlank() }?.let(::opaqueRef)
                redactedSteps += RedactedTraceStep(
                    sequence = step.sequence,
                    offsetMs = (step.timestampMs - baseTimeMs).coerceAtLeast(0L),
                    kind = step.kind,
                    stopReason = step.stopReason,
                    toolName = cleanTool,
                    detailCode = cleanDetail,
                    toolOutcome = step.toolOutcome,
                    invocationRef = invocationRef,
                    summary = cleanSummary,
                    isRetry = detectedRetry,
                )
            }
        }

        val truncatedStepCount = (ordered.size - redactedSteps.size).coerceAtLeast(0)
        if (truncatedStepCount > 0) anyTruncated = true

        val terminal = ordered.lastOrNull {
            it.kind == HarnessEventKind.TASK_STOPPED || it.kind == HarnessEventKind.TASK_FAILED
        }

        return RedactedTrace(
            traceId = idResult.text,
            steps = redactedSteps,
            totalSteps = ordered.size,
            truncatedStepCount = truncatedStepCount,
            durationMs = durationMs,
            retryCount = retryCount,
            terminalKind = terminal?.kind,
            terminalStopReason = terminal?.stopReason,
            toolNames = toolNamesSet.sorted(),
            outcomeCounts = outcomeCounts.toMap(),
            redactionCount = redactions,
            truncated = anyTruncated,
        )
    }

    /** Compute exact structural, tool, outcome, and regression deltas between two traces. */
    fun diffTraces(baseline: RedactedTrace, candidate: RedactedTrace): TraceDiff {
        val stepDelta = candidate.totalSteps - baseline.totalSteps
        val durationDeltaMs = candidate.durationMs - baseline.durationMs
        val retryDelta = candidate.retryCount - baseline.retryCount

        val baselineTools = baseline.toolNames.toSet()
        val candidateTools = candidate.toolNames.toSet()
        val addedTools = (candidateTools - baselineTools).sorted()
        val removedTools = (baselineTools - candidateTools).sorted()
        val destructiveOrWriteToolsAdded = addedTools.filter(::isWriteOrDestructiveTool)

        val stopReasonChanged = if (baseline.terminalStopReason != candidate.terminalStopReason) {
            StopReasonChange(baseline.terminalStopReason, candidate.terminalStopReason)
        } else {
            null
        }

        val outcomeDeltas = HarnessToolOutcome.entries.mapNotNull { outcome ->
            val before = baseline.outcomeCounts[outcome] ?: 0
            val after = candidate.outcomeCounts[outcome] ?: 0
            val delta = after - before
            if (delta != 0) OutcomeDelta(outcome, before, after, delta) else null
        }

        val baselineFailed = baseline.outcomeCounts[HarnessToolOutcome.FAILED] ?: 0
        val candidateFailed = candidate.outcomeCounts[HarnessToolOutcome.FAILED] ?: 0
        val baselineUnknown = baseline.outcomeCounts[HarnessToolOutcome.UNKNOWN] ?: 0
        val candidateUnknown = candidate.outcomeCounts[HarnessToolOutcome.UNKNOWN] ?: 0
        val baselineDeclined = baseline.outcomeCounts[HarnessToolOutcome.DECLINED] ?: 0
        val candidateDeclined = candidate.outcomeCounts[HarnessToolOutcome.DECLINED] ?: 0

        val regressionFlags = buildList {
            if ((candidate.terminalKind == HarnessEventKind.TASK_FAILED &&
                    baseline.terminalKind != HarnessEventKind.TASK_FAILED) ||
                candidateFailed > baselineFailed
            ) {
                add(TraceRegressionFlag.NEW_FAILURE)
            }
            val severeStopReasons = setOf(
                HarnessStopReason.ERROR,
                HarnessStopReason.RECOVERY_REQUIRED,
                HarnessStopReason.DUPLICATE_SPIN,
            )
            val completedRegressed = baseline.terminalStopReason == HarnessStopReason.COMPLETED &&
                candidate.terminalStopReason != null &&
                candidate.terminalStopReason != HarnessStopReason.COMPLETED
            val severeStopAdded = candidate.terminalStopReason in severeStopReasons &&
                baseline.terminalStopReason != candidate.terminalStopReason
            if (completedRegressed || severeStopAdded) {
                add(TraceRegressionFlag.STOP_REASON_REGRESSED)
            }
            if (retryDelta > 0) add(TraceRegressionFlag.EXTRA_RETRIES)
            if (destructiveOrWriteToolsAdded.isNotEmpty()) {
                add(TraceRegressionFlag.ADDED_DESTRUCTIVE_OR_WRITE_TOOL)
            }
            if (candidateUnknown > baselineUnknown) {
                add(TraceRegressionFlag.NEW_UNKNOWN_TOOL_OUTCOME)
            }
            if (candidateDeclined > baselineDeclined) {
                add(TraceRegressionFlag.NEW_DECLINED_TOOL_OUTCOME)
            }
            if (baseline.terminalKind != null && candidate.terminalKind == null) {
                add(TraceRegressionFlag.MISSING_TERMINAL_EVENT)
            }
        }

        return TraceDiff(
            baselineTraceId = baseline.traceId,
            candidateTraceId = candidate.traceId,
            stepDelta = stepDelta,
            durationDeltaMs = durationDeltaMs,
            retryDelta = retryDelta,
            addedTools = addedTools,
            removedTools = removedTools,
            stopReasonChanged = stopReasonChanged,
            outcomeDeltas = outcomeDeltas,
            regressionFlags = regressionFlags,
            destructiveOrWriteToolsAdded = destructiveOrWriteToolsAdded,
        )
    }

    /** Format a [RedactedTrace] as a bounded, human-readable Markdown timeline. */
    fun formatMarkdown(
        trace: RedactedTrace,
        maxTotalChars: Int = DEFAULT_MAX_MARKDOWN_CHARS,
    ): String {
        require(maxTotalChars >= 128) { "maxTotalChars must be at least 128" }
        val text = buildString {
            append("# Trace ").append(trace.traceId).append('\n')
            append("- Steps: ").append(trace.totalSteps)
            if (trace.truncatedStepCount > 0) {
                append(" (shown ").append(trace.steps.size)
                    .append(", omitted ").append(trace.truncatedStepCount).append(')')
            }
            append('\n')
            append("- Duration: ").append(trace.durationMs).append(" ms\n")
            append("- Retries: ").append(trace.retryCount).append('\n')
            append("- Terminal: ").append(trace.terminalKind?.name ?: "NONE")
                .append(" / ").append(trace.terminalStopReason?.name ?: "NONE").append('\n')
            append("- Redactions: ").append(trace.redactionCount).append('\n')
            if (trace.toolNames.isNotEmpty()) {
                append("- Tools: ").append(trace.toolNames.joinToString(", ")).append('\n')
            }
            append("\n## Timeline\n")
            if (trace.steps.isEmpty()) {
                append("- (no steps)\n")
            } else {
                for (step in trace.steps) {
                    append("- #").append(step.sequence)
                        .append(" [+").append(step.offsetMs).append("ms] ")
                        .append(step.kind.name)
                    if (step.toolName != null) append(" tool=").append(step.toolName)
                    if (step.toolOutcome != null) append(" outcome=").append(step.toolOutcome.name)
                    if (step.stopReason != null) append(" stop=").append(step.stopReason.name)
                    if (step.detailCode != null && step.detailCode != step.toolName) {
                        append(" detail=").append(step.detailCode)
                    }
                    if (step.invocationRef != null) append(" ref=").append(step.invocationRef)
                    if (step.isRetry) append(" [retry]")
                    if (!step.summary.isNullOrBlank()) append(" — ").append(step.summary)
                    append('\n')
                }
            }
        }
        return clampTotal(text, maxTotalChars)
    }

    /** Format a [TraceDiff] as a bounded, human-readable Markdown summary. */
    fun formatDiffMarkdown(
        diff: TraceDiff,
        maxTotalChars: Int = DEFAULT_MAX_MARKDOWN_CHARS,
    ): String {
        require(maxTotalChars >= 128) { "maxTotalChars must be at least 128" }
        val text = buildString {
            append("# Trace Diff: ").append(diff.baselineTraceId)
                .append(" -> ").append(diff.candidateTraceId).append('\n')
            append("- Step delta: ").append(signed(diff.stepDelta)).append('\n')
            append("- Duration delta: ").append(signed(diff.durationDeltaMs)).append(" ms\n")
            append("- Retry delta: ").append(signed(diff.retryDelta)).append('\n')
            append("- Stop reason: ")
                .append(diff.stopReasonChanged?.format() ?: "unchanged").append('\n')
            append("- Added tools: ")
                .append(if (diff.addedTools.isEmpty()) "none" else diff.addedTools.joinToString(", "))
                .append('\n')
            append("- Removed tools: ")
                .append(if (diff.removedTools.isEmpty()) "none" else diff.removedTools.joinToString(", "))
                .append('\n')
            if (diff.outcomeDeltas.isNotEmpty()) {
                append("- Outcome deltas: ")
                    .append(
                        diff.outcomeDeltas.joinToString(", ") {
                            "${it.outcome.name} ${it.baselineCount}->${it.candidateCount} (${signed(it.delta)})"
                        },
                    )
                    .append('\n')
            }
            if (diff.destructiveOrWriteToolsAdded.isNotEmpty()) {
                append("- Destructive/write tools added: ")
                    .append(diff.destructiveOrWriteToolsAdded.joinToString(", ")).append('\n')
            }
            append("- Regressions: ")
                .append(
                    if (diff.regressionFlags.isEmpty()) "none"
                    else diff.regressionFlags.joinToString(", ") { it.name },
                )
                .append('\n')
        }
        return clampTotal(text, maxTotalChars)
    }

    /**
     * Scrub Bearer/Basic tokens, API keys, key=value credentials, labeled codes, and
     * high-entropy base64-like blobs, then normalize to a single bounded line.
     */
    fun redactSecrets(raw: String, maxLength: Int = DEFAULT_MAX_LINE_CHARS): RedactionResult {
        require(maxLength >= 16) { "maxLength must be at least 16" }
        var count = 0
        var current = CONTROL_CHARS.replace(raw, "").let { LINE_BREAKS.replace(it, " ") }.trim()

        BEARER_TOKEN.findAll(current).count().let { hits ->
            if (hits > 0) {
                count += hits
                current = BEARER_TOKEN.replace(current, "Bearer [REDACTED_TOKEN]")
            }
        }
        BASIC_AUTH.findAll(current).count().let { hits ->
            if (hits > 0) {
                count += hits
                current = BASIC_AUTH.replace(current, "Basic [REDACTED_TOKEN]")
            }
        }
        KNOWN_API_KEYS.findAll(current).count().let { hits ->
            if (hits > 0) {
                count += hits
                current = KNOWN_API_KEYS.replace(current, "[REDACTED_KEY]")
            }
        }
        current = KV_SECRET.replace(current) { match ->
            if (match.groupValues[2].contains("[REDACTED")) {
                match.value
            } else {
                count++
                "${match.groupValues[1]}[REDACTED]"
            }
        }
        current = ZH_SECRET.replace(current) { match ->
            if (match.groupValues[3].contains("[REDACTED")) {
                match.value
            } else {
                count++
                "${match.groupValues[1]}${match.groupValues[2]}[REDACTED]"
            }
        }
        current = BASE64_CANDIDATE.replace(current) { match ->
            val token = match.value
            if (looksLikeBase64Secret(token)) {
                count++
                "[REDACTED_BASE64]"
            } else {
                token
            }
        }

        val truncated = current.length > maxLength
        val bounded = if (truncated) {
            val keep = (maxLength - TRUNCATION_SUFFIX.length).coerceAtLeast(1)
            current.take(keep) + TRUNCATION_SUFFIX
        } else {
            current
        }
        return RedactionResult(bounded, count, truncated)
    }

    /** Conservative check identifying shell, root, write, delete, and side-effecting tool names. */
    fun isWriteOrDestructiveTool(toolName: String): Boolean {
        val raw = toolName.trim().lowercase(Locale.ROOT)
        if (raw.isEmpty()) return false
        val stripped = raw.substringAfterLast(':').substringAfterLast("__")
        if (raw in DESTRUCTIVE_OR_WRITE_EXACT_TOOLS || stripped in DESTRUCTIVE_OR_WRITE_EXACT_TOOLS) {
            return true
        }
        return DESTRUCTIVE_OR_WRITE_PREFIXES.any { prefix ->
            raw.startsWith(prefix) || stripped.startsWith(prefix)
        }
    }

    private fun looksLikeBase64Secret(token: String): Boolean {
        if (token.length < 32) return false
        val hasBase64Punct = token.indexOf('+') >= 0 || token.indexOf('/') >= 0 || token.indexOf('=') >= 0
        if (hasBase64Punct) return true
        val hasUpper = token.any { it in 'A'..'Z' }
        val hasLower = token.any { it in 'a'..'z' }
        val hasDigit = token.any { it in '0'..'9' }
        return hasDigit && ((hasUpper && hasLower) || token.length >= 44)
    }

    private fun opaqueRef(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .take(6)
            .joinToString("") { byte -> "%02x".format(Locale.ROOT, byte.toInt() and 0xff) }
        return "ref_$digest"
    }

    private fun clampTotal(text: String, maxTotalChars: Int): String = if (text.length <= maxTotalChars) {
        text
    } else {
        val keep = (maxTotalChars - MARKDOWN_TRUNCATION_SUFFIX.length).coerceAtLeast(1)
        text.take(keep) + MARKDOWN_TRUNCATION_SUFFIX
    }

    private fun signed(value: Int): String = if (value > 0) "+$value" else value.toString()

    private fun signed(value: Long): String = if (value > 0L) "+$value" else value.toString()
}
