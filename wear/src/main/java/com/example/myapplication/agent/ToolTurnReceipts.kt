package com.example.myapplication.agent

import org.json.JSONObject
import java.util.Locale

/** Bounded, local summary of what the dispatcher actually observed. Neither a
 * model's final claim nor a transport timeout is evidence of completed work. */
internal class ToolTurnReceipts(private val detailLimit: Int = 12) {
    internal enum class Outcome(val label: String) {
        REPORTED_OK("工具报告成功"), FAILED("失败"), DECLINED("已拒绝"), UNKNOWN("结果未确认"), NOT_RUN("未执行")
    }
    private val counts = IntArray(Outcome.entries.size)
    private val recent = ArrayDeque<Pair<String, Outcome>>()

    fun record(name: String, outcome: Outcome) {
        counts[outcome.ordinal]++
        if (detailLimit < 1) return
        if (recent.size == detailLimit) recent.removeFirst()
        recent.addLast(name.take(64).filter { it.isLetterOrDigit() || it in "_.-" } to outcome)
    }

    fun receipt(result: ToolResult): Outcome =
        classify(result.output, result.isError).also { record(result.toolName, it) }

    companion object {
        internal fun isUnconfirmed(message: ChatMessage): Boolean =
            message.role == AgentRole.TOOL && message.toolError == true &&
                !message.toolCallId.isNullOrBlank() && message.content?.let { classify(it, true) == Outcome.UNKNOWN } == true

        private fun classify(output: String, isError: Boolean): Outcome {
            val text = output.trimStart()
            val json = if (text.startsWith("{")) runCatching { JSONObject(text) }.getOrNull() else null
            val status = json?.optString("status")
            val type = json?.optString("error_type")
            val outcomeStage = json?.optString("outcome_stage")?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val outcomeVerified = json?.takeIf { it.has("outcome_verified") && !it.isNull("outcome_verified") }
                ?.opt("outcome_verified") as? Boolean
            return when {
                type in setOf("tool_result_unknown", "tool_audit_unavailable") -> Outcome.UNKNOWN
                outcomeStage == "failed" -> Outcome.FAILED
                outcomeStage == "unsupported" -> Outcome.NOT_RUN
                outcomeStage == "succeeded" ->
                    if (outcomeVerified == true) Outcome.REPORTED_OK else Outcome.UNKNOWN
                outcomeStage.isNotEmpty() || outcomeVerified == false -> Outcome.UNKNOWN
                status in setOf(
                        "unknown", "requested", "partial", "running", "pending",
                        "needs_user_confirmation", "opened", "accepted",
                    ) ||
                    text.startsWith("[partial output:") || text.contains("[partial preview; not proof of tool success]") -> Outcome.UNKNOWN
                status == "rejected" -> Outcome.DECLINED
                isError || status in setOf("error", "failed", "http_error") -> Outcome.FAILED
                else -> Outcome.REPORTED_OK
            }
        }
    }

    fun incompleteSummary(): String? {
        if (Outcome.entries.none { it != Outcome.REPORTED_OK && counts[it.ordinal] > 0 }) return null
        val totals = Outcome.entries.filter { counts[it.ordinal] > 0 }
            .joinToString(" · ") { "${it.label} ${counts[it.ordinal]}" }
        return buildString {
            append("工具回执：").append(totals)
            if (recent.isNotEmpty()) append("\n").append(recent.joinToString("；") { (name, result) -> "$name：${result.label}" })
            if (counts[Outcome.UNKNOWN.ordinal] > 0) append("\n请先核对结果，不要直接重试。")
        }
    }
}
