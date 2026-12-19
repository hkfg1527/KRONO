package com.example.myapplication.presentation.ui.metrics

/**
 * 圆屏尺寸档位。
 *
 * - [Compact]：最窄的圆屏（Pixel Watch 2 = 192dp）。192dp 是真实设备下界；
 * - [Standard]：192dp 与 240dp 之间的插值带（真机里没有落在这一档的设备，只有系统的可调显示
 *   大小或自定义 qualifier 会落进来，所以派生值按宽度线性插值）；
 * - [Wide]：240dp 及以上的圆屏（480px@2x 模拟器 = 240dp，是本项目验证过的**最宽**真实圆屏）。
 */
enum class ScreenTier { Compact, Standard, Wide }

/**
 * 屏幕度量的**唯一真源**（纯函数 + 不可变数据，零 Compose 依赖，JVM 单测直接覆盖）。
 *
 * ## 为什么要它
 * 改造前，屏宽/屏高在十来个文件里各读各的 LocalConfiguration / LocalWindowInfo，
 * 断点也各写各的：192（设置页插值下界 / 引导页最窄档）、210（空态排版 + 翼菜单 hero 档）、
 * 233（引导页设计参考）、240（设置页插值上界 / 引导页模拟器档）。改一处尺寸要翻十来个文件，
 * 而且看不出哪两个阈值其实是同一个判据。现在所有屏幕尺寸派生值只在这里算一次。
 *
 * ## 断点取值依据（都是代码里已有的数，不是新发明的）
 * | 值 | 依据 |
 * | --- | --- |
 * | [CompactDiameterDp] = 192 | Pixel Watch 2 384px @2x；SettingsType 插值下界；OnboardingGeometry 最窄档 |
 * | [CompactWidthThresholdDp] = 210 | EmptyStateLayout.CompactWidthDp 与 WingMenuTransformMath.CompactPageWidthThreshold |
 * | [SettingsStackedValueUntilDp] = 216 | 192..240 插值带的中点（240 − 48×0.5），216dp 起标题一行放得下 |
 * | [ReferenceDiameterDp] = 233 | TicWatch Pro 5 466px @2x；引导页设计参考直径 |
 * | [WideDiameterDp] = 240 | 480px @2x 模拟器；SettingsType 插值上界（超出按这一档夹取） |
 *
 * **没有 320dp 这一档**：主源码里出现的 320 全是 density = 320dpi，没有任何 320dp 的版面判据。
 * 所以超过 240dp 一律夹到最宽档（沿用 SettingsType 的既有口径），见 ScreenMetricsTest 的断言。
 *
 * ## 单位约定
 * 入参出参一律 **dp 系**（字体档是 sp 数值，不含单位）。px 只出现在需要画布坐标的地方，
 * 由调用方用 LocalDensity 换算；本对象不持有密度。
 *
 * ## 字体缩放
 * [fontScale] 只走 [scaledSp] 这一条显式通道，**不参与**任何断点或尺寸派生：
 * Compose 的 sp 在绘制时本来就会乘系统 fontScale，屏度量再乘一遍就是双重缩放。
 * 默认 1f = 恒等变换，所以 192dp 的数值与改造前逐位相同。
 */
