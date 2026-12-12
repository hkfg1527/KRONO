package com.example.myapplication.presentation.ui.chat

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 绒球（融球 metaball）最简体积版的距离场与弹簧参数纯函数。
 *
 * 设计冻结口径（见 `PROJECT-2026-12-06.md` §9 与 `SESSION-2026-12-07-303.md` §9.1）：
 * - 左右两翼同时展开时共 5 个距离场（1 主球 + 2 侧翼 + 2 断桥卫星珠），单 pass AGSL SDF 即可，成本可忽略；
 * - 所有过冲只进入 shader 半径/位置参数，绝不碰布局 `scale`（守 `WearTokens.kt:104` 红线）；
 * - `animationsEnabled = false` 或两端完全落定静止时关闭 shader（零空闲开销）。
 */
data class MetaballCircle(
    val x: Float = 0f,
    val y: Float = 0f,
    val radius: Float = 0f,
)

data class MetaballFieldSnapshot(
    val active: Boolean = false,
    val orb: MetaballCircle = MetaballCircle(),
    val leftWing: MetaballCircle = MetaballCircle(),
    val rightWing: MetaballCircle = MetaballCircle(),
    val leftBead: MetaballCircle = MetaballCircle(),
    val rightBead: MetaballCircle = MetaballCircle(),
    val smoothK: Float = 0f,
    val reverseMergeActive: Boolean = false,
)

object MetaballFieldMath {

    const val BREAK_THRESHOLD = 0.68f
    const val SETTLED_EPSILON = 0.005f
    const val REVERSE_MERGE_ENTER_PROGRESS = 0.88f
    const val REVERSE_MERGE_EXIT_PROGRESS = 0.12f
    /** 平滑系数比例：收紧至 0.82× 主球半径，拉丝颈部纤细利落且不断层，绝不糊成臃肿大球。 */
    private const val SMOOTH_K_RATIO = 0.82f
    private const val REVERSE_MERGE_SMOOTH_K_RATIO = 0.85f
    private const val MAX_STRETCH_SHRINK = 0.05f
    private const val MAX_IMPACT_SWELL = 0.008f
    const val BRIDGE_FADE_START = 0.94f

    fun openingBeadProgress(wing: Float): Float =
        ((wing - BREAK_THRESHOLD) / (BRIDGE_FADE_START - BREAK_THRESHOLD)).coerceIn(0f, 1f)

    /**
     * 两翼起飞时的视觉尺度：0.88f -> 1.0f，以左右平移为主、轻微放大，展现丝滑滑出感。
     */
    const val WING_SCALE_START = 0.88f

    /** 翼进度 -> 视觉尺度：位移吃弹性，尺度只做轻微放大（单调、两端夹取）。 */
    fun wingScaleOf(progress: Float): Float =
        WING_SCALE_START + (1f - WING_SCALE_START) * progress.coerceIn(0f, 1f)

    /** 多项式 smooth-min（Inigo Quilez 经典公式）：k<=0 时退化为普通 min。 */
    fun smoothMin(d1: Float, d2: Float, k: Float): Float {
        if (k <= 0f) return min(d1, d2)
        val h = max(k - abs(d1 - d2), 0f) / k
        return min(d1, d2) - h * h * k * 0.25f
    }

    /** 侧翼进度跨越断桥阈值时，桥体拉断并在断点侧冒出卫星小珠。 */
    fun isBrokenOff(progress: Float): Boolean = progress >= BREAK_THRESHOLD

    /** 反向合拢时是否正经过连接/拉丝重融区间。 */
    fun inReverseMergeZone(progress: Float): Boolean =
        progress in REVERSE_MERGE_EXIT_PROGRESS..REVERSE_MERGE_ENTER_PROGRESS

