package com.example.myapplication.presentation.ui

/** 单一时钟，阶段交叠，转场时不重置进度。 */
internal object OnboardingTimeline {
    const val TileCount = 4
    const val ProjectName = "Wrist Agent"
    fun durationMs(enabled: Boolean): Int = if (enabled) 5500 else 0

    enum class Stage(private val start: Float, private val end: Float) {
        Gather(0f, 0.15f),
        Bloom(0.12f, 0.32f),
        Wave(0.32f, 0.44f),
        Mic(0.46f, 0.59f),
        Greeting(0.52f, 0.62f),
        Reply(0.63f, 0.74f),
        Ripple(0.52f, 0.77f),
        Brand(0.77f, 0.90f);

        fun at(progress: Float): Float {
            val x = ((progress - start) / (end - start)).coerceIn(0f, 1f)
            return x * x * (3f - 2f * x)
        }
    }
}

/** 仅给出本地练习反馈，坐标为 dp，不持有聊天或审批回调。 */
internal object OnboardingPractice {
    const val HoldMs = 340
    const val TrackDp = 96f
    const val ThumbDp = 40f

    fun travel(page: Int, dx: Float, dy: Float): Float = when (page) {
        2 -> -dy / 28f
        3 -> kotlin.math.abs(dx) / 36f
        4 -> ApprovalSliderLogic.progress(0f, dx, TrackDp, ThumbDp)
        else -> 0f
    }.coerceIn(0f, 1f)


    fun feedback(page: Int, dx: Float, dy: Float, ms: Long, threshold: Float): String? {
        val x = kotlin.math.abs(dx)
        val y = kotlin.math.abs(dy)
        val tap = x < 12f && y < 12f
        return when {
            page == 0 && tap && ms >= HoldMs -> "已练习松手发送"
            page == 1 && tap && ms < HoldMs -> "已练习轻触录音"
            page == 2 && dy < -28f && y > x * 1.35f -> "已练习打开设置"
            page == 3 && x > 18f && x > y * 1.35f -> "已展开键盘和管理"
            page == 4 && ApprovalSliderLogic.isRejectTap(dx, dy) -> "已练习拒绝"
            page == 4 && x > y && ApprovalSliderLogic.shouldAllow(
                travel(page, dx, dy), threshold,
            ) -> "已练习放行"
            else -> null
        }
    }
}
