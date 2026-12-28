package com.example.myapplication.presentation.ui.chat

import com.example.myapplication.presentation.ui.theme.Wear
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 文字输入卡「中间那片空白」的布局契约（纯策略层，JVM 可单测）。
 *
 * 改动前的事实：192dp 屏卡片高 153.6dp，卡内可用 143.6dp；可滚动列实得 108.6dp，
 * 内容只有输入框 36 + 间距 3 + 选图行 32 = 71dp，残余 37.6dp（占卡高 24.5%）堆在
 * 「选图行」与「发送/取消行」之间 —— 根因是 [MultimodalDialogLayoutPolicy] 在 compact 档
 * 把输入框上界死锁在 36dp，明明还剩 73.6dp。
 *
 * 本文件钉住两条新契约：
 * 1. 输入框上界必须吃满卡内剩余高度（容差 [maxBlankDp]）；
 * 2. 空草稿态「非输入项 + 输入框」必须撑满卡片，卡内空白 ≤ 8dp。
 */
class MultimodalDialogLayoutPolicyTest {

    /** 192dp 小圆屏（384px ÷ 2.0）实测卡片高，与 WingDialogCardMetricsTest 同一口径。 */
    private val cardHeight192 = 153.6f

    /** 240dp 圆屏卡片高：240 − 2×10%×240 = 192dp。 */
    private val cardHeight240 = 192f

    /** 卡内允许残留的最大空白。主人原话「中间留那么大空档干什么」，8dp 是唯一可接受的收尾余量。 */
    private val maxBlankDp = 8f

    private fun blankDp(spec: MultimodalDialogLayoutSpec, cardHeightDp: Float): Float =
        cardHeightDp - spec.totalRequiredNonInputDp - spec.inputMinHeightDp

    @Test
    fun emptyDraftOn192dpCard_theInputSwallowsTheWholeSlack() {
        val spec = MultimodalDialogLayoutPolicy.compute(
            availableCardHeightDp = cardHeight192,
            hasAttachments = false,
            hasSecondaryRow = true,
            imeVisible = false,
        )
        val remaining = cardHeight192 - spec.totalRequiredNonInputDp

        assertTrue(
            "无附件时输入框上界必须覆盖剩余高度 ${remaining}dp（容差 ${maxBlankDp}dp），" +
                "实际 ${spec.inputMaxHeightDp}dp —— compact 档的 36dp 硬上界就是空白的根因",
            spec.inputMaxHeightDp >= remaining - maxBlankDp
        )
        assertTrue(
            "空草稿卡内空白 ${blankDp(spec, cardHeight192)}dp 必须 ≤ ${maxBlankDp}dp（改动前 37.6dp）",
            blankDp(spec, cardHeight192) <= maxBlankDp
        )
        assertTrue("吃满剩余高度不等于撑破卡片", spec.fitsWithoutClipping)
        assertTrue(
            "上界不得低于下界（否则 heightIn 约束自相矛盾）",
            spec.inputMaxHeightDp >= spec.inputMinHeightDp
        )
        assertTrue("输入框不许为了填空反而低于 24dp 可用行高", spec.inputMinHeightDp >= 24f)
    }

    @Test
    fun emptyDraftOnWideScreenCard_alsoFillsTheSlack() {
        // 差异化数据：240dp 圆屏（卡片 192dp）是常规档，空白根因同样存在（32dp），必须一并收掉
        val spec = MultimodalDialogLayoutPolicy.compute(
            availableCardHeightDp = cardHeight240,
            hasAttachments = false,
            hasSecondaryRow = true,
            imeVisible = false,
        )
        val remaining = cardHeight240 - spec.totalRequiredNonInputDp

        assertTrue(
            "常规档输入框上界 ${spec.inputMaxHeightDp}dp 同样要吃满剩余 ${remaining}dp",
            spec.inputMaxHeightDp >= remaining - maxBlankDp
        )
        assertTrue(
            "常规档卡内空白 ${blankDp(spec, cardHeight240)}dp 必须 ≤ ${maxBlankDp}dp",
            blankDp(spec, cardHeight240) <= maxBlankDp
        )
        assertTrue(spec.fitsWithoutClipping)
    }

