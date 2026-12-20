package com.example.myapplication.agent.broker

import org.junit.Assert.*
import org.junit.Test

class OwnerReviewProgressTest {
    private fun plan(zh: Boolean = false) = LocalModelReview(
        mapOf("a" to ReviewRoute("https://fixture.invalid/a", "A", "openai_chat"),
            "b" to ReviewRoute("https://fixture.invalid/b", "B", "openai_chat")),
        listOf("a", "b"), null, emptyMap(), 2, 4, 0, chinese = zh,
    )

    @Test fun distinguishesPreflightUnknownPartialAndExhaustionWithoutDiscardingProgress() {
        assertTrue(OwnerReviewProgress(plan()).finishFailure(false).content.startsWith(ReviewStatus.NOT_SENT.en))
        val sent = OwnerReviewProgress(plan())
        sent.dispatched()
        assertTrue(sent.finishFailure(false).content.startsWith(ReviewStatus.UNKNOWN.en))
        val partial = OwnerReviewProgress(plan())
        repeat(3) { partial.dispatched() }
        partial.accept("a", "first")
        partial.accept("b", "second")
        val block = partial.finishFailure(false)
        assertTrue(block.content.startsWith(ReviewStatus.PARTIAL.en))
        assertTrue(block.content.contains("1/2"))
        assertTrue(block.content.contains("Requests attempted: 3"))
        assertTrue(block.content.contains("second"))
        assertFalse(block.isStreaming)
        val limited = OwnerReviewProgress(plan())
        limited.dispatched()
        limited.accept("a", "kept")
        val stopped = limited.finishFailure(true)
        assertTrue(stopped.content.startsWith(ReviewStatus.BUDGET.en))
        assertTrue(stopped.content.contains("kept"))
    }

    @Test fun missingPrivateWorkspaceIsLocalizedAndCannotLookLikeARequestWasSent() {
        val cancelledBeforeDispatch = OwnerReviewProgress(plan(zh = true))
        val report = cancelledBeforeDispatch.workspaceUnavailable()
        assertTrue(report.content.startsWith(ReviewStatus.NOT_SENT.zh))
        assertTrue(report.content.contains("私有工作区不可用"))
        assertTrue(report.content.contains("已尝试发送：0 次"))
        assertFalse(report.isStreaming)
        assertEquals(report, cancelledBeforeDispatch.dispatched())
    }

    @Test fun stopAndCrashKeepOnlyLastKnownProgressAndStylesAreLocalized() {
        val live = OwnerReviewProgress(plan(zh = true))
        live.dispatched()
        live.accept("a", "第一条")
        val recovered = restoreInterruptedReview(live.snapshot())
        assertTrue(recovered.content.startsWith(ReviewStatus.INTERRUPTED.zh))
        assertTrue(recovered.content.contains("已尝试发送：1 次"))
        assertFalse(recovered.isStreaming)
        live.cancelled()
        assertTrue(live.accept("b", "must not publish").content.startsWith(ReviewStatus.CANCELLED.zh))
        assertFalse(live.snapshot().content.contains("must not publish"))
    }
}
