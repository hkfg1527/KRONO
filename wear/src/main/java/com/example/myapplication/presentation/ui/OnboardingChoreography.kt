package com.example.myapplication.presentation.ui

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.pow

/** 单一时钟，阶段交叠，转场时不重置进度。 */
internal object OnboardingTimeline {
    const val TileCount = 4
    const val ProjectName = "Wrist Agent"
    fun durationMs(enabled: Boolean): Int = if (enabled) 13000 else 0

    // 欠阻尼弹簧的阶跃响应。末段消掉残余振幅，避免切换绘制层时跳动。
    fun pop(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        val tail = ((1f - x) / 0.37f).coerceIn(0f, 1f)
        val envelope = kotlin.math.exp(-6.65f * x) * tail * tail * (3f - 2f * tail)
        return 1f - envelope * (cos(9.3f * x) + 6.65f / 9.3f * sin(9.3f * x))
    }

    // 接缝只合拢一次，不允许弹簧的过冲让两个半面互相穿过。
    fun join(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    // 中央花瓣、左右卫星、外壳分别入场。
    fun entry(index: Int, p: Float): Float {
        if (index == 0) return join(Stage.Gather.at(p))
        val t = (p - 0.031f - (index - 1) * 0.016f) / 0.034f
        return join(t) * 0.72f + pop(t) * 0.28f
    }

    fun orbit(p: Float) = join(Stage.Twist.at(p)) * 1.5f * kotlin.math.PI.toFloat()

    fun dialVisibility(wave: Float) = (1f - 2f * wave).coerceIn(0f, 1f)
    fun micVisibility(wave: Float) = (2f * wave - 1f).coerceIn(0f, 1f)
    fun barVisibility(mic: Float) = (1f - mic / 0.46f).coerceIn(0f, 1f)

    enum class Stage(private val start: Float, private val end: Float) {
        Gather(0.009f, 0.043f),
        Twist(0.064f, 0.178f),
        Bloom(0.174f, 0.232f),
        Wave(0.238f, 0.321f),
        Mic(0.352f, 0.434f),
        Greeting(0.41f, 0.462f),
        Plan(0.463f, 0.585f),
        Reply(0.577f, 0.627f),
        Ripple(0.39f, 0.58f),
        ClearChat(0.674f, 0.722f),
        Confirm(0.708f, 0.782f),
        Fold(0.786f, 0.84f),
        Brand(0.832f, 0.909f),
        Title(0.84f, 0.925f),
        Dock(0.92f, 1f);

        // at 仅做时间、透明度和可见性门控。所有空间值由 bounce 采样。
        fun at(progress: Float) = ((progress - start) / (end - start)).coerceIn(0f, 1f)
        fun bounce(progress: Float) = pop(at(progress))
    }
}

private const val ContourSamples = 64

/** 轮廓在同一组极角上采样。变形只插值半径，避免花瓣跨过中心或轮廓接缝跳动。 */
internal enum class IntroContour(val radius: FloatArray) {
    Circle({ 1.0 }),
    Cushion({ 0.79 / (cos(it).pow(6) + sin(it).pow(6)).pow(1.0 / 6.0) }),
    Spark({ 0.46 + 0.54 * cos(2 * it).pow(4) }),
    // AndroidX MaterialShapes 1.5.0 (Android Open Source Project, Apache-2.0).
    // Clover4Leaf, Cookie9Sided, SoftBurst, Flower, Sunny, Gem 的三次曲线按极角重采样。
    Pentagon(floatArrayOf(
        0.9084f, 0.8834f, 0.8684f, 0.8617f, 0.8636f, 0.8740f, 0.8927f, 0.9212f, 0.9622f, 0.9921f, 0.9998f, 0.9871f, 0.9538f, 0.9192f, 0.8974f, 0.8844f,
        0.8805f, 0.8844f, 0.8974f, 0.9192f, 0.9538f, 0.9871f, 0.9998f, 0.9921f, 0.9622f, 0.9212f, 0.8927f, 0.8740f, 0.8636f, 0.8617f, 0.8684f, 0.8834f,
        0.9084f, 0.9374f, 0.9496f, 0.9425f, 0.9159f, 0.8718f, 0.8334f, 0.8076f, 0.7897f, 0.7804f, 0.7785f, 0.7840f, 0.7981f, 0.8202f, 0.8508f, 0.8731f,
        0.8805f, 0.8731f, 0.8508f, 0.8202f, 0.7981f, 0.7840f, 0.7785f, 0.7804f, 0.7897f, 0.8076f, 0.8334f, 0.8718f, 0.9159f, 0.9425f, 0.9496f, 0.9374f,
    )),
    Six(floatArrayOf(
        0.9035f, 0.9161f, 0.9483f, 0.9747f, 0.9915f, 0.9995f, 0.9980f, 0.9866f, 0.9665f, 0.9365f, 0.9087f, 0.9049f, 0.9266f, 0.9582f, 0.9814f, 0.9957f,
        1.0000f, 0.9955f, 0.9809f, 0.9576f, 0.9260f, 0.9046f, 0.9090f, 0.9373f, 0.9670f, 0.9870f, 0.9981f, 0.9995f, 0.9913f, 0.9742f, 0.9476f, 0.9156f,
        0.9035f, 0.9161f, 0.9483f, 0.9747f, 0.9915f, 0.9995f, 0.9980f, 0.9866f, 0.9665f, 0.9365f, 0.9087f, 0.9050f, 0.9266f, 0.9582f, 0.9814f, 0.9957f,
        1.0000f, 0.9955f, 0.9809f, 0.9576f, 0.9260f, 0.9046f, 0.9090f, 0.9373f, 0.9670f, 0.9870f, 0.9981f, 0.9995f, 0.9913f, 0.9742f, 0.9476f, 0.9156f,
    )),
    Eight(floatArrayOf(
        0.8834f, 0.9326f, 0.9710f, 0.9922f, 1.0000f, 0.9932f, 0.9714f, 0.9335f, 0.8834f, 0.9326f, 0.9710f, 0.9922f, 1.0000f, 0.9932f, 0.9714f, 0.9335f,
        0.8834f, 0.9326f, 0.9710f, 0.9922f, 1.0000f, 0.9932f, 0.9714f, 0.9335f, 0.8834f, 0.9326f, 0.9710f, 0.9922f, 1.0000f, 0.9932f, 0.9714f, 0.9335f,
        0.8834f, 0.9326f, 0.9710f, 0.9922f, 1.0000f, 0.9932f, 0.9714f, 0.9335f, 0.8834f, 0.9326f, 0.9710f, 0.9922f, 1.0000f, 0.9932f, 0.9714f, 0.9335f,
        0.8834f, 0.9326f, 0.9710f, 0.9922f, 1.0000f, 0.9932f, 0.9714f, 0.9335f, 0.8834f, 0.9326f, 0.9710f, 0.9922f, 1.0000f, 0.9932f, 0.9714f, 0.9335f,
    )),
    Clover(floatArrayOf(
        0.7311f, 0.7898f, 0.8442f, 0.8902f, 0.9295f, 0.9595f, 0.9821f, 0.9954f, 1.0000f, 0.9954f, 0.9821f, 0.9595f, 0.9295f, 0.8902f, 0.8442f, 0.7898f,
        0.7311f, 0.7898f, 0.8442f, 0.8902f, 0.9295f, 0.9595f, 0.9821f, 0.9954f, 1.0000f, 0.9954f, 0.9821f, 0.9595f, 0.9295f, 0.8902f, 0.8442f, 0.7898f,
        0.7311f, 0.7898f, 0.8442f, 0.8902f, 0.9295f, 0.9595f, 0.9821f, 0.9954f, 1.0000f, 0.9954f, 0.9821f, 0.9595f, 0.9295f, 0.8902f, 0.8442f, 0.7898f,
        0.7311f, 0.7898f, 0.8442f, 0.8902f, 0.9295f, 0.9595f, 0.9821f, 0.9954f, 1.0000f, 0.9954f, 0.9821f, 0.9595f, 0.9295f, 0.8902f, 0.8442f, 0.7898f,
    )),
    Cookie(floatArrayOf(
        0.9646f, 0.9221f, 0.9116f, 0.9380f, 0.9794f, 0.9978f, 0.9949f, 0.9702f, 0.9266f, 0.9122f, 0.9343f, 0.9769f, 0.9977f, 0.9968f, 0.9741f, 0.9307f,
        0.9125f, 0.9307f, 0.9741f, 0.9968f, 0.9977f, 0.9769f, 0.9343f, 0.9122f, 0.9266f, 0.9702f, 0.9949f, 0.9978f, 0.9794f, 0.9380f, 0.9116f, 0.9221f,
        0.9646f, 0.9919f, 0.9970f, 0.9812f, 0.9425f, 0.9112f, 0.9177f, 0.9588f, 0.9886f, 0.9964f, 0.9830f, 0.9471f, 0.9120f, 0.9140f, 0.9527f, 0.9856f,
        0.9961f, 0.9856f, 0.9527f, 0.9140f, 0.9120f, 0.9471f, 0.9830f, 0.9964f, 0.9886f, 0.9588f, 0.9177f, 0.9112f, 0.9425f, 0.9812f, 0.9970f, 0.9919f,
    )),
    SoftBurst(floatArrayOf(
        0.7876f, 0.8279f, 0.9266f, 0.9985f, 0.9696f, 0.8627f, 0.7927f, 0.8003f, 0.8835f, 0.9848f, 0.9932f, 0.9024f, 0.8111f, 0.7890f, 0.8452f, 0.9498f,
        1.0000f, 0.9485f, 0.8444f, 0.7888f, 0.8118f, 0.9038f, 0.9938f, 0.9839f, 0.8820f, 0.7997f, 0.7931f, 0.8635f, 0.9716f, 0.9982f, 0.9246f, 0.8271f,
        0.7876f, 0.8279f, 0.9266f, 0.9985f, 0.9696f, 0.8627f, 0.7927f, 0.8003f, 0.8835f, 0.9848f, 0.9932f, 0.9024f, 0.8111f, 0.7890f, 0.8452f, 0.9498f,
        1.0000f, 0.9485f, 0.8444f, 0.7888f, 0.8118f, 0.9038f, 0.9938f, 0.9839f, 0.8820f, 0.7997f, 0.7931f, 0.8635f, 0.9716f, 0.9982f, 0.9246f, 0.8271f,
    )),
    Bloom(floatArrayOf(
        1.0000f, 0.9616f, 0.8787f, 0.7684f, 0.6798f, 0.7704f, 0.8805f, 0.9630f, 1.0000f, 0.9616f, 0.8787f, 0.7684f, 0.6798f, 0.7704f, 0.8805f, 0.9630f,
        1.0000f, 0.9616f, 0.8787f, 0.7684f, 0.6798f, 0.7704f, 0.8805f, 0.9630f, 1.0000f, 0.9616f, 0.8787f, 0.7684f, 0.6798f, 0.7704f, 0.8805f, 0.9630f,
        1.0000f, 0.9616f, 0.8787f, 0.7684f, 0.6798f, 0.7704f, 0.8805f, 0.9630f, 1.0000f, 0.9616f, 0.8787f, 0.7684f, 0.6798f, 0.7704f, 0.8805f, 0.9630f,
        1.0000f, 0.9616f, 0.8787f, 0.7684f, 0.6798f, 0.7704f, 0.8805f, 0.9630f, 1.0000f, 0.9616f, 0.8787f, 0.7684f, 0.6798f, 0.7704f, 0.8805f, 0.9630f,
    )),
    Sunny(floatArrayOf(
        1.0000f, 0.9724f, 0.9145f, 0.8711f, 0.8481f, 0.8725f, 0.9165f, 0.9739f, 0.9981f, 0.9676f, 0.9096f, 0.8666f, 0.8448f, 0.8702f, 0.9137f, 0.9708f,
        0.9936f, 0.9618f, 0.9043f, 0.8614f, 0.8400f, 0.8655f, 0.9084f, 0.9651f, 0.9893f, 0.9589f, 0.9021f, 0.8592f, 0.8366f, 0.8606f, 0.9035f, 0.9606f,
        0.9875f, 0.9606f, 0.9035f, 0.8606f, 0.8366f, 0.8592f, 0.9021f, 0.9589f, 0.9893f, 0.9651f, 0.9084f, 0.8655f, 0.8400f, 0.8614f, 0.9043f, 0.9618f,
        0.9936f, 0.9708f, 0.9137f, 0.8702f, 0.8448f, 0.8666f, 0.9096f, 0.9676f, 0.9981f, 0.9739f, 0.9165f, 0.8725f, 0.8481f, 0.8711f, 0.9145f, 0.9724f,
    )),
    Gem(floatArrayOf(
        0.8689f, 0.8857f, 0.9118f, 0.9491f, 0.9807f, 0.9974f, 0.9987f, 0.9852f, 0.9561f, 0.9264f, 0.9072f, 0.8971f, 0.8957f, 0.9028f, 0.9173f, 0.9329f,
        0.9386f, 0.9331f, 0.9172f, 0.9025f, 0.8952f, 0.8961f, 0.9059f, 0.9249f, 0.9543f, 0.9834f, 0.9972f, 0.9961f, 0.9798f, 0.9485f, 0.9110f, 0.8847f,
        0.8680f, 0.8597f, 0.8598f, 0.8685f, 0.8806f, 0.8845f, 0.8792f, 0.8650f, 0.8471f, 0.8378f, 0.8364f, 0.8433f, 0.8583f, 0.8827f, 0.9128f, 0.9318f,
        0.9385f, 0.9328f, 0.9145f, 0.8848f, 0.8601f, 0.8444f, 0.8375f, 0.8385f, 0.8478f, 0.8651f, 0.8802f, 0.8859f, 0.8826f, 0.8705f, 0.8617f, 0.8612f,
    ));

    constructor(radial: (Double) -> Double) : this(
        FloatArray(ContourSamples) { radial(it * 2 * Math.PI / ContourSamples).toFloat() }
    )

    companion object {
        const val Samples = ContourSamples
        val unitX = FloatArray(Samples) { kotlin.math.cos(it * 2 * Math.PI / Samples).toFloat() }
        val unitY = FloatArray(Samples) { kotlin.math.sin(it * 2 * Math.PI / Samples).toFloat() }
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
