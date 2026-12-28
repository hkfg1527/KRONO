package com.example.myapplication.presentation.ui

import com.example.myapplication.agent.TaskStatus
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.CurvedAlignment
import androidx.wear.compose.foundation.CurvedLayout
import androidx.wear.compose.foundation.CurvedModifier
import androidx.wear.compose.foundation.padding
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.curvedText
import androidx.wear.compose.material3.Text
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.settings.clockPattern
import com.example.myapplication.presentation.ui.settings.rememberClockFormat
import com.example.myapplication.presentation.ui.theme.Wear
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 弧心角度：0° 为 3 点钟方向、角度顺时针递增，270° 即屏幕正上方。 */
private const val CLOCK_ANCHOR_DEGREES = 270f

/** 时钟可用弧长上限：正上方 ±64°（合计 128°），留足顶部字形余量绝不被圆边裁切。 */
private const val CLOCK_MAX_SWEEP_DEGREES = 128f

/**
 * 顶部时钟渐变遮罩（纯数据 + 纯函数，JVM 可单测）。
 *
 * 背景：正文从时钟底下滚过时会和时刻叠字；旧实现 28dp 的遮罩在 0.55 处就衰减到 0.42，
 * 等于没盖住。现在是 36dp、四个停靠点 0.94 / 0.72 / 0.25 / 0 的线性渐变 —— 顶端够实、
 * 边缘全透明渐出，**不是**一块硬切黑带（主人明确否过那种样式）。
 *
 * 高度与停靠点只在这里定义，[TopClockBar] 只消费；停靠点之间线性插值。
 */
internal object TopClockMask {

    /** 遮罩高度（dp）：覆盖时钟字形的 y 区间并留出渐出余量。 */
    const val HeightDp: Float = 36f

    /** 一个停靠点：[fraction] 是 0..1 的纵向位置，[alpha] 是 [Wear.Palette.Bg] 的不透明度。 */
    data class Stop(val fraction: Float, val alpha: Float)

    /** 四个停靠点：顶端最实、边缘全透明。 */
    val Stops: List<Stop> = listOf(
        Stop(0f, 0.94f),
        Stop(0.52f, 0.72f),
        Stop(0.78f, 0.25f),
        Stop(1f, 0f),
    )

    /** 某一纵向位置（0..1）的遮罩不透明度：停靠点之间线性插值，超界夹到两端。 */
    fun alphaAt(fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        for (index in 0 until Stops.lastIndex) {
            val left = Stops[index]
            val right = Stops[index + 1]
            if (f <= right.fraction) {
                val span = right.fraction - left.fraction
                if (span <= 0f) return right.alpha
                val t = (f - left.fraction) / span
                return left.alpha + (right.alpha - left.alpha) * t
            }
        }
        return Stops.last().alpha
    }
}

/** 时钟走官方弧形字阶 arcMedium，不再对某个字号做乘法缩放。 */

/**
 * 顶部时间：官方 Wear 曲面文字 (CurvedLayout + M3 curvedText)，沿屏幕圆形外缘贴在正上方。
 * 字号/字重/颜色全部取自设计令牌，不做任何硬编码。
 */
/**
 * 自给自足版本：时间状态由时钟自己持有。
 *
 * 之前时间状态放在 ChatScreen 里，每秒变化会让**整棵 ChatScreen 重组**（实测待机时那些 20ms+ 的重帧
 * 几乎都落在秒跳变的瞬间）。把状态下沉到这一个 composable 后，每秒只有时钟自己重组，
 * 列表/底栏/点阵都不会被牵连。
 */
@Composable
private fun rememberFormattedClockText(): String {
    val clockFormat = rememberClockFormat()
    val formatter = remember(clockFormat) { SimpleDateFormat(clockPattern(clockFormat), Locale.getDefault()) }
    var timeText by remember { mutableStateOf(formatter.format(Date())) }
    LaunchedEffect(clockFormat) {
        while (true) {
            timeText = formatter.format(Date())
            delay(1000L - System.currentTimeMillis() % 1000L)
        }
    }
    return timeText
}

@Composable
private fun rememberTopClockMaskBrush(): Brush = remember {
    Brush.verticalGradient(
        *TopClockMask.Stops
            .map { it.fraction to Wear.Palette.Bg.copy(alpha = it.alpha) }
            .toTypedArray()
    )
}

