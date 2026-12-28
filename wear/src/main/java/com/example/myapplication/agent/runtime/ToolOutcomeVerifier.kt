package com.example.myapplication.agent.runtime

import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale

/** Conservative lifecycle stage observed from a tool's structured receipt. */
enum class ToolOutcomeStage(val wire: String) {
    REQUESTED("requested"),
    OPENED("opened"),
    ACCEPTED("accepted"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    UNSUPPORTED("unsupported"),
    UNKNOWN("unknown"),
}

/** Normalized verification verdict without retaining user payloads or arguments. */
data class ToolOutcomeAssessment(
    val toolName: String,
    val stage: ToolOutcomeStage,
    val verified: Boolean,
    val reason: String,
)

/**
 * Classifies real JSON tool receipts conservatively so intermediate UI launches,
 * unverified intents, truncated outputs, and non-guaranteed reminders are never
 * mistaken for verified completion.
 */
object ToolOutcomeVerifier {
    const val FIELD_OUTCOME_STAGE = "outcome_stage"
    const val FIELD_OUTCOME_VERIFIED = "outcome_verified"

    private const val BINARY_OUTPUT_MARKER = "[partial output:"
    private const val TRUNCATED_PREVIEW_MARKER = "[partial preview; not proof of tool success]"

    private val UNKNOWN_ERROR_TYPES = setOf(
        "tool_result_unknown",
        "tool_audit_unavailable",
        "reconciliation_required",
    )

    private val UNSUPPORTED_ERROR_TYPES = setOf(
        "unsupported",
        "alarm_app_unavailable",
        "timer_app_unavailable",
        "calendar_app_unavailable",
        "hosted_search_unavailable",
        "ui_unavailable",
        "root_unavailable",
        "privilege_unavailable",
        "clipboard_unavailable",
        "memory_unavailable",
        "storage_unavailable",
        "mcp_disabled",
    )

    private val FAILED_STATUSES = setOf(
        "error",
        "failed",
        "rejected",
        "declined",
        "killed",
    )

    private val SUCCESS_STATUSES = setOf(
        "success",
        "completed",
        "ok",
    )

    private val SHELL_TOOLS = setOf(
        "shell",
        "run_shell",
        "root_diagnose",
        "workspace_script",
    )

    private val UI_OPEN_TOOLS = setOf(
        "create_calendar_event",
        "calendar_view",
        "clock_view",
        "watch_settings",
        "open_calendar",
        "open_settings",
        "app_launch",
    )

    private val UI_REQUEST_TOOLS = setOf(
        "set_alarm",
        "start_timer",
        "vibrate_device",
    )

    private val WEB_TOOLS = setOf(
        "web_search",
        "provider_web_search",
        "web_fetch",
        "read_page",
    )

    private val CLIPBOARD_TOOLS = setOf(
        "copy_to_clipboard",
        "clipboard",
    )