    /** 拉伸内收 5%，断桥后仅保留亚像素级的体积补偿。 */
    fun orbRadiusMultiplier(
        wingStretchProgress: Float,
        beadImpactProgress: Float,
    ): Float {
        val stretchFactor = (wingStretchProgress.coerceIn(0f, BREAK_THRESHOLD) / BREAK_THRESHOLD)
        val shrink = MAX_STRETCH_SHRINK * sin(stretchFactor * PI).toFloat()

        val p = beadImpactProgress.coerceIn(0f, 1f)
        val swell = if (p in 0.72f..0.999f) {
            val phase = (p - 0.72f) / 0.28f
            MAX_IMPACT_SWELL * sin(phase * PI).toFloat()
        } else {
            0f
        }
        return (1f - shrink + swell).coerceIn(0.90f, 1.10f)
    }

    /**
     * 主球当前那一帧的液态形变倍率（**唯一真源**，纯函数）。
     *
     * 调用方把同一个倍率同时喂给两处，否则"实心主球盘"与"液桥层里的主球"会一大一小，
     * 交接处就是一条看得见的台阶：
     *  - 液桥层：[evaluate] 用它算 `orb.radius`；
     *  - 实心主球盘：`BottomInteractiveBlock` 用它算贴边弧条的直径。
     *
     * 方向口径（2026-12-12 真机）：**收回方向不形变**。拉伸内收表达的是"表面张力把体积拉走"，
     * 只有翼在往外飞时才成立；翼收回时体积正在回来，主球再缩一下就是"白球突然缩一下再变大"
     * 那个脉冲（实测半径 48px → 46.5px → 50.4px）。收回方向主球的尺寸变化全部交给
     * [com.example.myapplication.presentation.ui.chat.WingLiquidMotion.orbRestBoost] 的静息微放，
     * 单调、只涨不缩。
     */
    fun orbDeformScale(
        leftProgress: Float,
        rightProgress: Float,
        leftBeadProgress: Float,
        rightBeadProgress: Float,
        collapsing: Boolean,
    ): Float {
        // 收回方向：恒等。拉伸内收/受击外鼓都是"翼在飞"的语言，收回时翼正在归位，
        // 主球再缩一下就是真机上那个 48px → 46.5px → 50.4px 的脉冲。
        // 珠进度也不参与：外鼓的窗口在 p < 0.12 时被反向融合区裁断（25.9dp → 25.1dp 的台阶），
        // 主球要的是收回期间单调，不是再演一次撞击。
        if (collapsing) return 1f

        val stretchLeft = if (!isBrokenOff(leftProgress)) leftProgress.coerceAtLeast(0f) else 0f
        val stretchRight = if (!isBrokenOff(rightProgress)) rightProgress.coerceAtLeast(0f) else 0f
        val maxImpact = max(
            if (isBrokenOff(leftProgress)) leftBeadProgress else 0f,
            if (isBrokenOff(rightProgress)) rightBeadProgress else 0f,
        )
        val radius = orbRadiusMultiplier(max(stretchLeft, stretchRight), maxImpact)
        if (radius <= 1f) return radius
        val remaining = 1f - openingBeadProgress(max(leftProgress, rightProgress))
        return 1f + (radius - 1f) * remaining
    }

