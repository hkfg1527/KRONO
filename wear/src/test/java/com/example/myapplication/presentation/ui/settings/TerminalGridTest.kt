package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.presentation.ui.settings.stylekit.TerminalText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 终端行网格与字符协议的可执行规格。
 *
 * 钉的是两件在真机上出过事、而且都能用算术证明的事：
 * 1. **不露半行**：视口高严格等于行数 × 行高（384 ÷ 36 = 10.67，旧实现写死行数就露了半行）。
 * 2. **不压圆边**：每行宽度取该行上下两边弦长的较小值，于是行宽从正中向两端收窄，
 *    越界恒为 0 —— 整块文本内接于圆，而不是一个矩形硬塞进圆里。
 */
class TerminalGridTest {

    // density 2.0：18dp = 36px，与两台真机一致
    private val linePx = 36f
    private val marginPx = 8f
    private val minRowWidthPx = 192f

    /** 真机尺寸：Pixel Watch 2 = 384px（192dp），TicWatch = 466px（233dp）。 */
    private val pixelWatch = 384f
    private val ticWatch = 466f

    private fun lines(screen: Float) =
        TerminalGrid.linesFor(screen, linePx, marginPx, minRowWidthPx)

    @Test
    fun pixelWatch2FitsEightWholeRows() {
        assertEquals("192dp 屏必须放 8 整行", 8, lines(pixelWatch))
        // 再多一行，最窄那行就低于门槛 —— 证明这条取舍真的在起作用，而不是永远返回上限
        assertTrue(
            "9 行时最窄行必须低于门槛，否则应放 9 行",
            TerminalGrid.rowWidthPx(pixelWatch, 9, 0, linePx, marginPx) < minRowWidthPx,
        )
    }

    @Test
    fun ticWatchFitsElevenWholeRows() {
        assertEquals("233dp 屏必须放 11 整行", 11, lines(ticWatch))
        assertTrue(
            "12 行时最窄行必须低于门槛",
            TerminalGrid.rowWidthPx(ticWatch, 12, 0, linePx, marginPx) < minRowWidthPx,
        )
    }

    @Test
    fun viewportIsAlwaysAWholeNumberOfRows() {
        for (screen in listOf(pixelWatch, ticWatch)) {
            val rows = lines(screen)
            val block = TerminalGrid.blockHeightPx(rows, linePx)
            assertEquals("视口高必须是整行倍数", 0f, block % linePx, 1e-4f)
            assertTrue("视口高 $block 不能超过屏高 $screen", block <= screen)
            assertTrue("单侧余量必须非负", (screen - block) / 2f >= 0f)
        }
    }

    /**
     * 核心几何断言：每一行的左右边缘都落在圆内。
     *
     * 行宽取的是"行上边与下边弦长的较小值"，所以这条在任意屏上都必须成立；
     * 只要有人把 [TerminalGrid.rowWidthPx] 改成按行中线算，这条立刻红。
     */
    @Test
    fun noRowEverCrossesTheCircle() {
        for (screen in listOf(pixelWatch, ticWatch)) {
            val rows = lines(screen)
            val radius = screen / 2f
            val top = TerminalGrid.blockTopPx(screen, rows, linePx)
            for (row in 0 until rows) {
                val width = TerminalGrid.rowWidthPx(screen, rows, row, linePx, marginPx)
                val rowTop = top + row * linePx
                val rowBottom = rowTop + linePx
                val allowed = minOf(
                    TerminalGrid.chordWidthAt(rowTop, radius),
                    TerminalGrid.chordWidthAt(rowBottom, radius),
                )
                assertTrue(
                    "第 $row 行宽 $width 越过弦宽 $allowed（屏 $screen）",
                    width <= allowed + 1e-3f,
                )
            }
        }
    }

    /** 行宽必须关于屏幕中线对称：不对称会让同一列取值随行左右跳。 */
    @Test
    fun rowWidthsAreSymmetricAroundTheCentre() {
        val rows = lines(pixelWatch)
        for (row in 0 until rows / 2) {
            val mirrored = rows - 1 - row
            assertEquals(
                "第 $row 行与第 $mirrored 行必须等宽",
                TerminalGrid.rowWidthPx(pixelWatch, rows, row, linePx, marginPx),
                TerminalGrid.rowWidthPx(pixelWatch, rows, mirrored, linePx, marginPx),
                1e-3f,
            )
        }
    }