    fun assess(toolName: String, rawOutput: String): ToolOutcomeAssessment {
        if (rawOutput.isBlank()) {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "empty_output")
        }
        val trimmed = rawOutput.trimStart()
        if (trimmed.startsWith(BINARY_OUTPUT_MARKER)) {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "binary_or_invalid_output")
        }
        if (trimmed.contains(TRUNCATED_PREVIEW_MARKER)) {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "truncated_preview")
        }
        val json = parseJsonObject(rawOutput)
            ?: return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "invalid_json")
        return assess(toolName, json)
    }

    fun assess(toolName: String, json: JSONObject): ToolOutcomeAssessment {
        val normalizedTool = toolName.trim().lowercase(Locale.ROOT)
        val status = json.optNonNullString("status")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val errorType = json.optNonNullString("error_type")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val delivery = json.optNonNullString("delivery")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val deliveryMode = json.optNonNullString("delivery_mode")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val explicitVerified = json.optStrictBoolean("verified")
        val deliveryGuaranteed = json.optStrictBoolean("delivery_guaranteed")
        val notificationsReady = json.optStrictBoolean("notifications_ready")
        val timedOut = json.optStrictBoolean("timed_out") == true
        val isTruncated = json.optStrictBoolean("truncated") == true ||
            json.optStrictBoolean("stdout_truncated") == true ||
            json.optStrictBoolean("stderr_truncated") == true
        val sourceTruncated = json.optStrictBoolean("source_truncated") == true
        val hostedSearchSupported = json.optStrictBoolean("hosted_search_supported")
        val searchRoute = json.optNonNullString("search_route")?.trim()?.lowercase(Locale.ROOT).orEmpty()

        if (status == "unknown" || status == "reconciliation_required" || errorType in UNKNOWN_ERROR_TYPES) {
            return ToolOutcomeAssessment(
                toolName = toolName,
                stage = ToolOutcomeStage.UNKNOWN,
                verified = false,
                reason = errorType.ifEmpty { status.ifEmpty { "unknown_outcome" } },
            )
        }
        if (status == "unsupported" || errorType in UNSUPPORTED_ERROR_TYPES ||
            (hostedSearchSupported == false && searchRoute == "unavailable")
        ) {
            return ToolOutcomeAssessment(
                toolName = toolName,
                stage = ToolOutcomeStage.UNSUPPORTED,
                verified = false,
                reason = errorType.ifEmpty { "unsupported" },
            )
        }
        if (status == "wifi_only") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "wifi_only")
        }
        if (status == "http_error") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "http_error")
        }
        if (status == "timed_out" || timedOut || errorType == "timeout") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "timed_out")
        }
        if (status == "timeout") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "timeout")
        }
        if (status == "unsafe_url") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "unsafe_url")
        }
        if (status == "missed_no_permission" || status == "missed") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, status)
        }
        if (status == "needs_user_confirmation") {
            val stage = if (delivery == "intent_ui" || normalizedTool in UI_OPEN_TOOLS) {
                ToolOutcomeStage.OPENED
            } else {
                ToolOutcomeStage.REQUESTED
            }
            return ToolOutcomeAssessment(toolName, stage, false, "needs_user_confirmation")
        }
        if (status == "requested") {
            val reason = if (normalizedTool == "calendar_view" && json.optStrictBoolean("date_requested") == false) {
                "calendar_opened_without_date"
            } else {
                "requested"
            }
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.REQUESTED, false, reason)
        }
        if (status == "opened") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.OPENED, false, "opened")
        }
        if (status == "accepted") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "accepted")
        }
        if (status == "partial") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "partial_output")
        }
        if (status == "running") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "running")
        }
        if (status == "not_run") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, errorType.ifEmpty { "not_run" })
        }

        return when {
            normalizedTool == "reminder" -> assessReminder(
                toolName = toolName,
                json = json,
                status = status,
                errorType = errorType,
                deliveryMode = deliveryMode,
                deliveryGuaranteed = deliveryGuaranteed,
                explicitVerified = explicitVerified,
            )
            normalizedTool in UI_OPEN_TOOLS || normalizedTool in UI_REQUEST_TOOLS -> assessUiLaunch(
                toolName = toolName,
                normalizedTool = normalizedTool,
                status = status,
                errorType = errorType,
                explicitVerified = explicitVerified,
            )
            normalizedTool in SHELL_TOOLS || json.has("exit_code") || json.has("ok") -> assessShellOrScript(
                toolName = toolName,
                json = json,
                status = status,
                errorType = errorType,
                isTruncated = isTruncated,
                explicitVerified = explicitVerified,
            )
            normalizedTool in CLIPBOARD_TOOLS -> assessClipboard(
                toolName = toolName,
                json = json,
                status = status,
                errorType = errorType,
                explicitVerified = explicitVerified,
            )
            normalizedTool in WEB_TOOLS -> assessWeb(
                toolName = toolName,
                status = status,
                errorType = errorType,
                sourceTruncated = sourceTruncated,
                searchRoute = searchRoute,
                explicitVerified = explicitVerified,
            )
            normalizedTool == "notification" -> assessNotification(
                toolName = toolName,
                status = status,
                errorType = errorType,
                deliveryMode = deliveryMode,
                deliveryGuaranteed = deliveryGuaranteed,
                notificationsReady = notificationsReady,
                explicitVerified = explicitVerified,
            )
            normalizedTool == "query_time_weather" && status.isEmpty() &&
                json.optNonNullString("weather_status") == "unavailable_without_sensor_or_api" &&
                json.has("current_time") -> ToolOutcomeAssessment(
                toolName = toolName,
                stage = ToolOutcomeStage.ACCEPTED,
                verified = false,
                reason = "time_only_weather_unavailable",
            )
            else -> assessGeneric(
                toolName = toolName,
                status = status,
                errorType = errorType,
                isTruncated = isTruncated,
                deliveryGuaranteed = deliveryGuaranteed,
                explicitVerified = explicitVerified,
            )
        }
    }

    /**
     * Adds `outcome_stage` and `outcome_verified` to a valid JSON object receipt only when absent.
     * Existing `status`, `verified`, and all non-JSON or truncated outputs are left untouched.
     */
    fun annotateReceipt(toolName: String, rawOutput: String): String {
        if (rawOutput.isBlank()) return rawOutput
        val trimmed = rawOutput.trimStart()
        if (trimmed.startsWith(BINARY_OUTPUT_MARKER) || trimmed.contains(TRUNCATED_PREVIEW_MARKER)) {
            return rawOutput
        }
        val json = parseJsonObject(rawOutput) ?: return rawOutput
        val needsStage = !json.has(FIELD_OUTCOME_STAGE)
        val needsVerified = !json.has(FIELD_OUTCOME_VERIFIED)
        if (!needsStage && !needsVerified) return rawOutput
        val assessment = assess(toolName, json)
        return runCatching {
            if (needsStage) json.put(FIELD_OUTCOME_STAGE, assessment.stage.wire)
            if (needsVerified) json.put(FIELD_OUTCOME_VERIFIED, assessment.verified)
            json.toString()
        }.getOrElse { rawOutput }
    }

    /** Privacy-minimal stage and verification counts with zero payloads, tool names, or reasons. */
    fun summarize(assessments: List<ToolOutcomeAssessment>): JSONObject {
        val counts = IntArray(ToolOutcomeStage.values().size)
        var verifiedCount = 0
        var unverifiedCount = 0
        for (assessment in assessments) {
            counts[assessment.stage.ordinal]++
            if (assessment.verified) verifiedCount++ else unverifiedCount++
        }
        return JSONObject().apply {
            for (stage in ToolOutcomeStage.values()) {
                put(stage.wire, counts[stage.ordinal])
            }
            put("total_count", assessments.size)
            put("verified_count", verifiedCount)
            put("unverified_count", unverifiedCount)
        }
    }

    private fun assessReminder(
        toolName: String,
        json: JSONObject,
        status: String,
        errorType: String,
        deliveryMode: String,
        deliveryGuaranteed: Boolean?,
        explicitVerified: Boolean?,
    ): ToolOutcomeAssessment {
        if (status in FAILED_STATUSES) {
            return ToolOutcomeAssessment(
                toolName,
                ToolOutcomeStage.FAILED,
                false,
                errorType.ifEmpty { status },
            )
        }
        if (status == "ok") {
            val pending = (json.opt("pending_reconciliation_count") as? Number)?.toLong() ?: 0L
            if (pending > 0L) {
                return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "reconciliation_required")
            }
            val nested = if (json.has("reminder") && !json.isNull("reminder")) json.optJSONObject("reminder") else null
            if (nested != null) {
                if (nested.optStrictBoolean("has_unresolved_reconciliation") == true) {
                    return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "reconciliation_required")
                }
                return assessReminder(
                    toolName = toolName,
                    json = nested,
                    status = nested.optNonNullString("status")?.trim()?.lowercase(Locale.ROOT).orEmpty(),
                    errorType = nested.optNonNullString("error_type")?.trim()?.lowercase(Locale.ROOT).orEmpty(),
                    deliveryMode = nested.optNonNullString("delivery_mode")?.trim()?.lowercase(Locale.ROOT).orEmpty(),
                    deliveryGuaranteed = nested.optStrictBoolean("delivery_guaranteed"),
                    explicitVerified = nested.optStrictBoolean("verified"),
                )
            }
            val verified = explicitVerified != false
            return ToolOutcomeAssessment(
                toolName = toolName,
                stage = if (verified) ToolOutcomeStage.SUCCEEDED else ToolOutcomeStage.ACCEPTED,
                verified = verified,
                reason = if (verified) "reminder_status_ok" else "unverified_receipt",
            )
        }
        return when (status) {
            "missed", "missed_no_permission", "notification_permission_denied" ->
                ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, status)
            "cancelled" -> {
                val verified = explicitVerified != false
                ToolOutcomeAssessment(
                    toolName = toolName,
                    stage = if (verified) ToolOutcomeStage.SUCCEEDED else ToolOutcomeStage.ACCEPTED,
                    verified = verified,
                    reason = if (verified) "reminder_cancelled" else "unverified_receipt",
                )
            }
            "paused" -> {
                val verified = explicitVerified != false
                ToolOutcomeAssessment(
                    toolName = toolName,
                    stage = if (verified) ToolOutcomeStage.SUCCEEDED else ToolOutcomeStage.ACCEPTED,
                    verified = verified,
                    reason = if (verified) "reminder_paused" else "unverified_receipt",
                )
            }
            "fired" -> when {
                deliveryGuaranteed == false ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.SUCCEEDED, false, "delivery_not_guaranteed")
                explicitVerified == false ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.SUCCEEDED, false, "unverified_receipt")
                else ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.SUCCEEDED, true, "reminder_fired")
            }
            "unscheduled" ->
                ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "reminder_unscheduled")
            "scheduled", "pending", "resumed" -> when {
                json.optStrictBoolean("paused") == true || deliveryMode == "paused" ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "reminder_paused_state")
                deliveryMode == "notification_permission_denied" ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "notification_permission_denied")
                deliveryMode == "unscheduled" ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "reminder_unscheduled")
                deliveryMode == "inexact" ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "reminder_inexact")
                deliveryGuaranteed == false ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "delivery_not_guaranteed")
                deliveryGuaranteed == true && explicitVerified != false &&
                    (deliveryMode.isEmpty() || deliveryMode == "exact") ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, true, "reminder_exact_scheduled")
                else ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "reminder_unverified")
            }
            "success" -> when {
                json.has("items") && explicitVerified != false ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.SUCCEEDED, true, "reminder_list_ok")
                deliveryGuaranteed == false ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "delivery_not_guaranteed")
                explicitVerified == false ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "unverified_receipt")
                else ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.SUCCEEDED, true, "reminder_ok")
            }
            "" -> ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "missing_status")
            else -> ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "unrecognized_status")
        }
    }

    private fun assessUiLaunch(
        toolName: String,
        normalizedTool: String,
        status: String,
        errorType: String,
        explicitVerified: Boolean?,
    ): ToolOutcomeAssessment {
        if (status in FAILED_STATUSES) {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, errorType.ifEmpty { status })
        }
        if (status in SUCCESS_STATUSES) {
            if (explicitVerified == true) {
                return ToolOutcomeAssessment(toolName, ToolOutcomeStage.SUCCEEDED, true, "explicitly_verified")
            }
            return if (normalizedTool in UI_OPEN_TOOLS) {
                ToolOutcomeAssessment(
                    toolName = toolName,
                    stage = ToolOutcomeStage.OPENED,
                    verified = false,
                    reason = if (explicitVerified == false) "unverified_ui_launch" else "ui_launch_unverified",
                )
            } else {
                ToolOutcomeAssessment(
                    toolName = toolName,
                    stage = ToolOutcomeStage.REQUESTED,
                    verified = false,
                    reason = if (explicitVerified == false) "intent_dispatched_unverified" else "unverified_request",
                )
            }
        }
        return if (status.isEmpty()) {
            ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "missing_status")
        } else {
            ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "unrecognized_status")
        }
    }

    private fun assessShellOrScript(
        toolName: String,
        json: JSONObject,
        status: String,
        errorType: String,
        isTruncated: Boolean,
        explicitVerified: Boolean?,
    ): ToolOutcomeAssessment {
        if (status == "stopped" || status == "cancelled" || status == "canceled" ||
            status == "killed" || errorType == "interrupted"
        ) {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, errorType.ifEmpty { status })
        }
        if (status == "already_finished") {
            val state = json.optNonNullString("state")?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when (state) {
                "completed" -> if (isTruncated) {
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "output_truncated")
                } else {
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.SUCCEEDED, true, "job_completed")
                }
                "failed", "stopped", "timed_out" ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, state)
                else ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "job_state_unknown")
            }
        }
        if (status in FAILED_STATUSES) {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, errorType.ifEmpty { status })
        }
        if (errorType.isNotEmpty()) {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, errorType)
        }
        if (json.has("ok") && !json.isNull("ok")) {
            val ok = json.optStrictBoolean("ok")
                ?: return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "invalid_ok_field")
            if (!ok) {
                return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "ok_false")
            }
        }
        val hasExitCode = json.has("exit_code")
        if (hasExitCode) {
            if (json.isNull("exit_code")) {
                return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "missing_exit_code")
            }
            val exitCode = json.optStrictInt("exit_code")
                ?: return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "invalid_exit_code")
            if (exitCode != 0) {
                return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "non_zero_exit")
            }
        }
        if (status in SUCCESS_STATUSES) {
            if (isTruncated) {
                return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "output_truncated")
            }
            if (explicitVerified == false) {
                return ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "unverified_receipt")
            }
            return ToolOutcomeAssessment(
                toolName = toolName,
                stage = ToolOutcomeStage.SUCCEEDED,
                verified = true,
                reason = if (hasExitCode) "exit_zero" else "status_success",
            )
        }
        return if (status.isEmpty()) {
            ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "missing_status")
        } else {
            ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "unrecognized_status")
        }
    }

    private fun assessClipboard(
        toolName: String,
        json: JSONObject,
        status: String,
        errorType: String,
        explicitVerified: Boolean?,
    ): ToolOutcomeAssessment {
        if (status in FAILED_STATUSES) {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, errorType.ifEmpty { status })
        }
        if (status in SUCCESS_STATUSES) {
            if (explicitVerified == false) {
                return ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "unverified_receipt")
            }
            if (json.has("copied") && !json.isNull("copied")) {
                return if (json.optStrictBoolean("copied") == true) {
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.SUCCEEDED, true, "clipboard_written")
                } else {
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "clipboard_not_copied")
                }
            }
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "clipboard_unverified")
        }
        return if (status.isEmpty()) {
            ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "missing_status")
        } else {
            ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "unrecognized_status")
        }
    }

    private fun assessWeb(
        toolName: String,
        status: String,
        errorType: String,
        sourceTruncated: Boolean,
        searchRoute: String,
        explicitVerified: Boolean?,
    ): ToolOutcomeAssessment {
        if (status in FAILED_STATUSES) {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, errorType.ifEmpty { status })
        }
        return when (status) {
            "no_results" -> {
                val verified = explicitVerified != false
                ToolOutcomeAssessment(
                    toolName = toolName,
                    stage = if (verified) ToolOutcomeStage.SUCCEEDED else ToolOutcomeStage.ACCEPTED,
                    verified = verified,
                    reason = if (verified) "no_results" else "unverified_receipt",
                )
            }
            "empty_snippet" ->
                ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "empty_snippet")
            in SUCCESS_STATUSES -> when {
                explicitVerified == false ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "unverified_receipt")
                sourceTruncated ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "source_truncated")
                searchRoute == "local_fallback" ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "local_search_fallback")
                else ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.SUCCEEDED, true, "web_ok")
            }
            "" -> ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "missing_status")
            else -> ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "unrecognized_status")
        }
    }

    private fun assessNotification(
        toolName: String,
        status: String,
        errorType: String,
        deliveryMode: String,
        deliveryGuaranteed: Boolean?,
        notificationsReady: Boolean?,
        explicitVerified: Boolean?,
    ): ToolOutcomeAssessment {
        if (deliveryMode == "notification_permission_denied" || errorType == "notification_permission_denied" ||
            status == "notification_permission_denied"
        ) {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, "notification_permission_denied")
        }
        if (status in FAILED_STATUSES) {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, errorType.ifEmpty { status })
        }
        return when (status) {
            "queued", "enqueued", "pending" ->
                ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, status)
            "delivered", "fired", "posted", "sent", "success", "ok", "completed" -> when {
                notificationsReady == false ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "notifications_not_ready")
                deliveryGuaranteed == false ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "delivery_not_guaranteed")
                explicitVerified == false ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "unverified_receipt")
                status == "delivered" || status == "fired" || explicitVerified == true ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.SUCCEEDED, true, status)
                else ->
                    ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "notification_unverified")
            }
            "" -> ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "missing_status")
            else -> ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "unrecognized_status")
        }
    }

    private fun assessGeneric(
        toolName: String,
        status: String,
        errorType: String,
        isTruncated: Boolean,
        deliveryGuaranteed: Boolean?,
        explicitVerified: Boolean?,
    ): ToolOutcomeAssessment {
        if (status in FAILED_STATUSES || status == "cancelled" || status == "canceled" || status == "stopped") {
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.FAILED, false, errorType.ifEmpty { status })
        }
        if (status in SUCCESS_STATUSES) {
            if (isTruncated) {
                return ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "output_truncated")
            }
            if (deliveryGuaranteed == false) {
                return ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "delivery_not_guaranteed")
            }
            if (explicitVerified == false) {
                return ToolOutcomeAssessment(toolName, ToolOutcomeStage.ACCEPTED, false, "unverified_receipt")
            }
            return ToolOutcomeAssessment(toolName, ToolOutcomeStage.SUCCEEDED, true, "status_success")
        }
        return if (status.isEmpty()) {
            ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "missing_status")
        } else {
            ToolOutcomeAssessment(toolName, ToolOutcomeStage.UNKNOWN, false, "unrecognized_status")
        }
    }

    private fun parseJsonObject(rawOutput: String): JSONObject? {
        val trimmed = rawOutput.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        return runCatching {
            val tokener = JSONTokener(trimmed)
            val parsed = tokener.nextValue()
            if (parsed !is JSONObject || tokener.more()) return@runCatching null
            parsed
        }.getOrNull()
    }

    private fun JSONObject.optNonNullString(key: String): String? =
        if (!has(key) || isNull(key)) null else opt(key) as? String

    private fun JSONObject.optStrictBoolean(key: String): Boolean? =
        if (!has(key) || isNull(key)) null else opt(key) as? Boolean

    private fun JSONObject.optStrictInt(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val number = opt(key) as? Number ?: return null
        val asDouble = number.toDouble()
        if (!asDouble.isFinite() || asDouble % 1.0 != 0.0) return null
        if (asDouble < Int.MIN_VALUE.toDouble() || asDouble > Int.MAX_VALUE.toDouble()) return null
        return asDouble.toInt()
    }
}
