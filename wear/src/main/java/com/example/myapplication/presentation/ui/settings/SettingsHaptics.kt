package com.example.myapplication.presentation.ui.settings

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.example.myapplication.agent.AgentPreferences
import kotlin.math.abs

/**
 * 应用触觉反馈：三档清晰语义（滚动刻度 / 轻点切换 / 重要确认）+ 连续无级强度缩放。
 *
 * - 滚动刻度 [vibrateScrollTick]：参考 Wear OS / 系统表冠反馈，极轻短促（API 31+ 优先
 *   `PRIMITIVE_LOW_TICK`，API 30 用轻缩放 `PRIMITIVE_TICK`，无 primitive 硬件回退 5ms 短脉冲）。
 * - 普通点击/切换/返回 [vibrateTick]：比旧版更轻快（回退 7ms），避免日常点按震手。
 * - 破坏性操作/提交确认 [vibrateConfirm]：短促明确（回退 12ms，不再是沉闷的 25ms）。
 */

/** 列表滚动 / 表冠刻度：极轻机械"咔"。 */
fun Context.vibrateScrollTick(overrideScale: Float? = null) {
    val preferences = AgentPreferences(this)
    if (!preferences.hapticsEnabled) return
    val base = overrideScale ?: preferences.hapticStrength
    val scaled = (base * ScrollScaleFactor).coerceIn(MinScale, 1f)
    val primitive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        VibrationEffect.Composition.PRIMITIVE_LOW_TICK
    } else {
        VibrationEffect.Composition.PRIMITIVE_TICK
    }
    vibratePrimitive(
        primitive = primitive,
        secondaryPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
        scale = scaled,
        fallbackDurationMs = 5L,
    )
}

/** 选项切换 / 普通点击 / 滑杆预览：一次轻快短"滴"。 */
fun Context.vibrateTick(overrideScale: Float? = null) {
    val preferences = AgentPreferences(this)
    if (!preferences.hapticsEnabled) return
    val base = overrideScale ?: preferences.hapticStrength
    val scaled = (base * TickScaleFactor).coerceIn(MinScale, 1f)
    vibratePrimitive(
        primitive = VibrationEffect.Composition.PRIMITIVE_TICK,
        scale = scaled,
        fallbackDurationMs = 7L,
    )
}

/** 破坏性操作与真实提交的唯一确认震动：比日常点击略稳重，但仍保持短促克制。 */
fun Context.vibrateConfirm(overrideScale: Float? = null) {
    val preferences = AgentPreferences(this)
    if (!preferences.hapticsEnabled) return
    val base = overrideScale ?: preferences.hapticStrength
    val scaled = (base * ConfirmScaleFactor).coerceIn(MinScale, 1f)
    vibratePrimitive(
        primitive = VibrationEffect.Composition.PRIMITIVE_CLICK,
        scale = scaled,
        fallbackDurationMs = 12L,
    )
}

/**
 * 滚动触觉节流器（纯逻辑，JVM 可单测）：
 * - 表冠滚动累计位移达到 [tickThresholdPx] 且距上次触发不少于 [minIntervalMs] 时发出刻度；
 *   方向反转时立即清零累计并重新起算，避免来回微转时误连震。
 * - 触摸/惯性滚动跨过列表项边界且满足最小间隔时发出刻度；跳过首次绑定采样。
 */
internal class ScrollHapticTracker(
    private val tickThresholdPx: Float = DEFAULT_TICK_THRESHOLD_PX,
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
) {
    private var accumulatedPx = 0f
    private var lastTriggerMs = Long.MIN_VALUE
    private var lastVisibleIndex = -1

    fun onRotaryDelta(deltaPx: Float, nowMs: Long): Boolean {
        if (!deltaPx.isFinite() || deltaPx == 0f || tickThresholdPx <= 0f) return false
        if (accumulatedPx != 0f && (accumulatedPx > 0f) != (deltaPx > 0f)) {
            accumulatedPx = 0f
        }
        accumulatedPx += deltaPx
        if (abs(accumulatedPx) < tickThresholdPx) return false
        if (!canTrigger(nowMs)) {
            // 超过间隔限制时只保留不足一格的余数，避免松手后一次补发连震
            accumulatedPx %= tickThresholdPx
            return false
        }
        accumulatedPx %= tickThresholdPx
        lastTriggerMs = nowMs
        return true
    }

    fun onItemBoundary(visibleIndex: Int, nowMs: Long): Boolean {
        if (visibleIndex < 0) return false
        if (lastVisibleIndex < 0) {
            lastVisibleIndex = visibleIndex
            return false
        }
        if (visibleIndex == lastVisibleIndex) return false
        lastVisibleIndex = visibleIndex
        if (!canTrigger(nowMs)) return false
        lastTriggerMs = nowMs
        return true
    }

    private fun canTrigger(nowMs: Long): Boolean =
        lastTriggerMs == Long.MIN_VALUE || nowMs - lastTriggerMs >= minIntervalMs

    companion object {
        const val DEFAULT_TICK_THRESHOLD_PX = 36f
        const val DEFAULT_MIN_INTERVAL_MS = 40L
    }
}

private const val MinScale = 0.05f
private const val ScrollScaleFactor = 0.55f
private const val TickScaleFactor = 0.7f
private const val ConfirmScaleFactor = 0.85f

/**
 * 按连续强度缩放官方 primitive；硬件不支持该 primitive（常见于 API 30 / 非 Wear OS 手表）时，
 * 回退为极短促、按真实幅值无级缩放的单次脉冲。
 */
private fun Context.vibratePrimitive(
    primitive: Int,
    scale: Float,
    fallbackDurationMs: Long,
    secondaryPrimitive: Int? = null,
) {
    try {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
                ?: @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Vibrator::class.java)
        } ?: return
        if (!vibrator.hasVibrator()) return
        val clampedScale = scale.coerceIn(MinScale, 1f)
        val chosenPrimitive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            when {
                vibrator.areAllPrimitivesSupported(primitive) -> primitive
                secondaryPrimitive != null && vibrator.areAllPrimitivesSupported(secondaryPrimitive) -> secondaryPrimitive
                else -> null
            }
        } else {
            null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && chosenPrimitive != null) {
            val composed = VibrationEffect.startComposition()
                .addPrimitive(chosenPrimitive, clampedScale)
                .compose()
            vibrator.vibrate(composed)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val amplitude = if (vibrator.hasAmplitudeControl()) {
                (clampedScale * 255f).toInt().coerceIn(1, 255)
            } else {
                VibrationEffect.DEFAULT_AMPLITUDE
            }
            vibrator.vibrate(VibrationEffect.createOneShot(fallbackDurationMs, amplitude))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(fallbackDurationMs)
        }
    } catch (_: Exception) {}
}
