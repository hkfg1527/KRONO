package com.example.myapplication.presentation.ui.settings

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.example.myapplication.agent.RuntimeDependencies
import kotlin.math.abs

/** Short semantic haptics with a pulse fallback for devices without supported primitives. */
fun Context.vibrateScrollTick(overrideScale: Float? = null) {
    val preferences = RuntimeDependencies.from(this).preferences
    if (!preferences.hapticsEnabled) return
    val scale = (overrideScale ?: preferences.hapticStrength) * ScrollScaleFactor
    val primitive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        VibrationEffect.Composition.PRIMITIVE_LOW_TICK
    } else {
        VibrationEffect.Composition.PRIMITIVE_TICK
    }
    vibratePrimitive(
        primitive = primitive,
        scale = scale,
        fallbackDurationMs = 5L,
        secondaryPrimitive = VibrationEffect.Composition.PRIMITIVE_TICK,
    )
}

fun Context.vibrateTick(overrideScale: Float? = null) {
    val preferences = RuntimeDependencies.from(this).preferences
    if (!preferences.hapticsEnabled) return
    vibratePrimitive(
        primitive = VibrationEffect.Composition.PRIMITIVE_TICK,
        scale = (overrideScale ?: preferences.hapticStrength) * TickScaleFactor,
        fallbackDurationMs = 7L,
    )
}

fun Context.vibrateConfirm(overrideScale: Float? = null) {
    val preferences = RuntimeDependencies.from(this).preferences
    if (!preferences.hapticsEnabled) return
    vibratePrimitive(
        primitive = VibrationEffect.Composition.PRIMITIVE_CLICK,
        scale = (overrideScale ?: preferences.hapticStrength) * ConfirmScaleFactor,
        fallbackDurationMs = 12L,
    )
}

internal class ScrollHapticTracker(
    private val tickThresholdPx: Float = DEFAULT_TICK_THRESHOLD_PX,
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
) {
    private var accumulatedPx = 0f
    private var lastTriggerMs = Long.MIN_VALUE
    private var lastVisibleIndex = -1

    fun onRotaryDelta(deltaPx: Float, nowMs: Long): Boolean {
        if (!deltaPx.isFinite() || deltaPx == 0f || tickThresholdPx <= 0f) return false
        if (accumulatedPx != 0f && (accumulatedPx > 0f) != (deltaPx > 0f)) accumulatedPx = 0f
        accumulatedPx += deltaPx
        if (abs(accumulatedPx) < tickThresholdPx) return false
        if (!canTrigger(nowMs)) {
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
        if (chosenPrimitive != null) {
            vibrator.vibrate(
                VibrationEffect.startComposition()
                    .addPrimitive(chosenPrimitive, clampedScale)
                    .compose(),
            )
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
    } catch (error: Exception) {
        Log.w("SettingsHaptics", "Haptic feedback unavailable", error)
    }
}
