package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import com.example.myapplication.presentation.ui.scroll.LocalCrownWeight
import com.example.myapplication.presentation.ui.scroll.LocalRowEntries
import com.example.myapplication.presentation.ui.scroll.rememberEnterState
import com.example.myapplication.presentation.ui.scroll.rememberListCrownWeight
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.wear.compose.material3.LocalContentColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SplitSwitchButton
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.presentation.ui.FlatTopClock
import com.example.myapplication.presentation.ui.TopClockBar
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.scroll.CircleFit
import com.example.myapplication.presentation.ui.scroll.SilkyMotion
import com.example.myapplication.presentation.ui.scroll.SilkyMotions
import com.example.myapplication.presentation.ui.scroll.rememberSilkyMotion
import com.example.myapplication.presentation.ui.scroll.silkyRotary
import com.example.myapplication.presentation.ui.scroll.rememberRowEntry
import com.example.myapplication.presentation.ui.scroll.silkyRow

/**
 * M3E 设置页的统一几何。
 *
 * 只留两条**必须**的常量：
 * 1. [RowMinHeight] —— 两种行（导航行 / 开关行）的下限高度，保证"胶囊大小统一"。
 *    官方 M3 组件本身**不再锁高**，所以统一靠下限而不是钉死：内容长高了行也跟着长。
 * 2. [RowSpacing] —— 行间间距。官方 M2.5 列表规范：间距取 4dp 的倍数，同组元素 4dp。
 *
 * 表冠、圆屏收边、逐行错峰入场**全部复用 `presentation/ui/scroll/SilkyScroll.kt`** ——
 * 那套是上一阶段在真机上反复调出来、用户认可过手感的实现，不重新发明。
 */
object SettingsLayout {

    /** 两种行的共同下限高度：对齐 Google Wear M3 饱满大胶囊手感（56dp）。 */
    val RowMinHeight: Dp = 56.dp

    /** 行间距：4dp 的倍数，同组元素取下限。 */
    val RowSpacing: Dp = 4.dp

    /**
     * 详情页内容区行距（修复③「头重脚轻」重排）：标题栏转为轻量后，内容行按组间 8dp
     * （仍是 4dp 的倍数）排布，视觉重心从标题移向内容。
     */
    val DetailRowSpacing: Dp = 8.dp

    /** 行内左右留白（组标题与大胶囊行共用基准）。 */
    val RowPadding: Dp = 14.dp

    /** 大胶囊行内容内边距：舒适饱满，还原官方设置大胶囊观感。 */
    val RowContentPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 12.dp)

    // Card aligns its content at the top. Give the inner Row the unused height.
    internal fun contentHeight(type: SettingsType, overrideHeight: Dp? = null): Dp =
        ((overrideHeight ?: maxOf(type.rowMinHeight, RowMinHeight)) -
            RowContentPadding.calculateTopPadding() - RowContentPadding.calculateBottomPadding()).coerceAtLeast(0.dp)
}

/**
 * 设置页三层共用的骨架。
 *
 * 骨架取自 [com.example.myapplication.presentation.ui.scroll.SilkyListScreen]：
 * `ScreenScaffold`（官方弧形时间 + 右侧滚动指示器）+ `TransformingLazyColumn` +
 * `Modifier.silkyRotary(state)`（表冠接上列表、与触摸共用同一套吸附）。
 * 三层用同一个骨架，于是返回键、指示器、边距、表冠手感在三层里完全一致。
 *
 * [centered] 给详情页用：内容比屏幕矮时垂直居中，而不是从顶部堆上去留半屏空白。
 *
 * [centerFirstItem] 是 B2：列表**静止在起点**时把首项中心锚到屏心
 * （判据：首项中心 y = 屏心 ±8px）。走官方锚点偏移（负值 = 首项落在顶距之下，
 * 滚动位置仍是列表起点），数值由纯函数 [SettingsFirstItemCenter.anchorScrollOffsetPx]
 * 计算；只在「无滚动进行中 + 已在列表起点」时锚定一次，离开起点绝不干预。
 * 不用 contentPadding：真机复验证明锚点机制会在 padding 变化时自动补偿滚动，
 * padding 方案结构性无效（见 [SettingsFirstItemCenter] 的依据注释）。
 * 详情页（[centered]）不套用：它们的整叠内容已按 `CenterVertically` 居中，再锚会双重偏移，
 * 且数值页内容高于屏心，锚了会把滑杆顶出可点区。
 */
