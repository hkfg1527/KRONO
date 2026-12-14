package com.example.myapplication.presentation.ui.chat

import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb

/**
 * 纯 SDF（无 blur）AGSL `RuntimeShader` 融球层。
 *
 * 画在两翼与主键的**下方**，负责拉丝颈部、断桥卫星珠、主球受击外鼓与亮色高光轮廓；
 * 设备/Robolectric 不支持或编译失败时 `try/catch` 自动静默退化，只画原本的圆形按钮，绝不崩溃。
 *
 * 逐帧参数以 lambda 传入、在**绘制阶段**求值：进度是 `Animatable`，在组合期读一次就等于整块每帧重组。
 */
private const val METABALL_AGSL = """
uniform float3 uOrb;
uniform float3 uWingL;
uniform float3 uWingR;
uniform float3 uBeadL;
uniform float3 uBeadR;
uniform float uSmoothK;
// 颜色 uniform 必须显式声明 layout(color)：否则 setColorUniform 会抛
// IllegalArgumentException，被外层的 try/catch 静默吞掉 —— 液态层就永远画不出来（0.0.0.316 的真机症状）。
layout(color) uniform half4 uOrbColor;
layout(color) uniform half4 uWingColor;

float sdCircle(float2 p, float3 c) {
    if (c.z <= 0.01) return 1e5;
    return length(p - c.xy) - c.z;
}

float smin(float a, float b, float k) {
    if (k <= 0.01) return min(a, b);
    float h = max(k - abs(a - b), 0.0) / k;
    return min(a, b) - h * h * k * 0.25;
}

half4 main(float2 fragCoord) {
    float dOrb = sdCircle(fragCoord, uOrb);
    float dWingL = sdCircle(fragCoord, uWingL);
    float dWingR = sdCircle(fragCoord, uWingR);
    float dBeadL = sdCircle(fragCoord, uBeadL);
    float dBeadR = sdCircle(fragCoord, uBeadR);

    float dWings = min(dWingL, dWingR);
    float dBeads = min(dBeadL, dBeadR);

    float dField = smin(dOrb, dWings, uSmoothK);
    dField = smin(dField, dBeads, uSmoothK * 0.78);

    float alpha = smoothstep(1.0, -1.0, dField);
    // 翼体只有 Compose 实心翼一个绘制者：翼盘内部一律不画，只保留盘外的液桥与液滴。
    // 旧实现把翼盘也画一遍（白、近满不透明），收回时又被强制常亮 —— 就是"同时出现两套翼"。
    // 翼盘仍参与 smin 融合场，所以颈部还是从主球拉到翼边的同一条液态连接。
    float wingBody = smoothstep(1.0, -1.0, dWings);
    float orbBody = smoothstep(1.0, -1.0, dOrb);
    // 主球盘内的部分不裁：两翼刚起飞时翼盘与主球大面积重叠，裁掉会在球心咬出一个洞
    alpha *= 1.0 - wingBody * (1.0 - orbBody);
    if (alpha <= 0.004) return half4(0.0);

    float wingWeight = smoothstep(-uSmoothK * 0.12, uSmoothK * 0.36, dOrb - dWings);
    // 纯色平整融合：按用户要求移除一切高光、光泽、描边发光（bridgeHighlight / coreThread / beadHighlight / rimGlow）
    float4 rgb = mix(uOrbColor, uWingColor, wingWeight);

    return half4(rgb.rgb * alpha, rgb.a * alpha);
}
"""