    /** 行宽从两端向正中单调变宽（允许相等），这是"内接于圆"的形态。 */
    @Test
    fun rowWidthGrowsTowardsTheMiddle() {
        val rows = lines(pixelWatch)
        for (row in 0 until rows / 2) {
            val here = TerminalGrid.rowWidthPx(pixelWatch, rows, row, linePx, marginPx)
            val next = TerminalGrid.rowWidthPx(pixelWatch, rows, row + 1, linePx, marginPx)
            assertTrue("第 $row 行（$here）必须不宽于第 ${row + 1} 行（$next）", here <= next + 1e-3f)
        }
    }

    /** 收窄必须是真的：首行要比正中那行窄一大截，否则"适配圆屏"就是空话。 */
    @Test
    fun theGridActuallyTapers() {
        val rows = lines(pixelWatch)
        val first = TerminalGrid.rowWidthPx(pixelWatch, rows, 0, linePx, marginPx)
        val middle = TerminalGrid.rowWidthPx(pixelWatch, rows, rows / 2, linePx, marginPx)
        assertTrue("首行 $first 必须明显窄于中线 $middle", first < middle * 0.8f)
        // 保留原有 10 格的最小宽度，给 KRONO 和分区名留足空间。
        assertTrue("首行 $first 必须放得下顶栏", first >= 112f)
    }

    @Test
    fun degenerateScreensFallBackToTheMinimum() {
        assertEquals(TerminalGrid.MinLines, lines(0f))
        assertEquals(TerminalGrid.MinLines, TerminalGrid.linesFor(384f, 0f, marginPx, minRowWidthPx))
        // 屏太窄：最窄行永远达不到门槛，也要给出最小行数而不是 0
        assertEquals(TerminalGrid.MinLines, TerminalGrid.linesFor(120f, linePx, marginPx, minRowWidthPx))
    }

    @Test
    fun rotaryAccumulatesPixelsIntoWholeLines() {
        // 半行不够，不能跳
        val first = TerminalGrid.rotaryLines(0f, 18f, linePx)
        assertEquals(0, first.lines)
        assertEquals(18f, first.remainder, 1e-4f)

        // 再给半行：累计够一行，走一行，余数清零
        val second = TerminalGrid.rotaryLines(first.remainder, 18f, linePx)
        assertEquals(1, second.lines)
        assertEquals(0f, second.remainder, 1e-4f)

        // 一次给三行半：走三行，余半行
        val third = TerminalGrid.rotaryLines(0f, 126f, linePx)
        assertEquals(3, third.lines)
        assertEquals(18f, third.remainder, 1e-4f)
    }

    @Test
    fun rotaryScrollsBackwardsWithTheSameRemainderRule() {
        val up = TerminalGrid.rotaryLines(0f, -36f, linePx)
        assertEquals(-1, up.lines)
        assertEquals(0f, up.remainder, 1e-4f)

        // 向零取整：不够一行就一行都不走（否则反向会"回弹"一格）
        val partial = TerminalGrid.rotaryLines(0f, -20f, linePx)
        assertEquals(0, partial.lines)
        assertEquals(-20f, partial.remainder, 1e-4f)
    }

    @Test
    fun rotaryGuardRejectsZeroLineHeight() {
        val step = TerminalGrid.rotaryLines(5f, 100f, 0f)
        assertEquals(0, step.lines)
        assertEquals(0f, step.remainder, 1e-4f)
    }