data class ScreenMetrics(
    val widthDp: Float,
    val heightDp: Float,
    val fontScale: Float = StandardFontScale,
    val isRound: Boolean = true,
) {

    /** 屏高：非有限输入按 0 处理，保证纵向派生值不产生 NaN。 */
    val safeHeightDp: Float
        get() = if (heightDp.isFinite()) heightDp.coerceAtLeast(0f) else 0f

    /** 圆屏直径 = 短边，且不低于最窄真实圆屏（比 192 更窄不再继续压缩字号）。 */
    val circleDiameterDp: Float
        get() {
            val raw = if (widthDp.isFinite() && heightDp.isFinite()) minOf(widthDp, heightDp) else Float.NaN
            return if (raw.isNaN()) CompactDiameterDp else raw.coerceAtLeast(CompactDiameterDp)
        }

    /**
     * 排版紧凑判据：与改造前逐字一致 —— 宽度大于 0 且小于 210dp。
     *
     * 那个「大于 0」不是多余的：0dp（未测量 / 占位）在旧实现里**不算**紧凑屏，于是走常规字号。
     * 保持原样，避免屏宽尚未测量的一帧突然换成紧凑档。
     */
    val isCompact: Boolean
        get() = widthDp > 0f && widthDp < CompactWidthThresholdDp

    /** 是否已经到顶的宽屏（240dp 及以上）。 */
    val isWide: Boolean
        get() = widthDp >= WideDiameterDp

    /** 派生值档位。退化输入（0 / NaN / 负数）归 [ScreenTier.Compact]，与字号档的夹取口径一致。 */
    val tier: ScreenTier
        get() = when {
            !widthDp.isFinite() || widthDp <= 0f -> ScreenTier.Compact
            widthDp < CompactWidthThresholdDp -> ScreenTier.Compact
            widthDp >= WideDiameterDp -> ScreenTier.Wide
            else -> ScreenTier.Standard
        }

    /** 设置页字号带：宽度先夹到 [CompactDiameterDp, WideDiameterDp]，NaN 回落到最窄档。 */
    private val settingsBandWidthDp: Float
        get() = if (widthDp.isFinite()) widthDp.coerceIn(CompactDiameterDp, WideDiameterDp) else CompactDiameterDp

    /** 插值位置：0 = 最窄档（192dp），1 = 最宽档（240dp）。 */
    private val settingsBandFraction: Float
        get() = ((settingsBandWidthDp - CompactDiameterDp) / (WideDiameterDp - CompactDiameterDp)).coerceIn(0f, 1f)

    // ---------------- 设置页字号档 ----------------

    val settingsTitleSp: Float
        get() = lerp(SettingsTitleSpNarrow, SettingsTitleSpWide, settingsBandFraction)

    val settingsTitleLineHeightSp: Float
        get() = lerp(SettingsTitleLineHeightNarrowSp, SettingsTitleLineHeightWideSp, settingsBandFraction)

    val settingsSecondarySp: Float
        get() = lerp(SettingsSecondarySpNarrow, SettingsSecondarySpWide, settingsBandFraction)

    val settingsSecondaryLineHeightSp: Float
        get() = lerp(SettingsSecondaryLineHeightNarrowSp, SettingsSecondaryLineHeightWideSp, settingsBandFraction)

    val settingsRowMinHeightDp: Float
        get() = lerp(SettingsRowMinHeightNarrowDp, SettingsRowMinHeightWideDp, settingsBandFraction)

    /** 标题行数上限：插值带半程以内（小于 [SettingsStackedValueUntilDp]）允许两行，再宽一行放得下。 */
    val settingsTitleMaxLines: Int
        get() = if (settingsBandWidthDp < SettingsStackedValueUntilDp) {
            SettingsTitleMaxLinesNarrow
        } else {
            SettingsTitleMaxLinesWide
        }

    /** 取值是否落到标题下方单独一行（窄屏两列放不下）。 */
    val settingsStackedValue: Boolean
        get() = settingsBandWidthDp < SettingsStackedValueUntilDp

    // ---------------- 空态排版 ----------------

    val greetingFontSizeSp: Float
        get() = if (isCompact) GreetingFontSizeCompactSp else GreetingFontSizeRegularSp

    val greetingLineHeightSp: Float
        get() = if (isCompact) GreetingLineHeightCompactSp else GreetingLineHeightRegularSp

    /** 空态整列上提量：紧凑屏把卡片底边让开主球。 */
    val emptyStateLiftDp: Float
        get() = if (isCompact) EmptyStateLiftCompactDp else EmptyStateLiftRegularDp

    /** 紧凑屏问候卡垂直内边距（上下各一份）；常规屏沿用卡片默认值，由调用方传。 */
    val greetingCardCompactPaddingDp: Float
        get() = GreetingCardCompactPaddingDp

    /** 警告行底部与中心 Orb 顶部的最小间隔。 */
    val emptyStateMinOrbGapDp: Float
        get() = EmptyStateMinOrbGapDp

    // ---------------- 翼菜单 hero 档 ----------------

    val heroMaxHeightDp: Float
        get() = if (isCompact) HeroMaxHeightCompactDp else HeroMaxHeightRegularDp

    val heroPrimaryMaxLines: Int
        get() = if (isCompact) HeroPrimaryMaxLinesCompact else HeroPrimaryMaxLinesRegular

    /** 根级大条目是否显示次行：紧凑屏只留标题，把高度让给"不滚动看全"。 */
    val rootEntryShowsSubtitle: Boolean
        get() = !isCompact

    // ---------------- 引导页 ----------------

    /** 引导页在 [CompactDiameterDp]..[ReferenceDiameterDp] 之间的插值位置（0..1）。 */
    val onboardingProgress: Float
        get() = ((circleDiameterDp - CompactDiameterDp) / (ReferenceDiameterDp - CompactDiameterDp)).coerceIn(0f, 1f)

    // ---------------- 审批区 ----------------

    /** 审批态底栏块高：BottomBarReserve 76 − Space.Md 12 = 64dp。 */
    val approvalBlockHeightDp: Float
        get() = ApprovalBlockHeightDp

    /** 审批滑轨的视觉胶囊高（触控热区仍是 44dp）。 */
    val approvalCapsuleHeightDp: Float
        get() = ApprovalCapsuleHeightDp

    /** 「记住并放行」条带高：审批块高 − 滑轨热区高 = 20dp。 */
    val approvalRememberBandHeightDp: Float
        get() = ApprovalBlockHeightDp - ApprovalTrackTouchHeightDp

    /** 固定头总高 = 圆屏留白 + 标题行 + 到条的间距 + 条 + 到内容带的间距 = 58dp。 */
    val approvalHeaderHeightDp: Float
        get() = ApprovalHeaderTopPadDp + ApprovalHeaderTitleLineDp + ApprovalHeaderTitleToBarsDp +
            ApprovalBarsDp + ApprovalBlockGapDp

    /** 内容带底边距屏幕底的总预留 = 底距 + 审批块高 + 间隙 = 88dp。 */
    val approvalContentBandReserveDp: Float
        get() = ApprovalBarBottomInsetDp + ApprovalBlockHeightDp + ApprovalContentToTrackGapDp

    /** 可滚动内容带高度 = 屏高 − 预留 − 固定头；屏高不够时夹到 0。 */
    val approvalContentBandHeightDp: Float
        get() = (safeHeightDp - approvalContentBandReserveDp - approvalHeaderHeightDp).coerceAtLeast(0f)

    /** 整叠高度：恒等于屏高（守恒式本身，供单测断言）。 */
    val approvalStackHeightDp: Float
        get() = approvalHeaderHeightDp + approvalContentBandHeightDp + approvalContentBandReserveDp

    /** 审批文案宽 = 屏宽 × 0.80，夹在 [ApprovalTextWidthMinDp, ApprovalTextWidthMaxDp]。 */
    val approvalTextWidthDp: Float
        get() = if (widthDp.isFinite()) {
            (widthDp * ApprovalTextWidthRatio).coerceIn(ApprovalTextWidthMinDp, ApprovalTextWidthMaxDp)
        } else {
            ApprovalTextWidthMinDp
        }

    // ---------------- 底栏 ----------------

    /** 底栏栏心 y（屏幕坐标）= 屏高 − 底距 − 半栏高。 */
    val bottomBarCenterYDp: Float
        get() = safeHeightDp - BottomBarBottomInsetDp - BottomBarBlockHeightDp / 2f

    /** 熔球画布高 = 底栏高 + 上下各出血 10dp。 */
    val metaballCanvasHeightDp: Float
        get() = BottomBarBlockHeightDp + MetaballCanvasBleedDp * 2f

    // ---------------- 字体缩放 ----------------

    /** 夹到设置页能写出的区间（0.85..1.45）之后的字体缩放；NaN 退回 1。 */
    val effectiveFontScale: Float
        get() = if (fontScale.isFinite()) fontScale.coerceIn(FontScaleMin, FontScaleMax) else StandardFontScale

    /** 唯一的文字缩放通道：默认 fontScale = 1 时是恒等变换。 */
    fun scaledSp(baseSp: Float): Float = baseSp * effectiveFontScale

    companion object {

        // ---- 断点（依据见类注释的表格）----

        /** 最窄真实圆屏：Pixel Watch 2，384px @2x。 */
        const val CompactDiameterDp = 192f

        /** 紧凑排版阈值：窄于它才算小圆屏（空态排版与翼菜单 hero 档共用这一条）。 */
        const val CompactWidthThresholdDp = 210f

        /** 设置页插值带的中点：216dp 起标题一行放得下，取值不再下移。 */
        const val SettingsStackedValueUntilDp = 216f

        /** 引导页设计参考直径：TicWatch Pro 5，466px @2x。 */
        const val ReferenceDiameterDp = 233f

        /** 最宽真实圆屏：480px @2x 模拟器；超出按这一档夹取。 */
        const val WideDiameterDp = 240f

        // ---- 设置页字号档（两个锚点）----

        const val SettingsTitleSpNarrow = 13.5f
        const val SettingsTitleSpWide = 15.5f
        const val SettingsTitleLineHeightNarrowSp = 17f
        const val SettingsTitleLineHeightWideSp = 20f
        const val SettingsSecondarySpNarrow = 11.5f
        const val SettingsSecondarySpWide = 12.5f
        const val SettingsSecondaryLineHeightNarrowSp = 15f
        const val SettingsSecondaryLineHeightWideSp = 16f
        const val SettingsRowMinHeightNarrowDp = 56f
        const val SettingsRowMinHeightWideDp = 60f
        const val SettingsTitleMaxLinesNarrow = 2
        const val SettingsTitleMaxLinesWide = 1

        // ---- 空态排版 ----

        const val GreetingFontSizeCompactSp = 13f
        const val GreetingFontSizeRegularSp = 16f
        const val GreetingLineHeightCompactSp = 17f
        const val GreetingLineHeightRegularSp = 22f
        const val EmptyStateLiftCompactDp = 12f
        const val EmptyStateLiftRegularDp = 0f
        const val GreetingCardCompactPaddingDp = 6f
        const val EmptyStateMinOrbGapDp = 10f

        // ---- 翼菜单 hero 档 ----

        const val HeroMaxHeightCompactDp = 84f
        const val HeroMaxHeightRegularDp = 104f
        const val HeroPrimaryMaxLinesCompact = 1
        const val HeroPrimaryMaxLinesRegular = 2

        // ---- 底栏 / 胶囊（屏幕无关的令牌值，集中在这里避免各处再写一遍）----

        /** 底栏常驻块高（IdleBlockHeight）：主键 52dp + 上下余量。 */
        const val BottomBarBlockHeightDp = 58f

        /** 底栏底距：抬到 18dp 避开圆屏底部窄弦裁切。 */
        const val BottomBarBottomInsetDp = 18f

        /** 主键命中直径（Wear.Size.Orb）。 */
        const val OrbDiameterDp = 52f

        /** 主键可见直径：比命中区小一圈，展开后球翼之间才有净空隙。 */
        const val OrbVisualDiameterDp = 48f

        /** 翼可见直径（容器形变起点就是这颗圆）。 */
        const val WingVisualDiameterDp = 34f

        /**
         * 通用触控目标直径 44dp：**全工程唯一的 44dp 出处**（Wear.Size.Touch 也指向这里）。
         *
         * 刻意低于无障碍建议的 48dp —— 233dp 圆屏上页脚要留 2.10dp 圆周余量，
         * 理由见 WearTokens.Size.Touch 的 KDoc。改这个值等于重排引导页几何。
         */
        const val TouchTargetDp = 44f

        /** 翼命中区直径：就是通用触控目标（只用于圆屏裁切校验）。 */
        const val WingTouchDiameterDp = TouchTargetDp

        /** 翼中心相对屏中线的水平偏移。 */
        const val WingCenterOffsetDp = 49f

        /** 收起态贴边弧条总长。 */
        const val CollapsedStripLengthDp = 48f

        /** 收起态贴边弧条厚度（圆头半径 = 半厚）。 */
        const val CollapsedStripThicknessDp = 6f

        /** 熔球画布相对底栏块的上下出血。 */
        const val MetaballCanvasBleedDp = 10f

        /** 思考态拉长的胶囊宽（主键 52dp → 88dp，显示"停止"）。 */
        const val ThinkingStopCapsuleWidthDp = 88f

        /** 熔球点阵里麦克风原点离画布底边的偏移（点阵聚焦在主键附近，不是屏幕中心）。 */
        const val MatrixMicOriginOffsetDp = 34f

        // ---- 审批区 ----

        /** 审批态底栏块高：BottomBarReserve 76 − Space.Md 12。 */
        const val ApprovalBlockHeightDp = 64f

        /** 审批滑轨视觉胶囊高。 */
        const val ApprovalCapsuleHeightDp = 32f

        /** 滑轨触控热区高：就是通用触控目标（同一份 44dp，不再各写一个）。 */
        const val ApprovalTrackTouchHeightDp = TouchTargetDp

        /** 审批文案带底边的底栏底距。 */
        const val ApprovalBarBottomInsetDp = 12f

        /** 内容带与滑轨带之间的硬间隙。 */
        const val ApprovalContentToTrackGapDp = 12f

        /** 固定头顶部的圆屏安全留白。 */
        const val ApprovalHeaderTopPadDp = 8f

        /** 固定头标题行高（titleMedium 18/24sp 的行高）。 */
        const val ApprovalHeaderTitleLineDp = 24f

        /** 标题与危险条之间的间距。 */
        const val ApprovalHeaderTitleToBarsDp = 8f

        /** 危险条本身的高。 */
        const val ApprovalBarsDp = 8f

        /** 审批文案块间距（固定头到内容带也用同一条）。 */
        const val ApprovalBlockGapDp = 10f

        /** 审批文案宽下限：再窄正文就挤成字塔。 */
        const val ApprovalTextWidthMinDp = 148f

        /** 审批文案宽上限：240dp 圆屏上两侧各留 25dp 就够。 */
        const val ApprovalTextWidthMaxDp = 190f

        /** 审批文案宽占屏宽的比例。 */
        const val ApprovalTextWidthRatio = 0.80f

        // ---- 容器变形（设置页胶囊 / 抽屉）----

        /** 设置页胶囊落顶时拿不到实测位置的回退 y。 */
        const val SettingsHeaderFallbackTopDp = 46f

        /** 设置页落定胶囊的高。 */
        const val SettingsPillHeightDp = 36f

        /** 抽屉卡片宽度的测量兜底下限（px 系：不随密度换算）。 */
        const val DrawerCardMinWidthPx = 180f

        // ---- 翼 → 输入卡容器变形（官方 1.7.1 比例）----

        /** 官方 PaddingDefaults.horizontalContentPaddingPercentage。 */
        const val DialogHorizontalMarginPercent = 5.2f

        /** 官方 PaddingDefaults.verticalContentPaddingPercentage。 */
        const val DialogVerticalMarginPercent = 10.0f

        // ---- 字体缩放区间（与设置页滑杆可写范围一致）----

        const val FontScaleMin = 0.85f
        const val FontScaleMax = 1.45f
        const val StandardFontScale = 1f

        /** 只按宽度取档（圆屏下宽高相等，给只关心横向的调用方用）。 */
        fun ofWidth(widthDp: Float): ScreenMetrics = ScreenMetrics(widthDp, widthDp, StandardFontScale)

        fun of(
            widthDp: Float,
            heightDp: Float = widthDp,
            fontScale: Float = StandardFontScale,
            isRound: Boolean = true,
        ): ScreenMetrics = ScreenMetrics(widthDp, heightDp, fontScale, isRound)

        private fun lerp(from: Float, to: Float, fraction: Float): Float = from + (to - from) * fraction
    }
}
