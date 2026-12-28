package com.example.myapplication.presentation.ui.metrics

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo

/**
 * 全工程**唯一**读屏幕尺寸的地方。
 *
 * 其余任何 @Composable 都不许再读 LocalConfiguration.screenWidthDp / screenHeightDp /
 * LocalWindowInfo.containerSize —— 要用屏幕尺寸，就调这个函数拿 [ScreenMetrics]。
 * 这条规则由 ScreenMetricsSourceGuardTest 在源码层守着（多一个读取点就红）。
 *
 * 为什么优先用窗口容器尺寸而不是 configuration.screenWidthDp：
 * - 容器尺寸是**实测**的窗口像素，配合 LocalDensity 换算出的 dp 才是真正能画多大；
 *   配置里的 screenWidthDp 是资源系统按密度取整后的值，两者理论上相等，实测值更可靠；
 * - 多窗口 / 输入法把窗口压扁时，实测值会跟着变，派生值也就不会再用一个偏大的屏幕算。
 * 容器尺寸还没测出来（宽或高为 0）时退回配置值，保证首帧不会读到 0 而静默变成最窄档。
 */
@Composable
fun rememberScreenMetrics(): ScreenMetrics {
    val containerSize = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current.density
    val configuration = LocalConfiguration.current

    val widthDp: Float
    val heightDp: Float
    if (containerSize.width > 0 && containerSize.height > 0 && density > 0f) {
        widthDp = containerSize.width / density
        heightDp = containerSize.height / density
    } else {
        widthDp = configuration.screenWidthDp.toFloat()
        heightDp = configuration.screenHeightDp.toFloat()
    }
    val fontScale = configuration.fontScale
    val isRound = configuration.isScreenRound

    return remember(widthDp, heightDp, fontScale, isRound) {
        ScreenMetrics.of(widthDp = widthDp, heightDp = heightDp, fontScale = fontScale, isRound = isRound)
    }
}

@Composable
internal fun currentScreenOrientation(): Int = LocalConfiguration.current.orientation