    /**
     * 光标跨过分区头时必须**顺着移动方向**落到下一条设置行。
     *
     * 真机实测：光标在 `Long-term memory`（第 4 行）往上翻一格正好落在 `# Memory & prompt`
     * （第 3 行）上，"先下后上"的就近吸附把它吸回第 4 行 —— 连续上翻 13 次零位移，
     * 上面 35 行全部够不着。
     */
    @Test
    fun cursorSkipsHeadersInTheDirectionOfTravel() {
        // 行：0 头 / 1 项 / 2 项 / 3 头 / 4 项
        val isItem = { i: Int -> i == 1 || i == 2 || i == 4 }

        // 往上翻一格落在分区头（3）上：继续往上到 2，而不是吸回 4
        assertEquals(2, TerminalGrid.nearestItemRow(5, 3, -1, isItem))

        // 往下翻一格落在分区头（0）上：继续往下到 1
        assertEquals(1, TerminalGrid.nearestItemRow(5, 0, 1, isItem))

        // 本来就在设置行上：原地不动
        assertEquals(4, TerminalGrid.nearestItemRow(5, 4, -1, isItem))
        assertEquals(1, TerminalGrid.nearestItemRow(5, 1, 1, isItem))

        // 没有移动方向（就地吸附）：保持"先下后上"
        assertEquals(1, TerminalGrid.nearestItemRow(5, 0, 0, isItem))

        // 越界先夹取，再按方向吸附
        assertEquals(4, TerminalGrid.nearestItemRow(5, 99, 1, isItem))
        assertEquals(1, TerminalGrid.nearestItemRow(5, -5, -1, isItem))

        // 空列表不能越界
        assertEquals(0, TerminalGrid.nearestItemRow(0, 3, 1) { true })
    }

    // ===================== 字符协议 =====================

    @Test
    fun toggleValuesAreTheSameWidthSoTheRightColumnStaysAligned() {
        assertEquals("[ ON  ]", TerminalText.toggleValue(true))
        assertEquals("[ OFF ]", TerminalText.toggleValue(false))
        assertEquals(
            "ON / OFF 必须等宽，否则右列会随开关状态左右跳",
            TerminalText.toggleValue(true).length,
            TerminalText.toggleValue(false).length,
        )
    }

    @Test
    fun valueBarFillsProportionallyAndClamps() {
        assertEquals("[■■■■□□□□]", TerminalText.valueBar(0.5f, 0f, 1f))
        assertEquals("[□□□□□□□□]", TerminalText.valueBar(0f, 0f, 1f))
        assertEquals("[■■■■■■■■]", TerminalText.valueBar(1f, 0f, 1f))
        assertEquals("[■■■■■■■■]", TerminalText.valueBar(9f, 0f, 1f))
        assertEquals("[□□□□□□□□]", TerminalText.valueBar(-9f, 0f, 1f))
    }

    @Test
    fun valueBarSurvivesAnInvertedRange() {
        // 配错的区间按 0% 处理，不抛异常
        assertEquals("[□□□□□□□□]", TerminalText.valueBar(0.5f, 1f, 0f))
    }

    @Test
    fun valueBarRendersAnExactEightCellWidth() {
        for (v in listOf(0f, 0.13f, 0.5f, 0.87f, 1f)) {
            assertEquals("格子数必须恒为 8（含两侧方括号共 10 字符）", 10, TerminalText.valueBar(v, 0f, 1f).length)
        }
    }

    @Test
    fun decorateNeverDoublePrefixes() {
        assertEquals("> 设备状态", TerminalText.decorate("设备状态"))
        assertEquals(">> 设备状态", TerminalText.decorate("设备状态", active = true))
        // 已经带前缀（或子项缩进）时不再叠加
        assertEquals("> 设备状态", TerminalText.decorate("> 设备状态"))
        assertEquals(">> 设备状态", TerminalText.decorate(">> 设备状态", active = true))
        assertEquals("  └ 力度", TerminalText.decorate("  └ 力度"))
    }

    @Test
    fun cursorBlinksOnAHalfPeriod() {
        assertEquals(TerminalText.CURSOR_BLOCK, TerminalText.cursor(0))
        assertEquals("前半周期亮", TerminalText.CURSOR_BLOCK, TerminalText.cursor(599))
        assertEquals("后半周期灭", " ", TerminalText.cursor(600))
        assertEquals(TerminalText.CURSOR_BLOCK, TerminalText.cursor(1200))
        // 负相位按 0 处理，不能闪成随机
        assertEquals(TerminalText.CURSOR_BLOCK, TerminalText.cursor(-5))
    }

