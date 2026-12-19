package com.example.myapplication.presentation.ui.settings

import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 终端屏的**行网格几何**（纯函数，无 Compose、无 Android）。
 *
 * 圆屏上任何"整块矩形"都必然要么贴边被切、要么内缩浪费两侧：圆心到边缘的距离处处不同，
 * 矩形只有一个宽度。所以这里的网格**逐行取宽** —— 每行宽度取该行上、下两条边所在弦长的
 * **较小值**，于是行宽从正中向上下两端收窄，整块文本正好内接于圆。
 *
 * 为什么用 `min(上边弦, 下边弦)` 而不是行中线的弦：行有高度，只看中线会让行的四个角
 * 越过圆弧（192dp 上首行四角越界 36px，实测）。取两边较小值，越界恒为 0。
 *
 * 行数同样由屏高推导：取"能放下且最窄那行仍有 [MinRowWidthDp] 宽"的最大行数。
 * 写死行数是旧实现首尾被切的根因（384px ÷ 36px = 10.67，半个行露在视口外）。
 */
object TerminalGrid {

    /** 行高：density 2.0 下 36px，与真机实测一致。 */
    const val LineHeightDp = 18f

    /** 等宽正文字号。 */
    const val FontSizeSp = 12f

    /** 顶栏与状态行字号：这两行落在最窄的行上，只能小一号。 */
    const val ChromeFontSizeSp = 10f

    /** 行内左右各留的空白（dp）：圆已经收过宽，这里只留呼吸。 */
    const val MarginDp = 4f

    /**
     * 最窄一行至少要有这么宽（dp）。
     *
     * 低于它，顶栏连 `KRONO` 都放不下、正文标题会被挤成省略号，说明该少放一行而不是硬塞。
     */
    const val MinRowWidthDp = 96f

    /** 最少行数：再窄也要能显示 3 行。 */
    const val MinLines = 3

    fun linePx(density: Float): Float = LineHeightDp * density

    fun marginPx(density: Float): Float = MarginDp * density

    fun minRowWidthPx(density: Float): Float = MinRowWidthDp * density

    /** 网格块的总高（严格 = 行数 × 行高）：视口高必须用它，才不会露半行。 */
    fun blockHeightPx(lines: Int, linePx: Float): Float = lines.coerceAtLeast(1) * linePx

    /**
     * 网格块第一行的上边缘 y（px）。
     *
     * 块在屏幕上垂直居中；圆屏上屏高 = 屏宽，于是圆心在 `screenSizePx / 2`。
     */
    fun blockTopPx(screenSizePx: Float, lines: Int, linePx: Float): Float =
        (screenSizePx - blockHeightPx(lines, linePx)) / 2f

    /**
     * 第 [row] 行的可用宽度（px）。
     *
     * 取该行上下两条边的弦长较小值，再扣掉左右留白；行在圆外时返回 0（整行都看不见）。
     */
    fun rowWidthPx(
        screenSizePx: Float,
        lines: Int,
        row: Int,
        linePx: Float,
        marginPx: Float,
    ): Float {
        if (screenSizePx <= 0f || linePx <= 0f) return 0f
        val radius = screenSizePx / 2f
        val top = blockTopPx(screenSizePx, lines, linePx) + row.coerceAtLeast(0) * linePx
        val bottom = top + linePx
        val narrowest = min(chordWidthAt(top, radius), chordWidthAt(bottom, radius))
        return (narrowest - 2f * marginPx).coerceAtLeast(0f)
    }

    /**
     * 该屏最多能放几行**完整且够宽**的行。
     *
     * 从"屏高能塞下的最多行数"往下试：行数越多块越高，最窄那行越窄，所以这是一条单调取舍。
     */
    fun linesFor(
        screenSizePx: Float,
        linePx: Float,
        marginPx: Float,
        minRowWidthPx: Float,
    ): Int {
        if (screenSizePx <= 0f || linePx <= 0f) return MinLines
        val maxLines = floor(screenSizePx / linePx).toInt()
        for (lines in maxLines downTo MinLines) {
            val narrowest = rowWidthPx(screenSizePx, lines, 0, linePx, marginPx)
            if (narrowest >= minRowWidthPx) return lines
        }
        return MinLines
    }

    /**
     * y 处的弦宽：圆心在中线，半径 `screenSize / 2`。
     *
     * y 落在圆外（`|dy| >= r`）时返回 0 —— 那一行本来就只有一角可见。
     */
    fun chordWidthAt(y: Float, radius: Float): Float {
        if (radius <= 0f) return 0f
        val dy = y - radius
        val squared = radius * radius - dy * dy
        if (squared <= 0f) return 0f
        return 2f * sqrt(squared)
    }

    /**
     * 表冠像素增量 -> 行数，余数留到下一次。
     *
     * 终端是**连续滚动、不吸附**（与 M3E 的 `snapFlingBehavior` 相反），
     * 所以这里只把像素累计够一行就走一行，向零取整（不够一行不跳）。
     */
    fun rotaryLines(accumulated: Float, delta: Float, linePx: Float): RotaryStep {
        if (linePx <= 0f) return RotaryStep(0f, 0)
        val total = accumulated + delta
        val lines = (total / linePx).toInt()
        return RotaryStep(total - lines * linePx, lines)
    }

    /**
     * 光标只能停在可操作的设置行上：分区头不是选项，落在它上面既不能拨也不能确认。
     *
     * [direction] 是这一步的移动方向：正 = 往后翻，负 = 往前翻，0 = 没有移动（就地吸附）。
     * 落在分区头上时**先顺着移动方向找**，找不到再反向 —— 固定"先下后上"会让往上翻一格
     * 正好落在分区头上的光标被吸回原行，列表永远翻不回去（真机实测连续上翻 13 次零位移）。
     */
    fun nearestItemRow(size: Int, index: Int, direction: Int, isItem: (Int) -> Boolean): Int {
        if (size <= 0) return 0
        val clamped = index.coerceIn(0, size - 1)
        if (isItem(clamped)) return clamped
        val forward = direction >= 0
        for (step in 1..size) {
            val down = clamped + step
            val up = clamped - step
            if (forward) {
                if (down < size && isItem(down)) return down
                if (up >= 0 && isItem(up)) return up
            } else {
                if (up >= 0 && isItem(up)) return up
                if (down < size && isItem(down)) return down
            }
        }
        return clamped
    }
}

/** 表冠滚动的结果：剩余像素 + 这一步该走几行（正 = 向下翻）。 */
data class RotaryStep(val remainder: Float, val lines: Int)
