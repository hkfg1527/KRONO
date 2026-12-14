package com.example.myapplication.presentation.ui.chat

import androidx.compose.animation.core.SpringSpec
import com.example.myapplication.presentation.ui.BottomBarVisualMetrics
import com.example.myapplication.presentation.ui.M3eMotionRole
import com.example.myapplication.presentation.ui.M3eMotionRouting
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 熔球过渡期的规格与交接规则（纯函数，JVM 可单测）。
 *
 * 官方口径（m3.material.io + wear material3 1.7.1 字节码）：
 *  - spatial 弹簧（0.70~0.80）会过冲；effects / standard 弹簧阻尼 = 1.0，完全无回弹；
 *  - 颜色 / 不透明度绝不许过冲；驱动"断开"的两球距离是几何分量，同样不许过冲。
 *
 * 真机症状（2026-12-12）：液桥在快断开的边缘弹三下才断开；白色按钮收回时直接变成黑色按钮。
 * 两条规格都走 [M3eMotionRouting] 的 DimensionalScale 档（1.0/500），不新增枚举、不写裸 spring。
 */
internal object WingLiquidMotion {

    // 只在双翼停稳、液桥完全透明时做一次预备动作。归白结束前回到原位。
    fun retractPulse(progress: Float, phase: Float): Float {
        if (progress < 1f - WingMotionGate.ProgressEpsilon) return 0f
        return smoothstep(0f, 0.5f, phase) * (1f - smoothstep(0.5f, 1f - RetractMergeTone, phase))
    }

    const val RetractOutsetDp = 1.8f
    const val RetractGrowth = 0.065f

    /** 落定后翼面描边淡入；飞行中翼面没有描边。 */
    fun surfaceAlpha(progress: Float, tone: Float = 1f): Float =
        smoothstep(0.94f, 1f, progress) * smoothstep(0.55f, 0.95f, tone)

    /** 图标等翼面实体到场后才淡入。 */
    fun iconAlpha(progress: Float, tone: Float = 1f): Float =
        smoothstep(0.62f, 0.80f, progress) * smoothstep(0.35f, 0.85f, tone)

    /**
     * 静息微放幅度：两翼收在主球里时主球比基准大 5%。
     *
     * 真机实测（2026-12-12）：静息主球可见半径 50px（25dp），两翼展开时 48px（24dp）——
     * 这 5% 是主球"呼吸"的那一档，展开/收回时连续变化，不是跳变。
     */
    const val ORB_REST_BOOST_MAX = 0.05f

    /**
     * 主球尺寸的"静息微放"倍率（纯函数，**唯一真源**）。
     *
     * 翼在场上（wingOpenMax→1）时是 1.0；翼收回主球（→0）后涨到 1.05。
     * 这个倍率同时作用于**实心主球盘**与**液桥层里的主球**（见 `orbRadiusScale` 的接线）：
     * 只喂给其中一处，两处半径就差 5%，交接的那一帧球会突然一变大小。
     */
    fun orbRestBoost(wingOpenMax: Float, collapseFraction: Float): Float =
        1f + ORB_REST_BOOST_MAX *
            (1f - wingOpenMax.coerceIn(0f, 1f)) *
            collapseFraction.coerceIn(0f, 1f)

    /**
     * 驱动"断开 / 融合"的两翼进度规格。
     *
     * 两球距离 = 进度 × 翼心偏移，进度过冲就等于距离过冲，颈部会反复形成 / 断开。
     * 所以它必须阻尼 1.0（单调、无回弹），两个方向同一条规格。
     */
    fun progressSpring(): SpringSpec<Float> = M3eMotionRouting.springFor(M3eMotionRole.DimensionalScale)

    /**
     * 翼面色调规格：effects 弹簧（阻尼 1.0，官方 expressive defaultEffects 首档 500）。
     *
     * 颜色与位移解耦：色调有自己的时钟，逐帧连续变化、绝不过冲。
     */
    fun toneSpec(): SpringSpec<Float> = M3eMotionRouting.springFor(M3eMotionRole.DimensionalScale)

    /**
     * 翼盘与主球刚好不再重叠的进度（由几何推出来，不是手调阈值）。
     *
     * offset·p = orbR + wingR·(WING_SCALE_START + (1 − WING_SCALE_START)·p)
     */
    fun discOverlapProgress(): Float {
        val orbR = BottomBarVisualMetrics.orbVisualRadiusDp
        val wingR = BottomBarVisualMetrics.wingVisualRadiusDp
        val offset = WingContainerTransformMath.WingCenterOffsetXDp.value
        val scaleStart = MetaballFieldMath.WING_SCALE_START
        val denominator = offset - wingR * (1f - scaleStart)
        if (denominator <= 0f) return 1f
        return ((orbR + wingR * scaleStart) / denominator).coerceIn(0f, 1f)
    }

    /**
     * 色调目标：0 = 液态白，1 = 落定深面。
     *
     * - 收回：恒为白 —— 按钮先变成白色，然后再融合进去；
     * - 展开：翼盘还压着主球时恒为白，离开主球之后才允许交给落定深面（连续渐变，不在阈值处切色）。
     */
    fun toneGoal(progress: Float, expanding: Boolean): Float = when {
        !expanding -> 0f
        progress >= discOverlapProgress() -> 1f
        else -> 0f
    }

    /**
     * 收回时翼盘起跑的门槛：色调里残留的深色不超过这个比例（10%）才算"已经变白"。
     *
     * 色调弹簧的尾巴很长（98% 归白要 260ms）；等它走完再融合，翼面会白着干等一百多毫秒。
     * 翼盘起跑后约 50ms 才与主球开始重叠，那时色调早已归零，观感仍是"先变白、再融合"。
     */
    const val RetractMergeTone = 0.1f

    /**
     * 临界阻尼弹道的初速夹取：保证"任何时刻改道都不越过落点"。
     *
     * 临界阻尼从静止出发严格单调；但若初速朝向目标且超过 ω0 × 剩余距离，仍会冲过头再弹回来。
     * 朝向目标的速度夹到临界值；背离目标的速度不动（保留动量，弹道先减速再折返）。
     */
    fun clampedInitialVelocity(current: Float, target: Float, velocity: Float, stiffness: Float): Float {
        val remaining = abs(target - current)
        if (remaining <= SettledEpsilon) return 0f
        if ((target - current) * velocity <= 0f) return velocity
        val critical = sqrt(stiffness) * remaining
        return velocity.coerceIn(-critical, critical)
    }

    /** 与 [com.example.myapplication.presentation.ui.chat.WingMotionGate.ProgressEpsilon] 同量级的到位判定。 */
    private const val SettledEpsilon = 1e-3f

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
