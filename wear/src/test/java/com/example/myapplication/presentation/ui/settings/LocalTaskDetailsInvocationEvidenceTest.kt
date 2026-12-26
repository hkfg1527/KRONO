package com.example.myapplication.presentation.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.R
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.AuditLogStore
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.ToolInvocationIntent
import com.example.myapplication.agent.ToolInvocationOutcome
import com.example.myapplication.agent.ToolInvocationReceipt
import com.example.myapplication.agent.ToolResult
import com.example.myapplication.agent.runtime.AgentRunIdentity
import com.example.myapplication.agent.runtime.TaskCheckpoint
import com.example.myapplication.agent.runtime.TaskCheckpointStatus
import com.example.myapplication.agent.runtime.ToolOutcomeStage
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import com.example.myapplication.readProjectFile
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w233dp-h233dp-round-mdpi")
class LocalTaskDetailsInvocationEvidenceTest {
    @get:Rule val compose = createComposeRule()

    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun reportedOkDurableReceiptMapsToAcceptedUnverifiedNeverSucceeded() {
        val dir = File(context.cacheDir, "invocation-evidence-${System.nanoTime()}")
        val audit = AuditLogStore(File(dir, "audit.jsonl"))
        val run = AgentRunIdentity.create(11)
        fun record(id: String, tool: String, outcome: ToolInvocationOutcome?) {
            val intent = ToolInvocationIntent(run.runId, run.requestId, run.ownerEpoch, id, tool, "a".repeat(64))
            audit.beginToolInvocation(intent).getOrThrow()
            if (outcome != null) {
                audit.recordToolInvocationReceipt(
                    ToolInvocationReceipt(intent, outcome, "b".repeat(64)),
                ).getOrThrow()
            }
        }
        record("i1", "fs.read", ToolInvocationOutcome.REPORTED_OK)
        record("i2", "run_shell", null)
        record("i3", "reminder", ToolInvocationOutcome.UNKNOWN)
        record("i4", "web_search", ToolInvocationOutcome.FAILED)
        record("i5", "set_alarm", ToolInvocationOutcome.NEEDS_USER_CONFIRMATION)
        record("i6", "fs.write", ToolInvocationOutcome.DECLINED)
        record("i7", "fs.edit", ToolInvocationOutcome.NOT_RUN)

        val checkpoint = TaskCheckpoint(
            taskId = "session-1",
            status = TaskCheckpointStatus.RECOVERY_REQUIRED,
            requestId = run.requestId,
            updatedAtMs = 456L,
            runId = run.runId,
            ownerEpoch = 11L,
        )
        val saved = savedRunReceipts("session-1", checkpoint, audit)
        val byOutcome = saved.rows.associateBy { it.outcome }

        val reportedOk = requireNotNull(byOutcome[ToolInvocationOutcome.REPORTED_OK])
        assertEquals(ToolOutcomeStage.ACCEPTED, reportedOk.outcomeStage)
        assertFalse(reportedOk.verified)
        assertEquals("receipt_reported_ok_unverified", reportedOk.reason)

        val pending = requireNotNull(byOutcome[null])
        assertEquals(ToolOutcomeStage.UNKNOWN, pending.outcomeStage)
        assertFalse(pending.verified)
        assertEquals("missing_receipt", pending.reason)

        assertEquals(ToolOutcomeStage.UNKNOWN, requireNotNull(byOutcome[ToolInvocationOutcome.UNKNOWN]).outcomeStage)
        assertEquals(ToolOutcomeStage.FAILED, requireNotNull(byOutcome[ToolInvocationOutcome.FAILED]).outcomeStage)
        assertEquals(ToolOutcomeStage.REQUESTED, requireNotNull(byOutcome[ToolInvocationOutcome.NEEDS_USER_CONFIRMATION]).outcomeStage)
        assertEquals(ToolOutcomeStage.FAILED, requireNotNull(byOutcome[ToolInvocationOutcome.DECLINED]).outcomeStage)
        assertEquals(ToolOutcomeStage.FAILED, requireNotNull(byOutcome[ToolInvocationOutcome.NOT_RUN]).outcomeStage)
        assertTrue(saved.rows.none { it.verified })

        val forged = SavedReceipt(
            labelRes = R.string.tool_chip_fs_read,
            outcome = ToolInvocationOutcome.REPORTED_OK,
            toolName = "fs.read",
            outcomeStage = ToolOutcomeStage.SUCCEEDED,
            verified = true,
            reason = "forged_verified_reason",
        )
        val projected = buildInvocationEvidenceRows(emptyList(), emptyList(), listOf(forged)).single()
        assertEquals(ToolOutcomeStage.ACCEPTED, projected.stage)
        assertFalse(projected.verified)

        compose.setContent {
            WearMaterialTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    SavedReceiptCard(forged, ordinal = 1)
                }
            }
        }
        compose.onAllNodesWithText("accepted", substring = true, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("未核验", substring = true, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("succeeded", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("已核验", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun redactedRowsDeduplicateByToolCallIdAndNeverLeakRawPayloads() {
        val promptSecret = "PROMPT_SECRET_991"
        val argSecret = "ARG_SECRET_992"
        val stdoutSecret = "STDOUT_SECRET_993"
        val tokenSecret = "sk-live-SECRET_994"
        val callIdSecret = "CALL_ID_SECRET_995"

        val history = listOf(
            ChatMessage(role = AgentRole.USER, content = promptSecret),
            ChatMessage(
                role = AgentRole.ASSISTANT,
                content = "thinking",
                toolCalls = listOf(ToolCall(callIdSecret, "run_shell", """{"command":"$argSecret","token":"$tokenSecret"}""")),
            ),
            ChatMessage(
                role = AgentRole.TOOL,
                toolCallId = callIdSecret,
                name = "run_shell",
                content = """{"status":"error","error_type":"stale_duplicate","stderr":"$stdoutSecret"}""",
                toolError = true,
            ),
            ChatMessage(
                role = AgentRole.TOOL,
                toolCallId = "history-only-open",
                name = "watch_settings",
                content = """{"status":"opened","detail":"$stdoutSecret"}""",
            ),
        )
        val completedToolResults = listOf(
            ToolResult(
                toolCallId = callIdSecret,
                toolName = "run_shell",
                output = """{"status":"success","exit_code":0,"stdout":"$stdoutSecret","token":"$tokenSecret"}""",
                isError = false,
            ),
        )

        val rows = buildInvocationEvidenceRows(history, completedToolResults, emptyList())
        val summary = summarizeInvocationEvidence(rows)

        assertEquals(2, rows.size)
        assertEquals(ToolOutcomeStage.SUCCEEDED, rows[0].stage)
        assertTrue(rows[0].verified)
        assertEquals("exit_zero", rows[0].reason)
        assertEquals(InvocationEvidenceSource.LIVE_RESULT, rows[0].source)
        assertEquals(ToolOutcomeStage.OPENED, rows[1].stage)
        assertFalse(rows[1].verified)
        assertEquals("opened", rows[1].reason)
        assertEquals(InvocationEvidenceSource.HISTORY, rows[1].source)

        assertEquals(2, summary.totalCount)
        assertEquals(1, summary.succeeded)
        assertEquals(1, summary.opened)
        assertEquals(0, summary.failed)
        assertEquals(1, summary.verifiedCount)
        assertEquals(1, summary.unverifiedCount)

        val serialized = rows.toString() + "\n" + summary.toString()
        listOf(promptSecret, argSecret, stdoutSecret, tokenSecret, callIdSecret).forEach { secret ->
            assertFalse("Leaked secret: $secret", serialized.contains(secret))
        }

        compose.setContent {
            WearMaterialTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    InvocationEvidenceSummaryCard(summary = summary)
                    rows.forEachIndexed { index, row ->
                        InvocationEvidenceCard(row = row, ordinal = rows.size - index)
                    }
                }
            }
        }
        listOf(promptSecret, argSecret, stdoutSecret, tokenSecret, callIdSecret).forEach { secret ->
            compose.onAllNodesWithText(secret, substring = true, useUnmergedTree = true).assertCountEquals(0)
        }
        compose.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun stagesRenderSafeNextStepGuidanceAndZeroClickActionsInZh() {
        val rows = buildInvocationEvidenceRows(
            history = listOf(
                ChatMessage(
                    role = AgentRole.TOOL,
                    toolCallId = "c-unknown",
                    name = "run_shell",
                    content = """{"status":"unknown","error_type":"tool_result_unknown"}""",
                ),
                ChatMessage(
                    role = AgentRole.TOOL,
                    toolCallId = "c-opened",
                    name = "watch_settings",
                    content = """{"status":"opened"}""",
                ),
                ChatMessage(
                    role = AgentRole.TOOL,
                    toolCallId = "c-failed",
                    name = "run_shell",
                    content = """{"status":"error","error_type":"permission_denied"}""",
                    toolError = true,
                ),
                ChatMessage(
                    role = AgentRole.TOOL,
                    toolCallId = "c-succeeded",
                    name = "run_shell",
                    content = """{"status":"success","exit_code":0}""",
                ),
                ChatMessage(
                    role = AgentRole.TOOL,
                    toolCallId = "c-unsupported",
                    name = "web_search",
                    content = """{"status":"unsupported","error_type":"hosted_search_unavailable"}""",
                ),
            ),
            completedToolResults = emptyList(),
            savedReceipts = listOf(
                SavedReceipt(R.string.tool_chip_fs_read, ToolInvocationOutcome.REPORTED_OK, "fs.read"),
            ),
        )
        val summary = summarizeInvocationEvidence(rows)
        assertEquals(6, summary.totalCount)
        assertEquals(1, summary.unknown)
        assertEquals(1, summary.opened)
        assertEquals(1, summary.failed)
        assertEquals(1, summary.succeeded)
        assertEquals(1, summary.unsupported)
        assertEquals(1, summary.accepted)
        assertEquals(1, summary.verifiedCount)
        assertEquals(5, summary.unverifiedCount)

        compose.setContent {
            WearMaterialTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    InvocationEvidenceSummaryCard(summary = summary)
                    rows.forEachIndexed { index, row ->
                        InvocationEvidenceCard(row = row, ordinal = rows.size - index)
                    }
                }
            }
        }
        compose.onAllNodesWithText("游标存在不等于独立核验", substring = true, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("总计 6 · 已核验 1 · 未核验 5", substring = true, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("不要盲目重放；重试前先检查目标状态。", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("请在系统应用中确认最终结果。", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("请检查权限、网络或相关设置后再决定是否重试。", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("已按结构化回执记录完成；如需确认外部影响请查看目标应用。", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w233dp-h233dp-round-mdpi")
    fun englishLocaleRendersEnglishSafeNextStepGuidance() {
        val rows = buildInvocationEvidenceRows(
            history = listOf(
                ChatMessage(
                    role = AgentRole.TOOL,
                    toolCallId = "e-unknown",
                    name = "run_shell",
                    content = """{"status":"unknown","error_type":"tool_result_unknown"}""",
                ),
                ChatMessage(
                    role = AgentRole.TOOL,
                    toolCallId = "e-opened",
                    name = "open_settings",
                    content = """{"status":"opened"}""",
                ),
                ChatMessage(
                    role = AgentRole.TOOL,
                    toolCallId = "e-failed",
                    name = "run_shell",
                    content = """{"status":"error","error_type":"timeout"}""",
                    toolError = true,
                ),
                ChatMessage(
                    role = AgentRole.TOOL,
                    toolCallId = "e-succeeded",
                    name = "run_shell",
                    content = """{"status":"success","exit_code":0}""",
                ),
            ),
            completedToolResults = emptyList(),
            savedReceipts = emptyList(),
        )
        val summary = summarizeInvocationEvidence(rows)

        compose.setContent {
            WearMaterialTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    InvocationEvidenceSummaryCard(summary = summary)
                    rows.forEachIndexed { index, row ->
                        InvocationEvidenceCard(row = row, ordinal = rows.size - index)
                    }
                }
            }
        }
        compose.onAllNodesWithText("Cursor existence != independent verification.", substring = true, useUnmergedTree = true)
            .assertCountEquals(1)
        compose.onAllNodesWithText("Do not replay blindly; inspect target state before retrying.", useUnmergedTree = true)
            .assertCountEquals(1)
        compose.onAllNodesWithText("Confirm in system app.", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("Check permissions/settings before retrying.", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("Structured receipt recorded completion; check the target app for external effects.", useUnmergedTree = true)
            .assertCountEquals(1)
        compose.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun invocationEvidenceIsBoundedToLatestTwentyEntries() {
        val completed = (1..15).map { idx ->
            ToolResult(
                toolCallId = "live-$idx",
                toolName = "run_shell",
                output = if (idx == 15) """{"status":"unknown","error_type":"tool_result_unknown"}""" else """{"status":"success","exit_code":0}""",
            )
        }
        val history = (1..10).map { idx ->
            ChatMessage(
                role = AgentRole.TOOL,
                toolCallId = "hist-$idx",
                name = "watch_settings",
                content = """{"status":"opened"}""",
            )
        }
        val saved = (1..5).map {
            SavedReceipt(R.string.tool_chip_fs_read, ToolInvocationOutcome.REPORTED_OK, "fs.read")
        }

        val rows = buildInvocationEvidenceRows(history, completed, saved)
        val summary = summarizeInvocationEvidence(rows)

        assertEquals(20, rows.size)
        assertEquals(20, summary.totalCount)
        assertEquals(15, rows.count { it.source == InvocationEvidenceSource.LIVE_RESULT })
        assertEquals(5, rows.count { it.source == InvocationEvidenceSource.HISTORY })
        assertEquals(0, rows.count { it.source == InvocationEvidenceSource.SAVED_RECEIPT })
        assertEquals(ToolOutcomeStage.UNKNOWN, rows.first().stage)
        assertEquals(1, summary.unknown)
        assertEquals(14, summary.succeeded)
        assertEquals(5, summary.opened)
    }

    @Test
    fun sourceGuardEnforcesOfficialWearM3AndNoForbiddenApis() {
        val files = listOf(
            "src/main/java/com/example/myapplication/presentation/ui/settings/LocalTaskDetailsPage.kt",
            "src/main/java/com/example/myapplication/presentation/ui/settings/RunReceiptDetails.kt",
        )
        val forbidden = listOf(
            ".clickable(",
            ".background(",
            ".border(",
            "Canvas(",
            "Wear.Palette.Border",
            "LocalConfiguration",
        )
        for (path in files) {
            val cleaned = stripComments(readProjectFile(path))
            for (token in forbidden) {
                assertFalse("$path must not contain $token", cleaned.contains(token))
            }
        }
        val receiptSource = stripComments(readProjectFile(files[1]))
        assertTrue(receiptSource.contains("ToolOutcomeVerifier"))
        assertTrue(receiptSource.contains("TitleCard("))
        assertTrue(receiptSource.contains("Card("))
        assertTrue(receiptSource.contains("SettingsLayout.RowMinHeight"))

        val pageSource = stripComments(readProjectFile(files[0]))
        assertTrue(pageSource.contains("buildInvocationEvidenceRows("))
        assertTrue(pageSource.contains("summarizeInvocationEvidence("))
        assertTrue(pageSource.contains("InvocationEvidenceSummaryCard("))
        assertTrue(pageSource.contains("InvocationEvidenceCard("))
    }

    private fun stripComments(source: String): String = source
        .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
        .replace(Regex("//[^\\n]*"), " ")
}