    @Test
    fun pageLabelClampsAnOutOfRangePage() {
        assertEquals("2/4", TerminalText.pageLabel(2, 4))
        // 页码越界（滚动过程中会短暂出现）不许打印 0/4 或 9/4
        assertEquals("1/4", TerminalText.pageLabel(0, 4))
        assertEquals("4/4", TerminalText.pageLabel(9, 4))
        assertEquals("1/1", TerminalText.pageLabel(1, 0))
    }

    @Test
    fun versionLabelDropsAnEmptyVersion() {
        assertEquals("v0.0.0.291", TerminalText.versionLabel("0.0.0.291"))
        assertEquals("空版本不许只画一个 v", "", TerminalText.versionLabel(""))
        assertEquals("", TerminalText.versionLabel("   "))
    }

    // ===================== 显示宽度：圆屏按格排版 =====================

    @Test
    fun cjkCountsAsTwoCells() {
        assertEquals("ASCII 一格", 3, TerminalText.cellWidth("abc"))
        assertEquals("汉字两格", 4, TerminalText.cellWidth("连接"))
        // `>` + 空格 = 2 格，两个汉字各 2 格 → 6
        assertEquals("中英混排按各自宽度累加", 6, TerminalText.cellWidth("> 连接"))
        assertEquals("空串是 0", 0, TerminalText.cellWidth(""))
    }

    @Test
    fun sectionHeaderFillsExactlyTheGivenCellBudget() {
        val header = TerminalText.sectionHeader("连接", cells = 26)
        assertEquals("补满 26 格", 26, TerminalText.cellWidth(header))
        assertTrue("必须以分区前缀开头", header.startsWith("# 连接 "))
        assertTrue("只能用规则线字符收尾", header.endsWith(TerminalText.RULE_CHAR))

        // 换一个预算，横线跟着变长 —— 证明它不是写死的常量
        val narrow = TerminalText.sectionHeader("连接", cells = 14)
        assertEquals("窄行补满 14 格", 14, TerminalText.cellWidth(narrow))
        assertTrue("窄行必须比宽行短", narrow.length < header.length)
    }

    @Test
    fun sectionHeaderDegradesToJustTheTitleWhenTheBudgetIsTight() {
        val header = TerminalText.sectionHeader("连接", cells = 6)
        assertEquals("预算只够标题时不画横线", "# 连接", header)
        assertEquals("预算为 0 也不抛异常", "# 连接", TerminalText.sectionHeader("连接", cells = 0))
    }

    @Test
    fun ruleIsClampedToTheDocumentedMaximum() {
        assertEquals(TerminalText.RULE_CELLS, TerminalText.rule().length)
        assertTrue("规则线只用一种字符", TerminalText.rule().all { it == '─' })
        assertEquals(
            "超长请求被夹到硬上限",
            TerminalText.RULE_CELLS_MAX,
            TerminalText.rule(999).length,
        )
        assertTrue("硬上限必须比默认长度大，否则默认值本身就被夹了", TerminalText.RULE_CELLS_MAX > TerminalText.RULE_CELLS)
        assertEquals("负数退化为空串", "", TerminalText.rule(-3))
    }

    @Test
    fun statusLineFitsTheNarrowestRowOnA192DpScreen() {
        // 8 行时首行可用宽度 238px；10sp 等宽约 11.25px/格 → 21 格
        val narrowest = TerminalGrid.rowWidthPx(pixelWatch, 8, 0, linePx, marginPx)
        val cells = (narrowest / 11.25f).toInt()
        assertEquals("KRONO", TerminalText.BANNER_NAME)
        val status = TerminalText.versionLabel("0.0.0.291") + " " + TerminalText.pageLabel(1, 5)
        assertTrue(
            "状态行 `$status` 占 ${TerminalText.cellWidth(status)} 格，必须装进首行的 $cells 格",
            TerminalText.cellWidth(status) <= cells,
        )
        assertTrue(
            "顶栏产品名必须装进首行",
            TerminalText.cellWidth(TerminalText.BANNER_NAME) <= cells,
        )
        assertTrue("顶栏 + 分区名也不能超", abs(TerminalText.cellWidth(TerminalText.BANNER_NAME) + 2 + 4) <= cells)
    }
}