@Composable
internal fun MetaballLayer(
    orbBaseRadiusPx: Float,
    // 主球半径的收起倍率（0..1）：收展动画是 Animatable，只在**绘制阶段**读它，
    // 组合期读一次就等于整块每帧重组（真机"展开/收起有点小卡"的主因之一）。
    orbRadiusScale: () -> Float = { 1f },
    wingBaseRadiusPx: Float,
    wingMaxOffsetPx: Float,
    leftProgress: () -> Float,
    rightProgress: () -> Float,
    leftBeadProgress: () -> Float,
    rightBeadProgress: () -> Float,
    collapsing: () -> Boolean,
    animationsEnabled: Boolean,
    orbColor: Color,
    wingColor: Color,
    settledWingColor: Color = wingColor,
    // 翼面色调通道：0 = 液态白，1 = 落定深面（effects 弹簧驱动，绘制阶段读）
    wingTone: () -> Float,
    modifier: Modifier = Modifier,
) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

    val shaderState = remember {
        runCatching { RuntimeShader(METABALL_AGSL) }
            .onFailure { android.util.Log.w("Metaball", "RuntimeShader compile failed", it) }
            .getOrNull()
    } ?: return
    val shaderBrush = remember(shaderState) { ShaderBrush(shaderState) }

    Canvas(modifier = modifier) {
        // 所有进度都在这里读：只失效绘制，不推翻组合与布局。
        val snapshot = MetaballFieldMath.evaluate(
            centerX = size.width / 2f,
            centerY = size.height / 2f,
            orbBaseRadiusPx = orbBaseRadiusPx * orbRadiusScale(),
            wingBaseRadiusPx = wingBaseRadiusPx,
            wingMaxOffsetPx = wingMaxOffsetPx,
            leftProgress = leftProgress(),
            rightProgress = rightProgress(),
            leftBeadProgress = leftBeadProgress(),
            rightBeadProgress = rightBeadProgress(),
            animationsEnabled = animationsEnabled,
            collapsing = collapsing(),
        )
        if (!snapshot.active) return@Canvas

        val drew = runCatching {
            // 延长水波纹/液体寿命：双翼落位或合拢期间只要断桥液滴或桥颈仍在运动，就持续保留至完全归位零连接
            val settledProgress = maxOf(leftProgress(), rightProgress()).coerceIn(0f, 1f)
            // 液滴仅改变几何，不能覆盖已经衰减的整层透明度。
            val dissolve = MetaballLayerAlpha.layerAlpha(settledProgress, collapsing())
            if (dissolve <= 0.004f) return@Canvas
            val liveWingColor = lerp(wingColor, settledWingColor, wingTone().coerceIn(0f, 1f))
            shaderState.setFloatUniform("uOrb", snapshot.orb.x, snapshot.orb.y, snapshot.orb.radius)
            shaderState.setFloatUniform("uWingL", snapshot.leftWing.x, snapshot.leftWing.y, snapshot.leftWing.radius)
            shaderState.setFloatUniform("uWingR", snapshot.rightWing.x, snapshot.rightWing.y, snapshot.rightWing.radius)
            shaderState.setFloatUniform("uBeadL", snapshot.leftBead.x, snapshot.leftBead.y, snapshot.leftBead.radius)
            shaderState.setFloatUniform("uBeadR", snapshot.rightBead.x, snapshot.rightBead.y, snapshot.rightBead.radius)
            shaderState.setFloatUniform("uSmoothK", snapshot.smoothK)
            shaderState.setColorUniform("uOrbColor", orbColor.toArgb())
            shaderState.setColorUniform("uWingColor", liveWingColor.toArgb())
            drawRect(brush = shaderBrush, alpha = dissolve)
        }.onFailure { android.util.Log.w("Metaball", "shader draw failed", it) }
        if (drew.isFailure) return@Canvas
    }
}

/**
 * 熔球层的整体不透明度包络（纯函数，JVM 可单测）。
 *
 * 主人口径（2026-12-12 真机）：收起末段"两个球位置已经到位、但视觉上还连着"时，
 * **把这一层整体亮度降下去**，让中间那两个交接点靠变暗化掉，然后直接回到本来 UI 的大小 ——
 * 收尾不再靠几何形状硬收。所以层 alpha 连续收敛到 0，露出来的是**已经就位的实心主球盘与
 * 两颗实心翼盘**（它们都画在本层之上、alpha 恒 1），不会露空洞。
 *
 * 两个端点的取值依据：
 *  - 上端 [COLLAPSE_FADE_FULL_PROGRESS] = 0.16：p < 0.08 时液桥已被主球实心盘完全盖住
 *    （颈部起点 = 翼心偏移 × p，已落在主球盘半径之内），再往下这一层只剩球外一圈微光；
 *    所以在 0.16 处才开始变暗，既看不见"桥被抽走"，又能把整段收尾交给亮度而不是形状。
 *  - 下端 [COLLAPSE_FADE_ZERO_PROGRESS] = 0.02：这是 [MetaballFieldMath.evaluate] 里 active 门
 *    的硬关点（进度 ≤ 0.02 一帧全灭）。alpha 必须在它**之前**到 0，硬关那一帧才没有跳变。
 *
 * 展开方向保持既有曲线（0.94 → 1 淡出）：两翼完全到位后实心翼接管画面，液面层必须先退场。
 */