    @Test
    fun attachmentRowsStillFitWithoutClipping() {
        // 有附件时不许因为输入框变大而裁掉缩略图或按钮行
        val withThumb = MultimodalDialogLayoutPolicy.compute(
            availableCardHeightDp = cardHeight192,
            hasAttachments = true,
            hasSecondaryRow = true,
            imeVisible = false,
        )
        assertTrue(withThumb.fitsWithoutClipping)
        assertTrue(withThumb.thumbnailStripHeightDp > 0f)
        assertTrue(withThumb.actionButtonHeightDp >= 28f)
        assertTrue(withThumb.inputMinHeightDp >= 24f)
        assertTrue(
            "有附件时空白 ${blankDp(withThumb, cardHeight192)}dp 也必须 ≤ ${maxBlankDp}dp",
            blankDp(withThumb, cardHeight192) <= maxBlankDp
        )
    }

    @Test
    fun imeCompressionKeepsTheActionRowInsideTheCard() {
        // 仓内既有 IME 压缩样本：136dp（MultimodalInputUiTest 同口径）
        val spec = MultimodalDialogLayoutPolicy.compute(
            availableCardHeightDp = 136f,
            hasAttachments = true,
            hasSecondaryRow = true,
            imeVisible = true,
        )
        assertTrue("输入法压缩时输入框 + 非输入项必须仍在卡内（按钮才能点）", spec.fitsWithoutClipping)
        assertTrue(spec.inputMinHeightDp >= 24f)
        assertTrue(spec.actionButtonHeightDp >= 28f)
        assertTrue(spec.thumbnailStripHeightDp >= 22f)
        assertTrue(
            "压缩档残高全部给输入框，空白 ${blankDp(spec, 136f)}dp ≤ ${maxBlankDp}dp",
            blankDp(spec, 136f) <= maxBlankDp
        )
    }

    @Test
    fun squeezedCardFallsBackToTheScrollableFloorInsteadOfClipping() {
        // 边界：卡被压到 90dp 时剩下 18dp，不可能再喂满输入框 —— 必须退回 24dp 可用行高
        // 并显式报告 fitsWithoutClipping = false，由外层 verticalScroll 兜底，绝不静默裁切
        val spec = MultimodalDialogLayoutPolicy.compute(
            availableCardHeightDp = 90f,
            hasAttachments = false,
            hasSecondaryRow = true,
            imeVisible = true,
        )
        assertEquals("挤压时输入框回到 24dp 可用行高", 24f, spec.inputMinHeightDp, 0.01f)
        assertFalse("撑不下就要如实报告，交给滚动兜底", spec.fitsWithoutClipping)
    }

    @Test
    fun normalCardPaddingMatchesActualSpaceSmSoSecondaryRowIsNeverClipped() {
        // 实机 OPPO OWW251（233dp 圆屏）卡片高 = 233 * 0.8 = 186.4dp（常规档）。
        // 当前外层用 Wear.Space.Sm；策略必须与两侧内边距、两道行距及操作行高度保持一致。
        val cardHeight233 = 233f * 0.8f
        val spec = MultimodalDialogLayoutPolicy.compute(
            availableCardHeightDp = cardHeight233,
            hasAttachments = false,
            hasSecondaryRow = true,
            imeVisible = false,
        )
        val realNonInputDp =
            Wear.Space.Sm.value * 2f + Wear.Space.Xs.value * 2f + spec.actionButtonHeightDp * 2f
        assertTrue(
            "常规档 nonInput(${spec.totalRequiredNonInputDp}dp) 不得低于实际占用(${realNonInputDp}dp)",
            spec.totalRequiredNonInputDp + 0.01f >= realNonInputDp
        )
        assertTrue(
            "实际总高(${realNonInputDp + spec.inputMinHeightDp}dp) 不得超过卡片高(${cardHeight233}dp)",
            realNonInputDp + spec.inputMinHeightDp <= cardHeight233 + 0.01f
        )
    }
}
