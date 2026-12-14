package com.example.myapplication.presentation.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「追加后到底要不要跟」的判据（老缺陷：失败提示追加后阅读镜头不跟，三次假设全被证伪）。
 *
 * 真机事实（docs/SESSION-2026-12-08-315.md §3.2）：发送失败 → AgentDispatcher 追加一条
 * 「未配置 API Key…」提示，它落在视口下方，t+6s 仍不可见；手动滑一下就能看到完整卡片 ——
 * 说明布局放得下，是**跟随判据**有问题。
 *
 * 三次真机实验（去掉 key 门 / 清 followRequests 时机 / isStoppedForTurn 复位）都证伪了，
 * 所以这次先把判据抽成纯函数钉在 JVM 上，再接到 Compose —— 判据本身必须对"失败提示"这条路径
 * 给出跟随，否则接多少根线都没用。
 */
class ConversationFollowPolicyTest {

    /**
     * 失败提示这条路径必须跟随。
     *
     * 输入即真机时序：追加前 2 条、追加后 3 条（提示作为末尾 item）、用户没滚走、
     * 追加前主人正贴着底看、回合已结束（不是流式）。
     */
    @Test
    fun theFailureBannerAppendMustBringTheNewestItemIntoView() {
        val follow = ConversationFollowPolicy.shouldFollow(
            previousItemCount = 2,
            currentItemCount = 3,
            userScrolledAway = false,
            atBottomBeforeAppend = true,
            streaming = false,
        )
        assertTrue("失败提示追加后必须跟随到最新一条，否则主人永远看不到它", follow)
    }

    /** 用户自己滚走过：永远不跟（拖拽和表冠都是用户的手，镜头不许抢方向）。 */
    @Test
    fun anAppendNeverYanksTheListWhileTheReaderScrolledAway() {
        assertFalse(
            "用户滚走过，普通追加不跟",
            ConversationFollowPolicy.shouldFollow(2, 3, userScrolledAway = true, atBottomBeforeAppend = true, streaming = false),
        )
        assertFalse(
            "用户滚走过，流式追加同样不跟",
            ConversationFollowPolicy.shouldFollow(2, 3, userScrolledAway = true, atBottomBeforeAppend = false, streaming = true),
        )
        assertFalse(
            "用户滚走过，追加 5 条也不跟",
            ConversationFollowPolicy.shouldFollow(2, 7, userScrolledAway = true, atBottomBeforeAppend = true, streaming = true),
        )
    }

    /** 没有追加（条目数没长 / 变少）→ 一帧都不动。 */
    @Test
    fun nothingAppendedMeansNoFollow() {
        for (count in listOf(0, 1, 5)) {
            assertFalse(
                "条目数没长（$count）不该跟随",
                ConversationFollowPolicy.shouldFollow(count, count, userScrolledAway = false, atBottomBeforeAppend = true, streaming = true),
            )
        }
        assertFalse(
            "条目变少（清空 / 换会话）更不该跟随",
            ConversationFollowPolicy.shouldFollow(6, 2, userScrolledAway = false, atBottomBeforeAppend = true, streaming = false),
        )
    }

    /**
     * 流式期间不能依赖"贴底"探针：结尾一直在长，探针读到的是上一帧的旧值。
     *
     * 主人没有用滚动手势表达过离开意愿（[ConversationFollowPolicy.shouldFollow] 的
     * userScrolledAway = false），这时候跟到底才是他要的；而回合已经结束、又不在底部时，
     * 这条追加不动他的视野（可能是在读历史）。
     */
    @Test
    fun duringAStreamingTurnAStaleBottomProbeDoesNotCancelTheFollow() {
        assertTrue(
            "流式中，探针读到上一帧的「没贴底」也要跟",
            ConversationFollowPolicy.shouldFollow(3, 4, userScrolledAway = false, atBottomBeforeAppend = false, streaming = true),
        )
        assertFalse(
            "回合已结束且不在底部：不抢",
            ConversationFollowPolicy.shouldFollow(3, 4, userScrolledAway = false, atBottomBeforeAppend = false, streaming = false),
        )
    }

    /** 失败提示是独立 item，所以它必须被算进条目数 —— 否则任何条目数触发器都不会响。 */
    @Test
    fun theErrorBannerCountsAsAnItemSoTheTriggerFires() {
        assertEquals(3, ConversationFollowPolicy.listItemCount(itemCount = 3, errorBannerVisible = false))
        assertEquals(4, ConversationFollowPolicy.listItemCount(itemCount = 3, errorBannerVisible = true))
        assertEquals(1, ConversationFollowPolicy.listItemCount(itemCount = 0, errorBannerVisible = true))
    }

    @Test fun cameraTracksOnlyOverflowAndYieldsToReader() {
        assertEquals(0, ConversationFollowPolicy.tailDelta(200, 232, false))
        assertEquals(38, ConversationFollowPolicy.tailDelta(270, 232, false))
        assertEquals(0, ConversationFollowPolicy.tailDelta(270, 232, true))
    }
}