@Composable
internal fun FlatTopClock(
    timeText: String = rememberFormattedClockText(),
    showMask: Boolean = false,
    modifier: Modifier = Modifier,
    taskSignal: TaskStatus? = null,
) {
    val arcStyle = MaterialTheme.typography.arcMedium
    val maskBrush = if (showMask) rememberTopClockMaskBrush() else null
    val statusColor = if (taskSignal == TaskStatus.WAITING_APPROVAL) {
        Wear.Palette.Warning
    } else {
        Color(0xFF72C7FF)
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(if (maskBrush != null) Modifier.height(TopClockMask.HeightDp.dp).background(maskBrush) else Modifier)
            .padding(top = Wear.Space.Xs),
        contentAlignment = Alignment.TopCenter,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(Wear.Space.Xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = timeText,
                color = Wear.Palette.TextSecondary,
                fontSize = arcStyle.fontSize,
                fontWeight = arcStyle.fontWeight,
                maxLines = 1,
                modifier = Modifier.testTag("top_clock_flat_text"),
            )
            if (taskSignal == TaskStatus.WAITING_APPROVAL || taskSignal == TaskStatus.RUNNING) {
                Text(
                    text = if (taskSignal == TaskStatus.WAITING_APPROVAL) "!" else "•",
                    color = statusColor,
                    fontSize = arcStyle.fontSize,
                    fontWeight = arcStyle.fontWeight,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
fun TopClockBar(modifier: Modifier = Modifier, taskSignal: TaskStatus? = null) {
    // 时间制式来自设置页的 CLOCK_FORMAT（24 小时 / 12 小时）：换制式时重新建 formatter，
    // 图案由纯函数 clockPattern 决定（24 小时制与旧实现的 "HH:mm" 逐字相同，升级不变样）。
    val clockFormat = rememberClockFormat()
    val formatter = remember(clockFormat) { SimpleDateFormat(clockPattern(clockFormat), Locale.getDefault()) }
    var timeText by remember { mutableStateOf(formatter.format(Date())) }
    // key 必须是制式而不是 Unit：停在旧 closure 里的循环会一直用旧的 formatter，
    // 换制式后要等这个 composable 重新进入才会变
    LaunchedEffect(clockFormat) {
        while (true) {
            timeText = formatter.format(Date())
            // 对齐到下一个整秒：固定 1000ms 会与系统秒边界漂移，偶发跳秒
            delay(1000L - System.currentTimeMillis() % 1000L)
        }
    }
    TopClockBar(timeText = timeText, modifier = modifier, taskSignal = taskSignal)
}

@Composable
fun TopClockBar(
    timeText: String,
    modifier: Modifier = Modifier,
    taskSignal: TaskStatus? = null,
) {
    // CurvedLayout 的 content 是 SubcomposeLayout 的非组合作用域，主题必须在外面读
    val arcStyle = MaterialTheme.typography.arcMedium
    val runningColor = Color(0xFF72C7FF)
    val isRound = rememberScreenMetrics().isRound
    val maskBrush = remember {
        Brush.verticalGradient(
            *TopClockMask.Stops
                .map { it.fraction to Wear.Palette.Bg.copy(alpha = it.alpha) }
                .toTypedArray()
        )
    }
    Box(modifier = modifier) {
        // 顶部柔和渐变遮罩（36dp 高）：时钟字形本身占 y 12..46px，28dp 时 0.55 处就已衰减到 0.42，
        // 正文从时钟底下滚过时会和时刻叠字。这里把顶端做够实、边缘全透明渐出，
        // 仍然**不是**一块硬切的黑带（主人明确否过那种样式）。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(TopClockMask.HeightDp.dp)
                .align(Alignment.TopCenter)
                .background(maskBrush)
        )
        if (isRound) {
        CurvedLayout(
            modifier = Modifier.matchParentSize(),
            anchor = CLOCK_ANCHOR_DEGREES,
            radialAlignment = CurvedAlignment.Radial.Outer
        ) {
            curvedText(
                text = timeText,
                modifier = CurvedModifier.padding(
                    outer = Wear.Space.Xs,
                    inner = 0.dp,
                    before = 0.dp,
                    after = 0.dp
                ),
                maxSweepAngle = CLOCK_MAX_SWEEP_DEGREES,
                // 默认角向（Normal）即为贴合顶缘的 ∩ 弧：两端下垂、中间最高，且字形正立
                // 时钟比行标题暗一档：高对比次色读得清且不过分压暗列表顶部
                color = Wear.Palette.TextSecondary,
                fontSize = arcStyle.fontSize,
                fontWeight = arcStyle.fontWeight
            )
            if (taskSignal == TaskStatus.WAITING_APPROVAL || taskSignal == TaskStatus.RUNNING) {
                val waiting = taskSignal == TaskStatus.WAITING_APPROVAL
                curvedText(
                    text = if (waiting) " !" else " •",
                    color = if (waiting) Wear.Palette.Warning else runningColor,
                    fontSize = arcStyle.fontSize,
                    fontWeight = arcStyle.fontWeight,
                    modifier = CurvedModifier.padding(outer = Wear.Space.Xs, inner = 0.dp, before = 0.dp, after = 0.dp),
                )
            }
        }
        } else {
            FlatTopClock(
                timeText = timeText,
                showMask = true,
                modifier = Modifier.align(Alignment.TopCenter),
                taskSignal = taskSignal,
            )
        }
    }
}
