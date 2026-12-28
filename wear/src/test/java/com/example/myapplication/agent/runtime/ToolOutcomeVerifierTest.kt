package com.example.myapplication.agent.runtime

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ToolOutcomeVerifierTest {

    @Test
    fun malformedBlankAndTruncatedOutputsReturnUnknownWithoutThrowing() {
        val cases = listOf(
            "" to "empty_output",
            "   \n\t " to "empty_output",
            "plain text failure" to "invalid_json",
            "{broken" to "invalid_json",
            "[1,2,3]" to "invalid_json",
            """{"status":"success"}{"extra":1}""" to "invalid_json",
            "{}" to "missing_status",
            """{"status":"mystery_state"}""" to "unrecognized_status",
            "[partial output: binary or invalid Unicode omitted; outcome unconfirmed]" to "binary_or_invalid_output",
            """{"status":"success","stdout":"abc"}
……[truncated 99 chars] [partial preview; not proof of tool success]""" to "truncated_preview",
        )
        for ((raw, expectedReason) in cases) {
            val result = ToolOutcomeVerifier.assess("run_shell", raw)
            assertEquals("output=$raw", ToolOutcomeStage.UNKNOWN, result.stage)
            assertFalse("output=$raw must stay unverified", result.verified)
            assertEquals("output=$raw", expectedReason, result.reason)
        }
    }

    @Test
    fun reminderRespectsDeliveryGuaranteeAndTerminalStates() {
        val exact = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"scheduled","delivery_mode":"exact","delivery_guaranteed":true}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, exact.stage)
        assertTrue(exact.verified)
        assertEquals("reminder_exact_scheduled", exact.reason)

        val inexact = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"scheduled","delivery_mode":"inexact","delivery_guaranteed":false}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, inexact.stage)
        assertFalse(inexact.verified)
        assertEquals("reminder_inexact", inexact.reason)

        val unverifiedScheduled = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"pending"}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, unverifiedScheduled.stage)
        assertFalse(unverifiedScheduled.verified)

        val contradictoryExact = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"scheduled","delivery_mode":"exact","delivery_guaranteed":false}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, contradictoryExact.stage)
        assertFalse(contradictoryExact.verified)
        assertEquals("delivery_not_guaranteed", contradictoryExact.reason)

        val denied = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"scheduled","delivery_mode":"notification_permission_denied","delivery_guaranteed":false}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, denied.stage)
        assertFalse(denied.verified)
        assertEquals("notification_permission_denied", denied.reason)

        val unscheduled = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"unscheduled","delivery_guaranteed":false}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, unscheduled.stage)
        assertFalse(unscheduled.verified)
        assertEquals("reminder_unscheduled", unscheduled.reason)

        val resumedUnverified = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"resumed","delivery_mode":"inexact","delivery_guaranteed":false}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, resumedUnverified.stage)
        assertFalse(resumedUnverified.verified)

        val firedUnverified = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"fired","delivery_guaranteed":false}""",
        )
        assertEquals(ToolOutcomeStage.SUCCEEDED, firedUnverified.stage)
        assertFalse("delivery_guaranteed=false must never be verified", firedUnverified.verified)

        val firedVerified = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"fired","delivery_guaranteed":true}""",
        )
        assertEquals(ToolOutcomeStage.SUCCEEDED, firedVerified.stage)
        assertTrue(firedVerified.verified)

        val cancelled = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"cancelled","delivery_guaranteed":false}""",
        )
        assertEquals(ToolOutcomeStage.SUCCEEDED, cancelled.stage)
        assertTrue(cancelled.verified)

        val paused = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"paused","paused":true,"delivery_guaranteed":false}""",
        )
        assertEquals(ToolOutcomeStage.SUCCEEDED, paused.stage)
        assertTrue(paused.verified)

        val statusOk = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"ok","pending_reconciliation_count":0,"scheduled_count":0}""",
        )
        assertEquals(ToolOutcomeStage.SUCCEEDED, statusOk.stage)
        assertTrue(statusOk.verified)

        val statusPendingReconciliation = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"ok","pending_reconciliation_count":1}""",
        )
        assertEquals(ToolOutcomeStage.UNKNOWN, statusPendingReconciliation.stage)
        assertFalse(statusPendingReconciliation.verified)
        assertEquals("reconciliation_required", statusPendingReconciliation.reason)

        val nestedUnverified = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"ok","pending_reconciliation_count":0,"reminder":{"status":"scheduled","delivery_mode":"inexact","delivery_guaranteed":false}}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, nestedUnverified.stage)
        assertFalse(nestedUnverified.verified)

        val nestedReconciliation = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"ok","pending_reconciliation_count":0,"reminder":{"status":"scheduled","has_unresolved_reconciliation":true}}""",
        )
        assertEquals(ToolOutcomeStage.UNKNOWN, nestedReconciliation.stage)
        assertFalse(nestedReconciliation.verified)

        val nestedMissed = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"ok","pending_reconciliation_count":0,"reminder":{"status":"missed_no_permission","delivery_guaranteed":false}}""",
        )
        assertEquals(ToolOutcomeStage.FAILED, nestedMissed.stage)
        assertFalse(nestedMissed.verified)
        assertEquals("missed_no_permission", nestedMissed.reason)

        val reconciliationError = ToolOutcomeVerifier.assess(
            "reminder",
            """{"status":"error","error_type":"reconciliation_required","reconciliation_persisted":true}""",
        )
        assertEquals(ToolOutcomeStage.UNKNOWN, reconciliationError.stage)
        assertFalse(reconciliationError.verified)
        assertEquals("reconciliation_required", reconciliationError.reason)

        val missed = ToolOutcomeVerifier.assess("reminder", """{"status":"missed_no_permission"}""")
        assertEquals(ToolOutcomeStage.FAILED, missed.stage)
        assertFalse(missed.verified)

        val error = ToolOutcomeVerifier.assess("reminder", """{"status":"error","error_type":"past_due_time"}""")
        assertEquals(ToolOutcomeStage.FAILED, error.stage)
        assertFalse(error.verified)
    }

    @Test
    fun calendarClockAndUiLaunchReceiptsNeverBecomeSucceededWithoutVerification() {
        val alarm = ToolOutcomeVerifier.assess(
            "set_alarm",
            """{"status":"success","target_package":"com.test.clock","verified":false}""",
        )
        assertEquals(ToolOutcomeStage.REQUESTED, alarm.stage)
        assertFalse(alarm.verified)

        val timer = ToolOutcomeVerifier.assess(
            "start_timer",
            """{"status":"success","duration_seconds":300,"verified":false}""",
        )
        assertEquals(ToolOutcomeStage.REQUESTED, timer.stage)
        assertFalse(timer.verified)

        val event = ToolOutcomeVerifier.assess(
            "create_calendar_event",
            """{"status":"needs_user_confirmation","delivery":"intent_ui","verified":false}""",
        )
        assertEquals(ToolOutcomeStage.OPENED, event.stage)
        assertFalse(event.verified)
        assertEquals("needs_user_confirmation", event.reason)

        val calendarFallback = ToolOutcomeVerifier.assess(
            "calendar_view",
            """{"status":"requested","date_requested":false,"verified":false}""",
        )
        assertEquals(ToolOutcomeStage.REQUESTED, calendarFallback.stage)
        assertFalse(calendarFallback.verified)
        assertEquals("calendar_opened_without_date", calendarFallback.reason)

        val openCalendar = ToolOutcomeVerifier.assess("open_calendar", """{"status":"opened"}""")
        assertEquals(ToolOutcomeStage.OPENED, openCalendar.stage)
        assertFalse(openCalendar.verified)

        val openSettings = ToolOutcomeVerifier.assess("open_settings", """{"status":"success"}""")
        assertEquals(ToolOutcomeStage.OPENED, openSettings.stage)
        assertFalse(openSettings.verified)

        val appLaunch = ToolOutcomeVerifier.assess("app_launch", """{"status":"accepted"}""")
        assertEquals(ToolOutcomeStage.ACCEPTED, appLaunch.stage)
        assertFalse(appLaunch.verified)

        val clockUnavailable = ToolOutcomeVerifier.assess(
            "set_alarm",
            """{"status":"error","error_type":"alarm_app_unavailable"}""",
        )
        assertEquals(ToolOutcomeStage.UNSUPPORTED, clockUnavailable.stage)
        assertFalse(clockUnavailable.verified)

        val genericUnverified = ToolOutcomeVerifier.assess(
            "custom_tool",
            """{"status":"success","verified":false}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, genericUnverified.stage)
        assertFalse(genericUnverified.verified)
    }

    @Test
    fun shellAndWorkspaceScriptCheckExitCodeTimeoutStopAndTruncation() {
        val okShell = ToolOutcomeVerifier.assess(
            "run_shell",
            """{"status":"success","backend":"DIRECT","exit_code":0,"stdout":"ok","stderr":""}""",
        )
        assertEquals(ToolOutcomeStage.SUCCEEDED, okShell.stage)
        assertTrue(okShell.verified)
        assertEquals("exit_zero", okShell.reason)

        val nonZeroShell = ToolOutcomeVerifier.assess(
            "run_shell",
            """{"status":"success","backend":"DIRECT","exit_code":2,"stdout":"","stderr":"boom"}""",
        )
        assertEquals(ToolOutcomeStage.FAILED, nonZeroShell.stage)
        assertFalse(nonZeroShell.verified)
        assertEquals("non_zero_exit", nonZeroShell.reason)

        val timedOutShell = ToolOutcomeVerifier.assess(
            "run_shell",
            """{"status":"success","exit_code":0,"timed_out":true}""",
        )
        assertEquals(ToolOutcomeStage.FAILED, timedOutShell.stage)
        assertFalse(timedOutShell.verified)
        assertEquals("timed_out", timedOutShell.reason)

        val stoppedJob = ToolOutcomeVerifier.assess(
            "run_shell",
            """{"status":"stopped","job_id":"job-1","state":"stopped"}""",
        )
        assertEquals(ToolOutcomeStage.FAILED, stoppedJob.stage)
        assertFalse(stoppedJob.verified)

        val runningJob = ToolOutcomeVerifier.assess(
            "run_shell",
            """{"status":"running","job_id":"job-2","exit_code":null}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, runningJob.stage)
        assertFalse(runningJob.verified)

        val alreadyFinishedCompleted = ToolOutcomeVerifier.assess(
            "run_shell",
            """{"status":"already_finished","job_id":"job-3","state":"completed"}""",
        )
        assertEquals(ToolOutcomeStage.SUCCEEDED, alreadyFinishedCompleted.stage)
        assertTrue(alreadyFinishedCompleted.verified)

        val truncatedJob = ToolOutcomeVerifier.assess(
            "run_shell",
            """{"status":"completed","exit_code":0,"stdout_truncated":true,"stderr_truncated":false}""",
        )
        assertEquals(ToolOutcomeStage.UNKNOWN, truncatedJob.stage)
        assertFalse(truncatedJob.verified)
        assertEquals("output_truncated", truncatedJob.reason)

        val rootUnavailable = ToolOutcomeVerifier.assess(
            "run_shell",
            """{"status":"error","error_type":"root_unavailable"}""",
        )
        assertEquals(ToolOutcomeStage.UNSUPPORTED, rootUnavailable.stage)
        assertFalse(rootUnavailable.verified)

        val okScript = ToolOutcomeVerifier.assess(
            "workspace_script",
            """{"ok":true,"status":"completed","exit_code":0,"stdout":"done","stderr":"","truncated":false}""",
        )
        assertEquals(ToolOutcomeStage.SUCCEEDED, okScript.stage)
        assertTrue(okScript.verified)

        val truncatedScript = ToolOutcomeVerifier.assess(
            "workspace_script",
            """{"ok":true,"status":"completed","exit_code":0,"stdout":"done","stderr":"","truncated":true}""",
        )
        assertEquals(ToolOutcomeStage.UNKNOWN, truncatedScript.stage)
        assertFalse(truncatedScript.verified)
        assertEquals("output_truncated", truncatedScript.reason)

        val falseOkScript = ToolOutcomeVerifier.assess(
            "workspace_script",
            """{"ok":false,"status":"completed","exit_code":0,"truncated":false}""",
        )
        assertEquals(ToolOutcomeStage.FAILED, falseOkScript.stage)
        assertFalse(falseOkScript.verified)

        val timedOutScript = ToolOutcomeVerifier.assess(
            "workspace_script",
            """{"ok":false,"status":"timed_out","exit_code":null,"error_type":"timeout"}""",
        )
        assertEquals(ToolOutcomeStage.FAILED, timedOutScript.stage)
        assertFalse(timedOutScript.verified)
        assertEquals("timed_out", timedOutScript.reason)

        val missingExitCode = ToolOutcomeVerifier.assess(
            "workspace_script",
            """{"ok":true,"status":"completed","exit_code":null,"truncated":false}""",
        )
        assertEquals(ToolOutcomeStage.UNKNOWN, missingExitCode.stage)
        assertFalse(missingExitCode.verified)
        assertEquals("missing_exit_code", missingExitCode.reason)
    }

    @Test
    fun clipboardWebSearchReadPageNotificationAndWeatherAreClassifiedAccurately() {
        val clipboardOk = ToolOutcomeVerifier.assess(
            "copy_to_clipboard",
            """{"status":"success","copied":true,"scope":"watch_clipboard"}""",
        )
        assertEquals(ToolOutcomeStage.SUCCEEDED, clipboardOk.stage)
        assertTrue(clipboardOk.verified)

        val clipboardNotCopied = ToolOutcomeVerifier.assess(
            "clipboard",
            """{"status":"success","copied":false}""",
        )
        assertEquals(ToolOutcomeStage.FAILED, clipboardNotCopied.stage)
        assertFalse(clipboardNotCopied.verified)

        val clipboardMissingFlag = ToolOutcomeVerifier.assess(
            "copy_to_clipboard",
            """{"status":"success"}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, clipboardMissingFlag.stage)
        assertFalse(clipboardMissingFlag.verified)

        val clipboardUnavailable = ToolOutcomeVerifier.assess(
            "copy_to_clipboard",
            """{"status":"error","error_type":"clipboard_unavailable"}""",
        )
        assertEquals(ToolOutcomeStage.UNSUPPORTED, clipboardUnavailable.stage)
        assertFalse(clipboardUnavailable.verified)

        val wifiOnly = ToolOutcomeVerifier.assess("web_search", """{"status":"wifi_only"}""")
        assertEquals(ToolOutcomeStage.FAILED, wifiOnly.stage)
        assertFalse(wifiOnly.verified)
        assertEquals("wifi_only", wifiOnly.reason)

        val httpError = ToolOutcomeVerifier.assess("web_search", """{"status":"http_error"}""")
        assertEquals(ToolOutcomeStage.FAILED, httpError.stage)
        assertFalse(httpError.verified)
        assertEquals("http_error", httpError.reason)

        val hostedUnavailable = ToolOutcomeVerifier.assess(
            "provider_web_search",
            """{"status":"error","error_type":"hosted_search_unavailable","hosted_search_supported":false,"search_route":"unavailable"}""",
        )
        assertEquals(ToolOutcomeStage.UNSUPPORTED, hostedUnavailable.stage)
        assertFalse(hostedUnavailable.verified)

        val localFallback = ToolOutcomeVerifier.assess(
            "provider_web_search",
            """{"status":"success","hosted_search_supported":false,"search_route":"local_fallback"}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, localFallback.stage)
        assertFalse(localFallback.verified)
        assertEquals("local_search_fallback", localFallback.reason)

        val truncatedPage = ToolOutcomeVerifier.assess(
            "read_page",
            """{"status":"success","source_truncated":true}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, truncatedPage.stage)
        assertFalse(truncatedPage.verified)
        assertEquals("source_truncated", truncatedPage.reason)

        val pageOk = ToolOutcomeVerifier.assess(
            "web_fetch",
            """{"status":"success","source_truncated":false}""",
        )
        assertEquals(ToolOutcomeStage.SUCCEEDED, pageOk.stage)
        assertTrue(pageOk.verified)

        val noResults = ToolOutcomeVerifier.assess("web_search", """{"status":"no_results"}""")
        assertEquals(ToolOutcomeStage.SUCCEEDED, noResults.stage)
        assertTrue(noResults.verified)

        val emptySnippet = ToolOutcomeVerifier.assess("web_search", """{"status":"empty_snippet"}""")
        assertEquals(ToolOutcomeStage.ACCEPTED, emptySnippet.stage)
        assertFalse(emptySnippet.verified)

        val notificationDenied = ToolOutcomeVerifier.assess(
            "notification",
            """{"status":"error","error_type":"notification_permission_denied"}""",
        )
        assertEquals(ToolOutcomeStage.FAILED, notificationDenied.stage)
        assertFalse(notificationDenied.verified)

        val notificationNotReady = ToolOutcomeVerifier.assess(
            "notification",
            """{"status":"posted","notifications_ready":false}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, notificationNotReady.stage)
        assertFalse(notificationNotReady.verified)

        val notificationDelivered = ToolOutcomeVerifier.assess(
            "notification",
            """{"status":"delivered","delivery_guaranteed":true}""",
        )
        assertEquals(ToolOutcomeStage.SUCCEEDED, notificationDelivered.stage)
        assertTrue(notificationDelivered.verified)

        val timeWithoutWeather = ToolOutcomeVerifier.assess(
            "query_time_weather",
            """{"current_time":"12:00:00","weather_status":"unavailable_without_sensor_or_api"}""",
        )
        assertEquals(ToolOutcomeStage.ACCEPTED, timeWithoutWeather.stage)
        assertFalse(timeWithoutWeather.verified)
        assertEquals("time_only_weather_unavailable", timeWithoutWeather.reason)

        val unsupportedStatus = ToolOutcomeVerifier.assess("device", """{"status":"unsupported"}""")
        assertEquals(ToolOutcomeStage.UNSUPPORTED, unsupportedStatus.stage)
        assertFalse(unsupportedStatus.verified)
    }

    @Test
    fun annotateReceiptIsNonDestructiveAndLeavesNonJsonUnchanged() {
        val requested = """{"status":"requested","verified":false,"page":"wifi"}"""
        val annotated = JSONObject(ToolOutcomeVerifier.annotateReceipt("watch_settings", requested))
        assertEquals("requested", annotated.getString("status"))
        assertFalse(annotated.getBoolean("verified"))
        assertEquals("wifi", annotated.getString("page"))
        assertEquals("requested", annotated.getString("outcome_stage"))
        assertFalse(annotated.getBoolean("outcome_verified"))

        val preset = """{"status":"success","outcome_stage":"opened","outcome_verified":false}"""
        assertEquals(preset, ToolOutcomeVerifier.annotateReceipt("open_settings", preset))

        val partialPreset = JSONObject(
            ToolOutcomeVerifier.annotateReceipt("run_shell", """{"status":"success","exit_code":0,"outcome_stage":"accepted"}"""),
        )
        assertEquals("accepted", partialPreset.getString("outcome_stage"))
        assertTrue(partialPreset.getBoolean("outcome_verified"))

        val plain = "tool_failed: IOException disk full"
        assertEquals(plain, ToolOutcomeVerifier.annotateReceipt("run_shell", plain))
        assertEquals("", ToolOutcomeVerifier.annotateReceipt("run_shell", ""))
        val truncated = """{"status":"success"}
……[truncated 10 chars] [partial preview; not proof of tool success]"""
        assertEquals(truncated, ToolOutcomeVerifier.annotateReceipt("run_shell", truncated))
    }

    @Test
    fun summarizeReturnsOnlyCountsWithoutLeakingNamesReasonsOrPayloads() {
        val assessments = listOf(
            ToolOutcomeAssessment("secret_tool_a", ToolOutcomeStage.REQUESTED, false, "secret_reason_1"),
            ToolOutcomeAssessment("secret_tool_b", ToolOutcomeStage.OPENED, false, "secret_reason_2"),
            ToolOutcomeAssessment("secret_tool_c", ToolOutcomeStage.ACCEPTED, true, "secret_reason_3"),
            ToolOutcomeAssessment("secret_tool_d", ToolOutcomeStage.SUCCEEDED, true, "secret_reason_4"),
            ToolOutcomeAssessment("secret_tool_e", ToolOutcomeStage.SUCCEEDED, false, "secret_reason_5"),
            ToolOutcomeAssessment("secret_tool_f", ToolOutcomeStage.FAILED, false, "secret_reason_6"),
            ToolOutcomeAssessment("secret_tool_g", ToolOutcomeStage.UNSUPPORTED, false, "secret_reason_7"),
            ToolOutcomeAssessment("secret_tool_h", ToolOutcomeStage.UNKNOWN, false, "secret_reason_8"),
        )
        val summary = ToolOutcomeVerifier.summarize(assessments)
        assertEquals(1, summary.getInt("requested"))
        assertEquals(1, summary.getInt("opened"))
        assertEquals(1, summary.getInt("accepted"))
        assertEquals(2, summary.getInt("succeeded"))
        assertEquals(1, summary.getInt("failed"))
        assertEquals(1, summary.getInt("unsupported"))
        assertEquals(1, summary.getInt("unknown"))
        assertEquals(8, summary.getInt("total_count"))
        assertEquals(2, summary.getInt("verified_count"))
        assertEquals(6, summary.getInt("unverified_count"))

        val serialized = summary.toString()
        assertFalse(serialized.contains("secret_tool"))
        assertFalse(serialized.contains("secret_reason"))
    }
}