@Composable
fun SettingsScreenScaffold(
    state: TransformingLazyColumnState,
    onBack: () -> Unit,
    motion: SilkyMotion = SilkyMotions.M3e,
    centered: Boolean = false,
    centerFirstItem: Boolean = false,
    /**
     * 表冠是否驱动这个列表。
     *
     * 数值详情页关掉它：那一页的表冠属于**读数**（逐格调值），如果同时挂 `silkyRotary`，
     * 转一格会既改值又滚列表。
     */
    rotaryTarget: Boolean = true,
    userScrollEnabled: Boolean = true,
    /** 悬浮对话卡片（如 SessionDrawer）可关闭内嵌时钟并使用紧凑内边距，避免裁剪 240dp 子页内容。 */
    showTimeText: Boolean = true,
    showEdgeButton: Boolean = true,
    /** Give the last shortcut enough travel to reach the crown focus at screen centre. */
    centerLastRowHeight: Dp? = null,
    /** Keep the edge back button reserved when a drawer swaps between pages. */
    pinEdgeButton: Boolean = false,
    tightCardPadding: Boolean = false,
    /** 行间距：列表页取默认 4dp；详情子页传 [SettingsLayout.DetailRowSpacing] 重排内容区（修复③）。 */
    rowSpacing: Dp = SettingsLayout.RowSpacing,
    content: TransformingLazyColumnScope.(SilkyMotion) -> Unit,
) {
    val effective = rememberSilkyMotion(motion)
    val screenMetrics = rememberScreenMetrics()
    val pinned = showEdgeButton && pinEdgeButton
    Box(Modifier.fillMaxSize().imePadding()) {
        ScreenScaffold(
            scrollState = state,
            // 官方边键：贴圆下缘的月牙形按钮，列表能往上滚时自己出来
            edgeButton = { if (showEdgeButton && !pinned) SettingsEdgeBackButton(onBack) },
            // TimeText is not rendered outside the app's AppScaffold; draw the clock overlay below.
            timeText = null,
            scrollIndicator = { ScrollIndicator(state) },
        ) { contentPadding ->
        val layoutDirection = LocalLayoutDirection.current
        // 首项居中垫高：TransformingLazyColumn 在顶部时会 pinToStart 到 contentPadding.top，
        // 事后用负偏移会被强行拉回；直接在进入时把首项前的顶部安全垫高给足，即可让第 1 张卡
        // 精确落在屏心且保持 canScrollBackward == false（下拉退出判定不受影响）。
        val effectivePadding = if (pinned) {
            PaddingValues(
                start = contentPadding.calculateStartPadding(layoutDirection),
                top = if (showTimeText) contentPadding.calculateTopPadding() else 8.dp,
                end = contentPadding.calculateEndPadding(layoutDirection),
                bottom = rowSpacing,
            )
        } else if (centerLastRowHeight != null || !showTimeText && !tightCardPadding) {
            val endSpace = centerLastRowHeight?.let { (screenMetrics.heightDp.dp - it) / 2 } ?: 0.dp
            PaddingValues(
                start = contentPadding.calculateStartPadding(layoutDirection),
                top = if (showTimeText) contentPadding.calculateTopPadding() else 8.dp,
                end = contentPadding.calculateEndPadding(layoutDirection),
                bottom = maxOf(contentPadding.calculateBottomPadding(), endSpace),
            )
        } else if (tightCardPadding) {
            // 悬浮页（右翼菜单）底部必须留出 16dp 安全距：最后一行贴到 viewport 底边时
            // boundsInRoot.bottom 正好等于内容底（384px 屏上 190dp），圆屏弧会把它切掉。
            PaddingValues(start = 8.dp, top = 4.dp, end = 8.dp, bottom = 16.dp)
        } else if (centerFirstItem) {
            val centeredTopDp = SettingsFirstItemCenter.sectionsTopPaddingDp(
                screenHeightDp = screenMetrics.heightDp,
                firstSectionHeightDp = SettingsLayout.RowMinHeight.value,
            ).dp
            PaddingValues(
                start = contentPadding.calculateStartPadding(layoutDirection),
                top = maxOf(contentPadding.calculateTopPadding(), centeredTopDp),
                end = contentPadding.calculateEndPadding(layoutDirection),
                bottom = contentPadding.calculateBottomPadding(),
            )
        } else {
            val topSafe = if (showTimeText) maxOf(contentPadding.calculateTopPadding(), 34.dp)
            else contentPadding.calculateTopPadding()
            PaddingValues(
                start = contentPadding.calculateStartPadding(layoutDirection),
                top = topSafe,
                end = contentPadding.calculateEndPadding(layoutDirection),
                bottom = contentPadding.calculateBottomPadding(),
            )
        }
        val listCrownWeight = rememberListCrownWeight()
        val entries = key(state) {
            val startAtTop = remember { !state.canScrollBackward }
            val count = if (startAtTop && effective.enterMs > 0) effective.enterMaxIndex else 0
            val clocks = List(count) { rememberEnterState(it, effective) }
            remember(clocks) { clocks }
        }
        CompositionLocalProvider(
            LocalRowEntries provides entries,
            LocalCrownWeight provides listCrownWeight,
        ) {
            TransformingLazyColumn(
                state = state,
                contentPadding = effectivePadding,
                modifier = if (rotaryTarget) Modifier.silkyRotary(state) else Modifier,
                userScrollEnabled = userScrollEnabled,
                verticalArrangement = Arrangement.spacedBy(
                    rowSpacing,
                    if (centered) Alignment.CenterVertically else Alignment.Top,
                ),
            ) {
                content(effective)
            }
        }
        }
        if (showTimeText) {
            if (screenMetrics.isRound) {
                TopClockBar(modifier = Modifier.fillMaxSize())
            } else {
                FlatTopClock(showMask = true, modifier = Modifier.align(Alignment.TopCenter))
            }
        }
    }
}

