package com.example.myapplication.presentation.ui

import kotlin.math.cos
import kotlin.math.sin

/** 单一时钟驱动 KRONO 品牌启动：逐字浮现 → KRON 退场 → 尾字 O 居中放大为表盘 → 实心化并落位至首课主键。 */
internal object OnboardingTimeline {
    const val ProjectName = "KRONO"
    const val Subtitle = "腕上独立智能体"
    const val HeroIndex = 4

    private const val CharStartBase = 0.06f
    private const val CharStagger = 0.055f
    private const val CharEnterSpan = 0.10f
    private const val HeroRingStartFraction = 0.058f
    private const val HeroWatchRadiusFraction = 0.22f

    fun durationMs(enabled: Boolean): Int = if (enabled) 5200 else 0

    // 欠阻尼弹簧的阶跃响应。末段消掉残余振幅，避免切换绘制层时跳动。
    fun pop(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        val tail = ((1f - x) / 0.37f).coerceIn(0f, 1f)
        val envelope = kotlin.math.exp(-6.65f * x) * tail * tail * (3f - 2f * tail)
        return 1f - envelope * (cos(9.3f * x) + 6.65f / 9.3f * sin(9.3f * x))
    }

    // 接缝只合拢一次，不允许弹簧的过冲让元素越过目标中心。
    fun join(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    fun charEnter(index: Int, p: Float): Float {
        val start = CharStartBase + index * CharStagger
        return ((p - start) / CharEnterSpan).coerceIn(0f, 1f)
    }

    fun charAlpha(index: Int, p: Float): Float {
        val enter = (charEnter(index, p) * 3.5f).coerceIn(0f, 1f)
        return if (index == HeroIndex) {
            enter * heroGlyphAlpha(p)
        } else {
            val retreat = (1f - Stage.Retreat.at(p) * 1.45f).coerceIn(0f, 1f)
            enter * retreat
        }
    }

    fun charOffsetUnits(index: Int, p: Float): Float {
        val base = (index - 2).toFloat()
        return if (index == HeroIndex) {
            base * (1f - join(Stage.HeroFocus.at(p)))
        } else {
            val distance = (HeroIndex - index).toFloat()
            base - distance * 0.55f * join(Stage.Retreat.at(p))
        }
    }

    fun charScale(index: Int, p: Float): Float {
        val enterScale = 0.78f + 0.22f * pop(charEnter(index, p))
        return if (index == HeroIndex) {
            enterScale
        } else {
            enterScale * (1f - 0.34f * join(Stage.Retreat.at(p)))
        }
    }

    fun subtitleAlpha(p: Float): Float {
        val enter = join(Stage.Subtitle.at(p))
        val exit = (1f - Stage.Retreat.at(p) * 2.2f).coerceIn(0f, 1f)
        return enter * exit
    }

    /** 尾字 O 先叠出同半径圆环再淡出字形，杜绝字体放大锯齿和空帧闪黑。 */
    fun heroGlyphAlpha(p: Float): Float {
        val morph = Stage.Morph.at(p)
        return if (morph <= 0.5f) 1f else (1f - (morph - 0.5f) * 2f).coerceIn(0f, 1f)
    }

    fun heroRingAlpha(p: Float): Float {
        val morph = Stage.Morph.at(p)
        return if (morph >= 0.5f) 1f else (morph * 2f).coerceIn(0f, 1f)
    }

    fun heroRingRadiusFraction(p: Float): Float {
        val expand = Stage.Expand.at(p)
        val eased = join(expand) * 0.86f + pop(expand) * 0.14f
        return HeroRingStartFraction + (HeroWatchRadiusFraction - HeroRingStartFraction) * eased
    }

    fun watchDetailAlpha(p: Float): Float {
        val appear = join(Stage.Watch.at(p))
        val hide = join((Stage.Solidify.at(p) * 1.15f).coerceIn(0f, 1f))
        return appear * (1f - hide)
    }

    fun solidFillProgress(p: Float): Float = join(Stage.Solidify.at(p))

    fun micVisibility(p: Float): Float = join(Stage.Dock.at(p))

    enum class Stage(private val start: Float, private val end: Float) {
        Reveal(0.04f, 0.40f),
        Subtitle(0.28f, 0.42f),
        Retreat(0.48f, 0.66f),
        HeroFocus(0.50f, 0.72f),
        Morph(0.56f, 0.68f),
        Expand(0.60f, 0.80f),
        Watch(0.62f, 0.76f),
        Solidify(0.78f, 0.90f),
        Dock(0.86f, 1.00f);

        fun at(progress: Float): Float = ((progress - start) / (end - start)).coerceIn(0f, 1f)
        fun bounce(progress: Float): Float = pop(at(progress))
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
