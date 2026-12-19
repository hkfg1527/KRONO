package com.example.myapplication.presentation.ui.settings.stylekit

import kotlin.math.roundToInt

/**
 * 终端档的**文本形态真源**：前缀、取值、字符条、光标、显示宽度。
 *
 * 放在 stylekit 而不是渲染文件里，是为了让"前缀怎么加、加几层、一行占几个字"能被单测钉住 ——
 * 终端最容易出的事故是前缀重复拼（`> > 标题`）或把用户自己输入的 `>` 也当成前缀。
 *
 * 圆屏上还有第二个几何问题：**每行宽度不同**（见 `TerminalGrid.rowWidthPx`），
 * 所以"一行放得下几个字"必须能算 —— [cellWidth] 与 [sectionHeader] 就是那把尺子。
 */
object TerminalText {

    /** 普通行前缀（可点的行）。 */
    const val ROW_PREFIX = "> "

    /** 选中 / 焦点行前缀：双尖括号表示"这条在焦点上"。 */
    const val ACTIVE_PREFIX = ">> "

    /** 只读行 / 副标题的缩进：不画前缀，避免整页全是 `>` 抢注意力。 */
    const val READONLY_INDENT = "  "

    /** 子项缩进（挂在副标题下）。 */
    const val CHILD_PREFIX = "  └ "

    /** 分区头前缀。 */
    const val SECTION_PREFIX = "# "

    /** 规则线字符。 */
    const val RULE_CHAR = "─"

    /** 规则线最长格数：超过它说明屏比圆还宽，不该再长。 */
    const val RULE_CELLS = 26

    /** 规则线的硬上限：调用方传入的格数一律夹到这里，防止一行画出屏外。 */
    const val RULE_CELLS_MAX = 40

    /** 数值条格子数。 */
    const val BAR_CELLS = 8

    /** 光标方块。 */
    const val CURSOR_BLOCK = "█"

    /** 光标周期（毫秒）：亮一半、灭一半。 */
    const val CURSOR_PERIOD_MS = 600L

    /** 产品名（不翻译）：顶栏左半边。 */
    const val BANNER_NAME = "KRONO"

    /** 版本号前缀：`v0.0.0.291`。 */
    const val VERSION_PREFIX = "v"

    /** 开关取值：`[ ON  ]` / `[ OFF ]`，两者等宽（4 字符），右列才对得齐。 */
    fun toggleValue(on: Boolean): String = if (on) "[ ON  ]" else "[ OFF ]"

    /** 规则线。 */
    fun rule(cells: Int = RULE_CELLS): String = RULE_CHAR.repeat(cells.coerceIn(0, RULE_CELLS_MAX))

    /**
     * 文本占几个等宽格。
     *
     * 等宽字体里 CJK 恰好是 ASCII 的两倍宽，所以"这一行还剩几格"必须按这个口径算，
     * 否则 `# 连接 ─────` 会在中文标题后多画一倍横线、越过圆弧。
     */
    fun cellWidth(text: String): Int {
        var cells = 0
        for (ch in text) cells += if (isWide(ch)) 2 else 1
        return cells
    }

    /**
     * 分区头：`# 标题 ─────`，横线补满 [cells] 格。
     *
     * [cells] 由该行可用宽度换算（见调用方），所以同一份代码在 192dp 与 233dp 上都能补到边。
     * 横线为 0 时不画空格，避免行尾挂一个看不见的字符。
     */
    fun sectionHeader(title: String, cells: Int = RULE_CELLS): String {
        val head = SECTION_PREFIX + title
        val used = cellWidth(head)
        val ruleCells = (cells - used - 1).coerceAtMost(RULE_CELLS)
        return if (ruleCells <= 0) head else head + " " + rule(ruleCells)
    }

    /**
     * 给一行标题加前缀；已经是前缀形态就不再叠加。
     *
     * 终端在"整页"与"子页弹层"里共用同一套行渲染，一处拼错就会变成 `> > 标题`。
     */
    fun decorate(title: String, active: Boolean = false): String {
        if (title.startsWith(ROW_PREFIX) || title.startsWith(ACTIVE_PREFIX) || title.startsWith(CHILD_PREFIX)) {
            return title
        }
        return (if (active) ACTIVE_PREFIX else ROW_PREFIX) + title
    }

    /**
     * 数值条：`[■■■■□□□□]`。
     *
     * 区间非法（上界 <= 下界）时按 0% 处理，不抛异常 —— 设置项里确实出现过 range 配错。
     */
    fun valueBar(value: Float, rangeStart: Float, rangeEnd: Float, cells: Int = BAR_CELLS): String {
        val safeCells = cells.coerceIn(1, 24)
        val span = rangeEnd - rangeStart
        val ratio = if (span <= 0f) 0f else ((value - rangeStart) / span).coerceIn(0f, 1f)
        val filled = (ratio * safeCells).roundToInt().coerceIn(0, safeCells)
        return "[" + "■".repeat(filled) + "□".repeat(safeCells - filled) + "]"
    }

    /** 光标在某一时刻的形态：前半周期亮、后半周期灭。纯函数，时序能被单测钉住。 */
    fun cursor(phaseMs: Long, periodMs: Long = CURSOR_PERIOD_MS): String {
        val period = if (periodMs <= 0L) CURSOR_PERIOD_MS else periodMs
        val phase = if (phaseMs < 0L) 0L else phaseMs
        return if ((phase / period) % 2L == 0L) CURSOR_BLOCK else " "
    }

    /** 页码标签：`2/5`。越界值夹回合法区间，滚动过程中不会打印 `0/5` 或 `9/5`。 */
    fun pageLabel(page: Int, pages: Int): String {
        val safePages = pages.coerceAtLeast(1)
        return "${page.coerceIn(1, safePages)}/$safePages"
    }

    /** 版本标签：`v0.0.0.291`。空版本不给一个孤零零的 `v`。 */
    fun versionLabel(versionName: String): String =
        if (versionName.isBlank()) "" else VERSION_PREFIX + versionName

    /** 东亚宽字符判定：CJK 汉字、假名、谚文、全角标点都占两格。 */
    private fun isWide(ch: Char): Boolean {
        val code = ch.code
        return code in 0x1100..0x115F ||
            code in 0x2E80..0xA4CF ||
            code in 0xAC00..0xD7A3 ||
            code in 0xF900..0xFAFF ||
            code in 0xFE30..0xFE6F ||
            code in 0xFF00..0xFF60 ||
            code in 0xFFE0..0xFFE6
    }
}
