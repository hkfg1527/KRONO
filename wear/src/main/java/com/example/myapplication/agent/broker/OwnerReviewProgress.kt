package com.example.myapplication.agent.broker

import com.example.myapplication.agent.contract.ConversationBlock
import java.util.UUID

internal enum class ReviewStatus(val en: String, val zh: String) {
    RUNNING("Review in progress", "评审进行中"),
    NOT_SENT("No request was sent", "未发出请求"),
    UNKNOWN("Request attempted; result unknown", "已尝试发出请求，结果未知"),
    PARTIAL("Partially completed", "部分完成"),
    BUDGET("Request budget exhausted", "请求额度耗尽"),
    CANCELLED("Review cancelled", "评审已取消"),
    INTERRUPTED("Review interrupted; not retried", "评审已中断，未重试"),
    COMPLETED("Review completed", "评审已完成"),
    ;

    fun text(chinese: Boolean) = if (chinese) zh else en
}

/** One visible audit record per admitted task. Never inserted into model conversation history. */
internal class OwnerReviewProgress(private val plan: LocalModelReview) {
    private val id = OWNER_REVIEW_PREFIX + UUID.randomUUID() + if (plan.chinese) ":zh" else ":en"
    private val responses = mutableListOf<Pair<String, String>>()
    private var attempted = 0
    private var status = ReviewStatus.RUNNING
    private var synthesis: String? = null
    private var availabilityNote: String? = null

    @Synchronized fun dispatched(): ConversationBlock.Text {
        if (status == ReviewStatus.RUNNING) attempted++
        return snapshot()
    }

    @Synchronized fun accept(label: String, text: String): ConversationBlock.Text {
        if (status == ReviewStatus.RUNNING) responses += label.take(72) to text.take(950)
        return snapshot()
    }

    @Synchronized fun finishFailure(limited: Boolean): ConversationBlock.Text = finish(when {
        limited -> ReviewStatus.BUDGET
        responses.isNotEmpty() -> ReviewStatus.PARTIAL
        attempted > 0 -> ReviewStatus.UNKNOWN
        else -> ReviewStatus.NOT_SENT
    })

    @Synchronized fun workspaceUnavailable(): ConversationBlock.Text {
        if (status == ReviewStatus.RUNNING) {
            availabilityNote = if (plan.chinese) "本任务的私有工作区不可用。请检查可用存储空间后重新确认。"
                else "The private task workspace is unavailable. Check local storage and confirm again."
        }
        return finish(ReviewStatus.NOT_SENT)
    }

    @Synchronized fun cancelled(): ConversationBlock.Text {
        status = ReviewStatus.CANCELLED
        return snapshot()
    }

    @Synchronized fun finish(next: ReviewStatus, summary: String? = null): ConversationBlock.Text {
        if (status == ReviewStatus.RUNNING) {
            status = next
            synthesis = summary?.take(1_500)
        }
        return snapshot()
    }

    @Synchronized fun snapshot() = ConversationBlock.Text(id, buildString {
        appendLine(status.text(plan.chinese))
        val rounds = responses.size / plan.reviewers.size
        appendLine(if (plan.chinese)
            "已完成轮次：$rounds/${plan.rounds} · 已尝试发送：$attempted 次"
        else "Rounds completed: $rounds/${plan.rounds} · Requests attempted: $attempted")
        availabilityNote?.let { appendLine(it) }
        responses.forEachIndexed { index, (label, text) ->
            appendLine("${index + 1}. $label")
            appendLine(text)
        }
        synthesis?.let {
            appendLine(if (plan.chinese) "主模型综合" else "Main model synthesis")
            appendLine(it)
        }
    }.trimEnd(), isStreaming = status == ReviewStatus.RUNNING)
}

internal fun List<ConversationBlock>.withReviewReport(report: ConversationBlock.Text): List<ConversationBlock> =
    filterNot { it.id == report.id } + report

internal fun restoreInterruptedReview(block: ConversationBlock.Text): ConversationBlock.Text {
    if (!block.id.startsWith(OWNER_REVIEW_PREFIX)) return block.copy(isStreaming = false)
    val title = ReviewStatus.INTERRUPTED.text(block.id.endsWith(":zh"))
    val details = block.content.substringAfter('\n', missingDelimiterValue = "")
    return block.copy(content = if (details.isEmpty()) title else "$title\n$details", isStreaming = false)
}