internal object MetaballLayerAlpha {

    /** 收起末段：alpha 从这里开始下降（p 再大都是满亮度）。 */
    const val COLLAPSE_FADE_FULL_PROGRESS = 0.16f

    /** 收起末段：alpha 在这里精确归零（早于 active 门的 0.02）。 */
    const val COLLAPSE_FADE_ZERO_PROGRESS = 0.02f

    /** 展开方向：alpha 从这里开始下降（既有曲线，不改）。 */
    const val EXPAND_FADE_FULL_PROGRESS = MetaballFieldMath.BRIDGE_FADE_START

    /** 展开方向：alpha 归零（既有曲线，不改）。 */
    const val EXPAND_FADE_ZERO_PROGRESS = 1f

    /**
     * 收起末段的亮度包络：p ≥ [COLLAPSE_FADE_FULL_PROGRESS] 恒 1，到
     * [COLLAPSE_FADE_ZERO_PROGRESS] 精确归零，两端之间单调变暗、无跳变。
     *
     * 曲线取 smoothstep²：一阶 smoothstep 在 p=0.08（液桥已被主球盘完全盖住的那条线）
     * 还剩约 39% 亮度，观感是"一层灰光没收干净"（主人 2："收起结束得不够利索"）；
     * 平方后同一位置约 15%，末端导数仍趋 0，两端都没有硬拐点。
     */
    fun collapseTailAlpha(progress: Float): Float {
        val s = smoothStep(COLLAPSE_FADE_ZERO_PROGRESS, COLLAPSE_FADE_FULL_PROGRESS, progress)
        return s * s
    }

    /** 展开方向的既有曲线（两翼落位淡出）：与旧 wingDissolve 完全一致。 */
    fun expandHeadAlpha(progress: Float): Float =
        1f - smoothStep(EXPAND_FADE_FULL_PROGRESS, EXPAND_FADE_ZERO_PROGRESS, progress)

    /**
     * 层整体 alpha。两个方向都先吃 [expandHeadAlpha]（两翼完全到位时液面层必须不可见），
     * 收起方向再与 [collapseTailAlpha] 取较小值；展开方向逐点等于旧曲线。
     */
    fun layerAlpha(progress: Float, collapsing: Boolean): Float {
        val p = progress.coerceIn(0f, 1f)
        val head = expandHeadAlpha(p)
        return if (collapsing) minOf(head, collapseTailAlpha(p)) else head
    }
}

/**
 * 液态分离期的取色规则（纯函数，可单测）。
 *
 * 落定后的翼面是深色 `SurfaceAlt`，但**飞行中的液面不能是深色**：OLED 黑底上会糊成一坨，
 * 颈部与断桥全部消失。所以液态阶段用"主球亮色 ←→ 强调色"的亮调，落定后再交给实心翼面。
 */
internal object MetaballLiquidTone {

    /** 液态翼色向强调色靠拢的比例：够"液体"又不至于变成一块霓虹。 */
    private const val ACCENT_MIX = 0.42f

    /** 让液面在 OLED 黑底上自带一点自发光，避免中灰糊死。 */
    private const val SELF_LIGHT = 0.06f

    /**
     * 飞行中的液态翼色。`surfaceAlt`（落定后的深色翼面）只作为语义参照，不参与混合——
     * 混进来就会把整个 blob 拉成黑团（0.0.0.316 的真机缺陷）。
     */
    fun wingTone(orb: Color, accent: Color, surfaceAlt: Color): Color {
        @Suppress("UNUSED_EXPRESSION")
        surfaceAlt
        return lerp(lerp(orb, accent, ACCENT_MIX), Color.White, SELF_LIGHT)
    }

    fun liquidBase(orb: Color, accent: Color, surfaceAlt: Color, wingWeight: Float): Color =
        lerp(orb, wingTone(orb, accent, surfaceAlt), wingWeight.coerceIn(0f, 1f))
}

/** 文件级 smoothstep：绘制阶段算"液面溶解"用。 */
private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
    if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}