/**
 * 底部月牙返回键（官方 `EdgeButton`）。
 *
 * `ScreenScaffold` 只在列表**还能往上滚**时才把它画出来 —— 这正是"会出来一个类似月牙的
 * 返回键"该有的行为：静止在顶部时不占地方、不遮内容，滚开了才出现。
 * 形状由官方 `EdgeButtonShape` 算（贴住圆屏下缘的那一弯），不需要自定义 shape。
 *
 * 配色：吃 `EdgeButton` 的官方无参默认（实心 primary + onPrimary 字形）。
 *
 * 曾经按"导航不是主操作"的理由换成 outlined 档（透明容器 + 1dp 描边）。2026-12-12 真机反馈
 * 「返回键变成细线了」—— 192dp 圆屏上那圈 1dp 描边只剩一弯细弧，跟右侧滚动指示器分不清，
 * 「这里能点」的语义没了。导航与主操作的区别由位置（贴圆下缘的月牙）和字形「‹」承担，
 * 不需要也不该靠收掉容器；`EdgeButton` 本身也没有 outlined 变体，硬套等于自造档位。
 *
 * 早先试过自绘一条常驻胶囊，真机上会永久压住列表最后一行，弃用。
 */
@Composable
fun SettingsEdgeBackButton(onBack: () -> Unit, size: EdgeButtonSize = EdgeButtonSize.Small) {
    val label = stringResource(R.string.settings_detail_back)
    EdgeButton(
        // 返回回调已经统一提供触感，避免短时间两次振动。
        onClick = onBack,
        buttonSize = size,
        colors = ButtonDefaults.buttonColors(),
        modifier = Modifier.semantics { contentDescription = label },
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_arrow_back_24),
            contentDescription = null,
            tint = LocalContentColor.current,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * 一行的装饰：错峰入场 + 边缘淡出 + 等比收边。
 *
 * 收边只做一次（[CircleFit] 缩 `graphicsLayer` 的比例），淡出只改 alpha ——
 * 这条分工在 `SilkyScroll.kt` 的注释里写死了：再乘一次缩放就是双重压缩，行会被压扁。
 *
 * @param index 行序号，决定入场错峰的延迟
 * @param fit 是否交给 [CircleFit] 用 `graphicsLayer` 收边。
 *   参与容器变形的行必须传 `false`，改用 [settingsChordWidth] 的**布局宽度**收边 ——
 *   否则共享元素读到的是没缩过的边界，动画起点会先跳一下。
 */
@Composable
fun SettingsRowFrame(
    index: Int,
    motion: SilkyMotion,
    fit: Boolean = true,
    playEnter: Boolean = true,
    connected: Boolean = false,
    onScaleSampled: ((scale: Float, normDist: Float) -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    if (fit) {
        CircleFit(
            modifier = Modifier.fillMaxWidth(),
            minScale = motion.edgeScaleMin,
            onScaleSampled = onScaleSampled,
            connected = connected,
            rowMotion = motion,
            entry = rememberRowEntry(index, motion, playEnter),
            content = content,
        )
    } else {
        Box(Modifier.fillMaxWidth().silkyRow(index, motion, playEnter)) { content() }
    }
}

/**
 * 导航行：标题在左、取值在右（240dp）或标题下压一行（192dp）。
 *
 * 高度只给 [SettingsLayout.RowMinHeight] 下限。取值列**按内容取宽、最多占一半**，
 * 剩下的整段宽度归标题。
 *
 * 字号/行高/是否两列全部来自 [SettingsType]（按屏幕可用宽度取档，见 [rememberSettingsType]）：
 * 192dp 的标题列只有 ~86dp，`记忆与提示词` 用 `bodyLarge` 必被 ellipsis 压成 `记忆与提…`；
 * 换成 13.5sp + 允许两行 + 取值下移一行之后，标题能完整换行显示，不再靠省略号掩盖。
 *
 * 刻意**不再**在组合阶段读「行中心 Y」去缩放字号（旧的 [SettingsMorphText] 联动）：
 * 那是每帧 `onGloballyPositioned` → 状态写入 → 重组 + 文本重排，真机上就是滚动时文字抖。
 * 圆屏收边已经由 [CircleFit] 的 `graphicsLayer` 统一缩整行，文字跟着行一起缩，比例一致。
 *
 * @param titleMaxLines 标题行数上限；null = 跟随 [SettingsType] 档位（窄屏 2 行 / 宽屏 1 行）。
 * @param titleStyle 标题基准字号；最终字号仍会被 [SettingsType] 覆盖成响应式档位。
 */
@Composable
fun SettingsNavRow(
    title: String,
    value: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    titleMaxLines: Int? = null,
    titleStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    edgeScaleMin: Float = SilkyMotions.M3e.edgeScaleMin,
    leading: (@Composable () -> Unit)? = null,
    subtitle: String? = null,
    valueColor: Color? = null,
    containerColor: Color? = null,
    trailing: (@Composable () -> Unit)? = null,
    /**
     * 行高下限覆盖：null = 用 [SettingsType] 档位与 [SettingsLayout.RowMinHeight] 的较大者（设置页本体）；
     * 传值 = 硬覆盖（192dp 悬浮抽屉把它压到 44dp，否则一屏塞不下标题+hero+两颗条目）。
     */
    minHeightOverride: androidx.compose.ui.unit.Dp? = null,
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(percent = 50),
    stackValue: Boolean = false,
) {
    val type = rememberSettingsType()
    val valueBelow = type.stackedValue || stackValue || (value.length > 6 && LocalDensity.current.fontScale >= 1.15f)
    val resolvedContainer = containerColor ?: MaterialTheme.colorScheme.surfaceContainer
    val resolvedTitleStyle = titleStyle.copy(
        fontSize = type.title,
        lineHeight = type.titleLineHeight,
    )
    val resolvedMaxLines = titleMaxLines ?: if (stackValue) 2 else type.titleMaxLines
    Card(
        onClick = onClick,
        enabled = enabled,
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = resolvedContainer),
        contentPadding = SettingsLayout.RowContentPadding,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = minHeightOverride ?: maxOf(type.rowMinHeight, SettingsLayout.RowMinHeight)),
    ) {
        // Only side-by-side values need the available width. The settings
        // list and stacked rows can compose without a nested subcomposition.
        val row: @Composable (Dp) -> Unit = { valueMaxWidth ->
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.contentHeight(type, minHeightOverride)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (leading != null) {
                    leading()
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = resolvedTitleStyle,
                        maxLines = resolvedMaxLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = materialSecondaryText(type),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // 窄屏：取值下移到标题下面一整行，避免和标题抢同一行宽度
                    if (valueBelow && trailing == null && value.isNotEmpty()) {
                        Text(
                            text = value,
                            style = materialValueText(type),
                            color = valueColor ?: MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (trailing != null) {
                    trailing()
                } else if (!valueBelow && value.isNotEmpty()) {
                    Text(
                        text = value,
                        style = materialValueText(type),
                        color = valueColor ?: MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.widthIn(max = valueMaxWidth),
                    )
                }
            }
        }
        if (trailing == null && !valueBelow && value.isNotEmpty()) {
            BoxWithConstraints(Modifier.fillMaxWidth()) { row(maxWidth * 0.45f) }
        } else {
            row(Dp.Unspecified)
        }
    }
}

/** 次要文字样式（[SettingsType] 档位）。 */
@Composable
private fun materialSecondaryText(type: SettingsType): TextStyle =
    MaterialTheme.typography.bodySmall.copy(
        fontSize = type.secondary,
        lineHeight = type.secondaryLineHeight,
    )

/** 取值文字样式（[SettingsType] 档位，比标题低一档）。 */
@Composable
private fun materialValueText(type: SettingsType): TextStyle =
    MaterialTheme.typography.bodyMedium.copy(
        fontSize = type.secondary,
        lineHeight = type.secondaryLineHeight,
    )


/**
 * 开关行：官方 `SplitSwitchButton`（左标题右开关），下限高度与导航行相同。
 *
 * 官方组件自带"点标签也能切换"的语义（`onContainerClick`），所以不需要再包一层 Card。
 * 标题字号/行高来自 [SettingsType]（窄屏 13.5sp 允许两行），不再每帧按行位置缩放。
 */
@Composable
fun SettingsToggleRow(
    title: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    edgeScaleMin: Float = SilkyMotions.M3e.edgeScaleMin,
) {
    val context = LocalContext.current
    val type = rememberSettingsType()
    SplitSwitchButton(
        checked = checked,
        onCheckedChange = { next ->
            context.vibrateTick()
            onCheckedChange(next)
        },
        toggleContentDescription = title,
        onContainerClick = {
            context.vibrateTick()
            onCheckedChange(!checked)
        },
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = maxOf(type.rowMinHeight, SettingsLayout.RowMinHeight)),
        label = {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontSize = type.title,
                    lineHeight = type.titleLineHeight,
                ),
                maxLines = type.titleMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

/**
 * 选项行（详情页专用）：一整行只放一个候选值，选中项在右侧打勾。
 *
 * 为什么不用 [SettingsNavRow]：那种行是"标题半列 + 取值半列"，而候选项本身就是取值 ——
 * 半列会把 `deepseek-reasoner` 截成 `deepse…`，两个模型看起来一模一样（真机上出现过）。
 * 这里让文字占满整行，字号也降一档，长 ID 才有机会完整显示。
 */
@Composable
fun SettingsOptionRow(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    edgeScaleMin: Float = SilkyMotions.M3e.edgeScaleMin,
    leading: (@Composable () -> Unit)? = null,
    badge: String? = null,
) {
    val context = LocalContext.current
    val type = rememberSettingsType()
    val colors = CardDefaults.cardColors(
        containerColor = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
    )
    Card(
        onClick = {
            context.vibrateTick()
            onClick()
        },
        enabled = enabled,
        shape = if (selected) RoundedCornerShape(18.dp) else RoundedCornerShape(percent = 50),
        colors = colors,
        contentPadding = SettingsLayout.RowContentPadding,
        modifier = modifier
            .semantics { this.selected = selected }
            .fillMaxWidth()
            .heightIn(min = maxOf(type.rowMinHeight, SettingsLayout.RowMinHeight)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.contentHeight(type)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (leading != null) {
                leading()
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = type.title,
                    lineHeight = type.titleLineHeight,
                ),
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                maxLines = maxOf(2, type.titleMaxLines),
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (!badge.isNullOrBlank()) {
                Text(
                    text = badge,
                    style = materialSecondaryText(type),
                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            if (selected) {
                Box(
                    modifier = Modifier.size(20.dp).background(MaterialTheme.colorScheme.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_check_24),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

/**
 * 信息行（不可点）：与 [SettingsNavRow] 同一套胶囊几何，只把"可点"去掉。
 *
 * 抽屉里的"当前模型"这类只读块以前是 16dp 圆角小方块，和设置页的 50% 胶囊混在一页里 ——
 * 同一屏出现两种行形状就是 A4 记的那个"形状/明暗不统一"。
 */
@Composable
fun SettingsInfoRow(
    title: String,
    value: String = "",
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    containerColor: Color? = null,
    valueColor: Color? = null,
    /** 行高下限覆盖：null = 用档位与 [SettingsLayout.RowMinHeight] 较大者；传值 = 硬覆盖。 */
    minHeightOverride: androidx.compose.ui.unit.Dp? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val type = rememberSettingsType()
    val stacked = type.stackedValue || value.length > 10 || LocalDensity.current.fontScale >= 1.15f
    Card(
        shape = androidx.compose.foundation.shape.RoundedCornerShape(percent = 50),
        colors = CardDefaults.cardColors(
            containerColor = containerColor ?: MaterialTheme.colorScheme.surfaceContainer
        ),
        contentPadding = SettingsLayout.RowContentPadding,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = minHeightOverride ?: maxOf(type.rowMinHeight, SettingsLayout.RowMinHeight)),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val valueMaxWidth = maxWidth * 0.45f
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.contentHeight(type, minHeightOverride)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (leading != null) leading()
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = type.title,
                            lineHeight = type.titleLineHeight,
                        ),
                        maxLines = type.titleMaxLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = materialSecondaryText(type),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (stacked && trailing == null && value.isNotEmpty()) {
                        Text(value, style = materialValueText(type),
                            color = valueColor ?: MaterialTheme.colorScheme.primary,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (trailing != null) {
                    trailing()
                } else if (!stacked && value.isNotEmpty()) {
                    Text(
                        text = value,
                        style = materialValueText(type),
                        color = valueColor ?: MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.widthIn(max = valueMaxWidth),
                    )
                }
            }
        }
    }
}

/** 分区标题：一行小字，不占一张卡的位置，也不手绘任何徽标。 */@Composable
fun SettingsGroupLabel(
    title: String,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.CenterStart,
) {
    val type = rememberSettingsType()
    Box(
        modifier = modifier.fillMaxWidth().padding(horizontal = SettingsLayout.RowPadding),
        contentAlignment = alignment,
    ) {
        Text(
            text = title,
            style = materialSecondaryText(type),
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