    fun evaluate(
        centerX: Float,
        centerY: Float,
        orbBaseRadiusPx: Float,
        wingBaseRadiusPx: Float,
        wingMaxOffsetPx: Float,
        leftProgress: Float,
        rightProgress: Float,
        leftBeadProgress: Float,
        rightBeadProgress: Float,
        animationsEnabled: Boolean,
        collapsing: Boolean = false,
    ): MetaballFieldSnapshot {
        if (!animationsEnabled || orbBaseRadiusPx <= 0f || wingBaseRadiusPx <= 0f) {
            return MetaballFieldSnapshot(active = false)
        }

        val leftMotionActive = leftProgress > 0.02f &&
            (collapsing ||
                abs(leftProgress - 1f) > SETTLED_EPSILON ||
                (leftBeadProgress > 0f && leftBeadProgress < 1f - SETTLED_EPSILON))
        val rightMotionActive = rightProgress > 0.02f &&
            (collapsing ||
                abs(rightProgress - 1f) > SETTLED_EPSILON ||
                (rightBeadProgress > 0f && rightBeadProgress < 1f - SETTLED_EPSILON))

        if (!leftMotionActive && !rightMotionActive) {
            return MetaballFieldSnapshot(active = false)
        }

        val reverseMergeActive = collapsing &&
            (inReverseMergeZone(leftProgress) || inReverseMergeZone(rightProgress))

        val orbRadius = orbBaseRadiusPx * orbDeformScale(
            leftProgress = leftProgress,
            rightProgress = rightProgress,
            leftBeadProgress = leftBeadProgress,
            rightBeadProgress = rightBeadProgress,
            collapsing = collapsing,
        )

        val leftAlpha = leftProgress.coerceIn(0f, 1f)
        val rightAlpha = rightProgress.coerceIn(0f, 1f)
        val leftWing = if (leftAlpha > 0.02f) {
            MetaballCircle(
                x = centerX - wingMaxOffsetPx * leftProgress,
                y = centerY,
                radius = wingBaseRadiusPx * wingScaleOf(leftProgress),
            )
        } else {
            MetaballCircle()
        }
        val rightWing = if (rightAlpha > 0.02f) {
            MetaballCircle(
                x = centerX + wingMaxOffsetPx * rightProgress,
                y = centerY,
                radius = wingBaseRadiusPx * wingScaleOf(rightProgress),
            )
        } else {
            MetaballCircle()
        }

        val leftBead = evaluateBead(
            centerX = centerX,
            centerY = centerY,
            directionSign = -1f,
            wingMaxOffsetPx = wingMaxOffsetPx,
            wingBaseRadiusPx = wingBaseRadiusPx,
            wingProgress = leftProgress,
            beadProgress = leftBeadProgress,
            collapsing = collapsing,
        )
        val rightBead = evaluateBead(
            centerX = centerX,
            centerY = centerY,
            directionSign = 1f,
            wingMaxOffsetPx = wingMaxOffsetPx,
            wingBaseRadiusPx = wingBaseRadiusPx,
            wingProgress = rightProgress,
            beadProgress = rightBeadProgress,
            collapsing = collapsing,
        )

        val smoothK = orbBaseRadiusPx *
            if (reverseMergeActive) REVERSE_MERGE_SMOOTH_K_RATIO else SMOOTH_K_RATIO
        return MetaballFieldSnapshot(
            active = true,
            orb = MetaballCircle(centerX, centerY, orbRadius),
            leftWing = leftWing,
            rightWing = rightWing,
            leftBead = leftBead,
            rightBead = rightBead,
            smoothK = smoothK,
            reverseMergeActive = reverseMergeActive,
        )
    }

    private fun evaluateBead(
        centerX: Float,
        centerY: Float,
        directionSign: Float,
        wingMaxOffsetPx: Float,
        wingBaseRadiusPx: Float,
        wingProgress: Float,
        beadProgress: Float,
        collapsing: Boolean,
    ): MetaballCircle {
        if (beadProgress >= 1f - SETTLED_EPSILON) {
            return MetaballCircle()
        }
        val p = beadProgress.coerceIn(0f, 1f)
        if (collapsing) {
            if (!inReverseMergeZone(wingProgress)) return MetaballCircle()
            val bridgeReachX = centerX + directionSign * (wingMaxOffsetPx * wingProgress * 0.62f)
            val beadX = bridgeReachX + (centerX - bridgeReachX) * (p * 0.55f)
            val beadRadius = wingBaseRadiusPx * 0.34f * (1f - p * 0.65f)
            return if (beadRadius > 0.5f) {
                MetaballCircle(x = beadX, y = centerY, radius = beadRadius)
            } else {
                MetaballCircle()
            }
        }
        if (!isBrokenOff(wingProgress)) {
            return MetaballCircle()
        }
        val breakPointX = centerX + directionSign * (wingMaxOffsetPx * BREAK_THRESHOLD * 0.85f)
        val beadX = breakPointX + (centerX - breakPointX) * p
        val beadRadius = wingBaseRadiusPx * 0.30f * (1f - p * 0.82f)
        return if (beadRadius > 0.5f) {
            MetaballCircle(x = beadX, y = centerY, radius = beadRadius)
        } else {
            MetaballCircle()
        }
    }
}
