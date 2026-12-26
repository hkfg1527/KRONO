package com.example.myapplication.presentation.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.settings.motionSpec
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.example.myapplication.R
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.presentation.ApprovalTone
import com.example.myapplication.presentation.ui.ApprovalAllowDotColor
import com.example.myapplication.presentation.ui.ApprovalBlockHeight
import com.example.myapplication.presentation.ui.ApprovalRejectDotColor
import com.example.myapplication.presentation.ui.ApprovalTextRes
import com.example.myapplication.presentation.ui.metrics.ScreenMetrics
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.ToolVisualMeta
import com.example.myapplication.presentation.ui.theme.Wear
import com.example.myapplication.presentation.ui.theme.WearTypography
import androidx.wear.compose.material3.MaterialTheme
import kotlin.math.sqrt
import kotlinx.coroutines.delay

/** 审批文案宽度上限：240dp 圆屏上 190dp，两侧各留 25dp，正文不会碰到圆周。 */
private val ApprovalTextWidth = ScreenMetrics.ApprovalTextWidthMaxDp.dp

/**
 * 内容带底边距屏幕底的总预留：底距 12 + 审批底栏块 64 + 间隙 12 = 88dp（见 [ApprovalBandMetrics]）。
 *
 * 旧实现只有一个 48dp 的"抬升"把文案整列居中，文案比文案带高时就直接画到滑轨上
 * （真机 docs/device/v10/71_approval2.png：最坏情况第二行整行压在粉色胶囊下面）。
 * 现在这一段由屏幕底部倒推得到：固定头从它里面再扣掉（头高见 [ApprovalBandMetrics.HEADER_HEIGHT_DP]），
 * 剩下的才是可滚动内容带，超出的内容只能在这一带里滚，不可能再压到滑轨。
 */
private val ApprovalContentBandReserve =
    ApprovalBandMetrics.contentBandReserveDp(ApprovalBlockHeight.value).dp

/**
 * 文案块间距：靠 10dp 间距分段，不用任何线框。
 *
 * 固定头与内容带之间也走这同一条间距，所以它同时是 [ApprovalBandMetrics.HEADER_HEIGHT_DP] 的最后一段。
 */
private val ApprovalTextBlockGap = ApprovalBandMetrics.BLOCK_GAP_DP.dp

/**
 * 内容带顶边的渐隐遮罩高度：12dp。
 *
 * 它不是装饰。内容带钉底后，顶边一定把最上面那一行从中间切开
 * （真机 docs/device/v10/99f_approval.png：「调用 run_shell」只剩下半截），
 * 一行字被横切一半会被读成渲染故障。顶上这一条 [Wear.Palette.Bg] 不透明 → 透明的渐隐
 * 把被切开的半行压回背景里，于是「上面还有内容」被读成设计意图。
 *
 * 它不参与分带：不改变 [ApprovalBandMetrics] 的任何高度常量与守恒式，只画在内容带自己的绘制里。
 */
internal val ApprovalTopMaskHeight = 12.dp

/**
 * 顶边遮罩的不透明度：入参就是 ScrollState.value 的滚动量（px），滚动量 > 0 时 1，否则 0。
 *
 * 判据是滚动状态而不是常量：滚动量 0 表示上方已经没有内容（包括四块都放得下、整段根本不可滚），
 * 这时画遮罩只会平白压暗第一行。钉底是即时的 —— 弹出那一帧滚动量就已经是 maxValue，
 * 所以遮罩和滚动同帧到位，不会出现"先露半行、再淡入遮罩"的抖动，也就不需要入场动画。
 */
internal fun approvalTopMaskAlphaFor(scrollValue: Int): Float =
    if (scrollValue > 0) 1f else 0f

/**
 * 命令行槽位的底边渐隐高度：8dp（槽位 32dp 的 1/4）。
 *
 * 槽位只有两行高，比两行长的命令（40 字符以上）在槽位里是**可滚的**：不滚到底就会在槽位底边
 * 横切掉一行字 —— 那和"顶边切开半行"是同一类毛病，会被读成渲染故障。这一条渐隐只在
 * 「下面还有没看到的内容」时出现（见 [approvalCommandOverflowMaskAlpha]），把这半行压回背景，
 * 读成"还能往下滚"。
 */
internal val ApprovalCommandOverflowMaskHeight = 8.dp

/**
 * 命令行溢出渐隐的不透明度：内容比槽位高、且还没滚到底时为 1，否则 0。
 *
 * 放得下（maxValue = 0）时整条不画 —— 否则会在最后一行下面平白压一层暗色，把"没有更多内容"
 * 谎报成"还有"。
 */
internal fun approvalCommandOverflowMaskAlpha(maxScrollValue: Int, scrollValue: Int): Float =
    if (maxScrollValue > 0 && scrollValue < maxScrollValue) 1f else 0f

/** 审批态只做极轻压暗（0.22）：点阵必须仍然看得见，也没有任何整屏绿/红蒙色层。 */
private const val ApprovalScrimAlpha = 0.22f

/** 文字底下径向暗晕：中心 0.82 的 Bg，150dp 处已经透明，于是没有边界也没有轮廓。 */
private const val ApprovalHaloCenterAlpha = 0.82f
private val ApprovalHaloRadius = 150.dp

/** 文案入场：每块从 +20dp 浮上来并淡入，依次错开 28ms，与底栏滑轨同拍到位。 */
private val ApprovalTextFloatDistance = 20.dp
private const val ApprovalTextStaggerMs = 28L

/** 危险条：3 段 32×8dp，按等级点亮。条高与 [ApprovalBandMetrics.HEADER_BARS_DP] 同源。 */
private val ApprovalBarWidth = 32.dp
private val ApprovalBarHeight = ApprovalBandMetrics.HEADER_BARS_DP.dp

/** 放行塌缩：卡片缩到工具胶囊尺度、下移淡出，动画结束后才真正退出审批态。 */
private const val ApprovalCollapseScale = 0.18f
private val ApprovalCollapseDrop = 60.dp

/** AI 风险等级 -> 危险条点亮段数：中低风险 1 段、高风险 2 段、致命 3 段。 */
private fun riskBarsLit(level: RiskLevel): Int = when (level) {
    RiskLevel.LOW, RiskLevel.MEDIUM -> 1
    RiskLevel.HIGH -> 2
    RiskLevel.CRITICAL -> 3
}

/**
 * 审批浮层的纵向分带（不依赖 Compose 运行时，数值由 JVM 单测钉住）。
 *
 * 圆屏屏高 H 上自上而下是三段：
 * - 固定头 [0, HEADER_HEIGHT_DP)：等级标题 + 3 段危险条。它不在任何滚动容器里、也没有高度上限，
 *   所以"标题被滚动裁掉"与滚动位置无关，结构上不可能发生；
 * - 内容带 [HEADER_HEIGHT_DP, H − Reserve)：调用 / 命令 / 最坏情况，放不下就滚动并钉到底；
 * - 底栏带 [H − Reserve + Gap, H)：滑轨与「记住并放行」由 BottomInteractiveBlock 独占，
 *   它们的 y 区间只由屏高与块高决定，与本对象里的头高无关。
 * 内容带与滑轨之间隔着 [CONTENT_TO_TRACK_GAP_DP]，所以"文字被滑轨压住"在结构上不可能发生。
 *
 * 守恒：HEADER_HEIGHT_DP + contentBandHeightDp(H, Block) + 12 + 64 + 12 = H。
 * 头高是从内容带里扣掉的，不是叠在内容上 —— 头变高时内容带相应变矮，头只吃文字，不吃底栏。
 *
 * [BAR_BOTTOM_INSET_DP] 与 ChatScreen 的 private BottomBarBottomInset 取同一数值；
 * 审批块高不写死，由调用点传入 [ApprovalBlockHeight]（= BottomBarReserve 76 − Space.Md 12）。
 */
internal object ApprovalBandMetrics {
    /** 底栏底距（真源：[ScreenMetrics.ApprovalBarBottomInsetDp]）。 */
    const val BAR_BOTTOM_INSET_DP = ScreenMetrics.ApprovalBarBottomInsetDp

    /**
     * 内容带与滑轨带之间的硬间隙，也是内容带底边到审批块顶边的距离。
     *
     * 底栏块顶边同时就是滑轨 44dp 触控热区的顶边，32dp 的粉色胶囊在热区里上下各缩 6dp，
     * 所以文字最后一个可绘制像素到胶囊的真实间距是 12 + 6 = 18dp。
     */
    const val CONTENT_TO_TRACK_GAP_DP = ScreenMetrics.ApprovalContentToTrackGapDp

    /**
     * 固定头顶部的圆屏安全留白 8dp（= [Wear.Space.Sm]）。
     *
     * 固定头从屏高 0dp 开始，而 233dp 圆屏在 y<12dp 处的弦长比标题还窄：
     * y=5dp 处弦长只有 68dp、y=13dp 处 107dp，而「高风险操作」18sp 五个字宽 90dp。
     * 不留这 8dp，标题顶到 y≈5dp，两个字的上半截会被圆周直接切掉 —— 和"被滚动裁掉"是同一类毛病。
     */
    const val HEADER_TOP_PAD_DP = ScreenMetrics.ApprovalHeaderTopPadDp

    /** 固定头里标题那一行的高：titleMedium 18/24sp 的行高，即 24dp（WearMaterialTheme 的显式覆写）。 */
    const val HEADER_TITLE_LINE_DP = ScreenMetrics.ApprovalHeaderTitleLineDp

    /** 标题与危险条之间的一段：[Wear.Space.Sm] 8dp。 */
    const val HEADER_TITLE_TO_BARS_DP = ScreenMetrics.ApprovalHeaderTitleToBarsDp

    /** 危险条本身的高：3 段 32×8dp 里的 8dp。 */
    const val HEADER_BARS_DP = ScreenMetrics.ApprovalBarsDp

    /** 文案块间距 10dp：块二/三/四之间用它，固定头到内容带也用同一条。 */
    const val BLOCK_GAP_DP = ScreenMetrics.ApprovalBlockGapDp

    /**
     * 固定头总高 = 圆屏留白 8 + 标题行 24 + 标题到条 8 + 条 8 + 到内容带的间距 10 = 58dp。
     *
     * 除了那 8dp 圆屏留白，没有一 dp 余量：233dp 真表上内容带只剩 87dp，三块正文约 113dp，
     * 多留一 dp 就多一 dp 要上滑。标题行按 titleMedium 的 24dp 算，不另设字号；
     * 字号档放大时布局取标题的内在行高会自然变高（见 ApprovalFloatingLayer 的固定头），
     * 内容带用 weight(1f) 相应变矮，守恒关系照样成立。
     */
    const val HEADER_HEIGHT_DP =
        HEADER_TOP_PAD_DP + HEADER_TITLE_LINE_DP + HEADER_TITLE_TO_BARS_DP +
            HEADER_BARS_DP + BLOCK_GAP_DP

    /** 内容带底边距屏幕底的总预留 = 底距 + 审批块高 + 间隙；固定头不在其中，它从内容带里扣。 */
    fun contentBandReserveDp(blockHeightDp: Float): Float =
        BAR_BOTTOM_INSET_DP + blockHeightDp + CONTENT_TO_TRACK_GAP_DP

    /** 可滚动内容带的可用高度 = 屏高 − 预留 − 固定头；屏高不够时夹到 0，绝不返回负数去撑爆布局。 */
    fun contentBandHeightDp(screenHeightDp: Float, blockHeightDp: Float): Float =
        (screenHeightDp - contentBandReserveDp(blockHeightDp) - HEADER_HEIGHT_DP).coerceAtLeast(0f)

    /** 整叠高度：固定头 + 内容带 + 间隙 + 审批块 + 底距，恒等于屏高（守恒式本身，供单测断言）。 */
    fun stackHeightDp(screenHeightDp: Float, blockHeightDp: Float): Float =
        HEADER_HEIGHT_DP + contentBandHeightDp(screenHeightDp, blockHeightDp) +
            contentBandReserveDp(blockHeightDp)

    /**
     * 矩形元素最远角点到圆屏圆心的距离：半宽 [halfWidthDp] + 纵向偏移 [dyFromCenterDp]。
     * 圆屏半径 116.5dp（466px @2.0 密度），超过它的角点会被圆周切掉。
     */
    fun farthestCornerRadiusDp(halfWidthDp: Float, dyFromCenterDp: Float): Float =
        sqrt(halfWidthDp * halfWidthDp + dyFromCenterDp * dyFromCenterDp)
}

/**
 * 审批浮层的纵向分带计划（纯函数 + 不可变数据，JVM 单测直接覆盖）。
 *
 * ## 为什么还要一层计划
 * [ScreenMetrics] 里的 58 / 88 / 46 是**屏幕无关的分带口径**，被 ScreenMetricsParityTest 逐位钉死，
 * 不能改。但 192dp 真表上这套口径只剩 46dp 内容带（192 − 88 − 58），而浮层要在这 46dp 里放下
 * 「调用 / 命令 / 最坏情况」三块：钉底展示时最下面那块完整、上面那块被切 —— 真机上「命令」那一块
 * 只剩 4px（≈2dp），主人等于在看不见要执行什么的情况下按允许。
 *
 * 所以修法落在**消费端**：紧凑档（[ScreenMetrics.isCompact]，192dp 真实圆屏）把固定头压到 42dp，
 * 并把命令行从滚动带里拿出来，放进一个固定可见高度的槽位。真源里的 58 / 88 一个都没改，守恒式照旧：
 * headerHeightDp + commandSlotHeightDp + contentBandHeightDp + reserveHeightDp == 屏高。
 *
 * ## 为什么紧凑档砍掉危险条
 * 192dp 圆屏在标题行（y≈11..32dp）处的弦长只有 89..128dp，而「高风险操作」18sp 本身就占 90dp：
 * 3 段危险条（横排 106dp）放不进这一行 —— 它现在是单独一行 8dp 加 8dp 间距，共 16dp。
 * 紧凑档把这份冗余让给命令行：等级仍由标题文案（低风险 / 需要确认 / 高风险操作）+ 标题强调色 +
 * 滑轨着色三处表达，信息没有丢。
 *
 * ## 为什么命令行最少两行
 * 审批正文是 bodySmall 12/16sp，一行 16dp。真实特权命令（例如 37 字符的
 * pm install -r /data/local/tmp/a.apk）在 192dp 屏的 153.6dp 文案宽里约 20 字符/行 ——
 * 一行只够读到动词和半个参数，判断不了该不该放行；两行（32dp）才够读完一条常见命令。
 * 4px ≈ 2dp 连半个字都放不下，正是要消掉的缺陷。
 */
internal data class ApprovalLayoutPlan(
    val headerHeightDp: Float,
    val showsRiskBars: Boolean,
    val commandSlotHeightDp: Float,
    val contentBandHeightDp: Float,
    val reserveHeightDp: Float,
) {

    /** 命令行的可见高度：有独立槽位就取槽位高；否则它躺在内容带里，最多占满内容带。 */
    val commandVisibleHeightDp: Float
        get() = if (commandSlotHeightDp > 0f) commandSlotHeightDp else contentBandHeightDp

    /** 整叠高度：恒等于屏高（守恒式本身，供单测断言）。 */
    val stackHeightDp: Float
        get() = headerHeightDp + commandSlotHeightDp + contentBandHeightDp + reserveHeightDp
}

/**
 * 审批浮层在紧凑档的压缩规则（纯函数；数值全部从 [ScreenMetrics] 与排版真源 [WearTypography] 取）。
 *
 * 只做两件事：把固定头的危险条那 16dp 让出来，把命令行升级成一个「永远可见」的槽位。
 * 宽档（210dp 及以上）一个数都不动 —— 那里的内容带 94dp 本来就容得下两行命令。
 */
internal object ApprovalCompactLayout {

    /** 命令行最少可见行数：2 行（理由见 [ApprovalLayoutPlan] 的 KDoc）。 */
    const val CommandMinLines = 2

    /** 审批正文行高：bodySmall 12/16sp 的 16dp，直接取排版真源，不另写一份数字。 */
    val BodyLineHeightDp: Float get() = WearTypography.bodySmall.lineHeight.value

    /** 命令行槽位高 = 两行 = 32dp。 */
    val CommandSlotHeightDp: Float get() = BodyLineHeightDp * CommandMinLines

    /** 紧凑档固定头 = 圆屏留白 8 + 标题行 24 + 到内容带的间距 10 = 42dp（没有危险条那一段）。 */
    const val CompactHeaderHeightDp =
        ApprovalBandMetrics.HEADER_TOP_PAD_DP + ApprovalBandMetrics.HEADER_TITLE_LINE_DP +
            ApprovalBandMetrics.BLOCK_GAP_DP

    /**
     * 分带计划：固定头 + 命令行槽位 + 内容带 + 底边总预留 = 屏高。
     *
     * @param hasCommand 本次审批是否带命令原文；没有命令时紧凑档不给槽位，让出来的高度回内容带。
     */
    fun plan(metrics: ScreenMetrics, hasCommand: Boolean): ApprovalLayoutPlan {
        val compact = metrics.isCompact
        // 紧凑档：固定头去掉危险条那 16dp；命令行升级成独立槽位（本次审批带命令原文时才有）
        val headerDp = if (compact) CompactHeaderHeightDp else metrics.approvalHeaderHeightDp
        val commandSlotDp = if (compact && hasCommand) CommandSlotHeightDp else 0f
        val reserveDp = metrics.approvalContentBandReserveDp
        return ApprovalLayoutPlan(
            headerHeightDp = headerDp,
            showsRiskBars = !compact,
            commandSlotHeightDp = commandSlotDp,
            // 内容带 = 屏高 − 底边总预留 − 固定头 − 命令行槽位；屏高不够时夹到 0
            contentBandHeightDp = (metrics.safeHeightDp - reserveDp - headerDp - commandSlotDp)
                .coerceAtLeast(0f),
            reserveHeightDp = reserveDp,
        )
    }
}

/**
 * 审批文案的行内排版：12sp [Wear.Palette.TextMuted] 标签做引子，正文接在同一段落里。
 * 竖排标签每块要多占一行（四块合计 64dp），而文案带只有 145dp（233dp 真表），
 * 行内引子把这行高度让给正文，四块信息一条不少。
 */
private fun approvalParagraph(
    label: String,
    body: String,
    bodyStyle: TextStyle,
    labelStyle: TextStyle
): AnnotatedString =
    buildAnnotatedString {
        withStyle(SpanStyle(fontSize = labelStyle.fontSize, color = Wear.Palette.TextMuted)) {
            append(label)
            append("  ")
        }
        withStyle(
            SpanStyle(
                fontSize = bodyStyle.fontSize,
                color = bodyStyle.color,
                fontWeight = bodyStyle.fontWeight
            )
        ) {
            append(body)
        }
    }

/**
 * 审批浮层：故意不带任何框 —— 没有 Surface 底、没有 1dp 描边、没有圆角、没有内边距盒，
 * 文字直接浮在屏幕中央。文案正下方铺一层 [ApprovalHaloRadius] 的径向暗晕
 * （中心 [ApprovalHaloCenterAlpha] 的 Bg → 半径处透明），暗晕没有边界也没有轮廓，
 * 于是文字是从背景里浮出来的，而不是被框住；暗晕之外的点阵依旧清晰可见。
 * 内容自上而下：等级标题 + 3 段危险条 / 调用 / 改动 / 最坏情况（空文案整块不占位），
 * 每块从 +48dp 浮上来并错开 60ms 启动；放行时整层按 [collapse] 塌缩成工具胶囊尺度。
 *
 * 纵向分带：固定头（等级标题 + 危险条）、（紧凑档才有的）命令行槽位、可滚动内容带、
 * 底栏带（滑轨与「记住并放行」归 BottomInteractiveBlock）。固定头、命令行槽位与内容带是**兄弟节点**，
 * 头和槽位都不在滚动子树里，所以标题与命令原文永远完整可见，与滚动位置无关；
 * 只有内容带会滚，滚动位置钉在底部（最坏情况始终可见），
 * 滚动容器同时把内容夹在内容带内，于是任何文字都不可能再画到滑轨上。
 * 钉底必然在内容带顶边切开最上面那一行，所以顶边压一条 12dp 的 Bg 渐隐（见 [ApprovalTopMaskHeight]），
 * 只在滚动量 > 0 时出现：被切开的半行淡回背景，读成"上面还有内容"而不是渲染故障。
 *
 * 192dp 紧凑档的分带由 [ApprovalCompactLayout] 决定：固定头去掉危险条那 16dp，命令行升级成
 * 32dp 的常驻槽位（两行正文）。宽档（210dp 及以上）一个数都不动，仍是 58 + 46 的原口径。
 */
@Composable
internal fun ApprovalFloatingLayer(
    visible: Boolean,
    toolName: String,
    risk: RiskAssessment?,
    collapse: Float,
    modifier: Modifier = Modifier
) {
    // 动画开关：关闭后压暗层与文案浮起都直接落到终值，不给"审批流光"留任何进行中的时间线
    val animationsEnabled = LocalAnimationsEnabled.current

    // 只压暗 0.22：点阵保持可见，绿/红一律交给点阵自身的颜色插值，不再有整屏蒙色层
    val scrimAlpha by animateFloatAsState(
        targetValue = if (visible) ApprovalScrimAlpha else 0f,
        animationSpec = motionSpec(animationsEnabled, Wear.Motion.quick()),
        label = "approvalScrimAlpha"
    )

    var latchedToolName by remember { mutableStateOf(toolName) }
    var latchedRisk by remember { mutableStateOf(risk) }
    if (visible && (toolName.isNotEmpty() || risk != null)) {
        latchedToolName = toolName
        latchedRisk = risk
    }
    val activeToolName = if (visible) toolName else latchedToolName
    val activeRisk = if (visible) risk else latchedRisk

    val level = activeRisk?.aiRiskLevel ?: RiskLevel.MEDIUM
    val accent = ApprovalTone.accentOf(level)
    val toolMeta = ToolVisualMeta.resolve(activeToolName)
    val toolDisplayName = toolMeta.displayNameRes?.let { stringResource(it) } ?: toolMeta.toolName
    val whatItDoes = activeRisk?.whatItDoes.orEmpty()
    val worstCase = activeRisk?.worstCase.orEmpty()
    val commandText = activeRisk?.commandText.orEmpty()
    // 屏幕度量只取一次：文案宽与分带计划必须来自同一份实测值（两个 rememberScreenMetrics 也行，但没必要）
    val screenMetrics = rememberScreenMetrics()
    // 分带计划：宽档 = 原来的 58/88/46；紧凑档 = 压缩固定头 + 命令行独立槽位（见 ApprovalCompactLayout）
    val layoutPlan = remember(screenMetrics, commandText.isNotBlank()) {
        ApprovalCompactLayout.plan(screenMetrics, hasCommand = commandText.isNotBlank())
    }
    // 12sp 字号 + 说明档行高：190dp 宽下正文一行 14dp，四块文案的总高交给文案带滚动兜底
    val bodyStyle = Wear.TextBody.copy(
        fontSize = Wear.TextCaption.fontSize,
        lineHeight = Wear.TextCaption.lineHeight
    )
    val commandStyle = Wear.TextMono.copy(
        color = Wear.Palette.TextPrimary,
        textAlign = TextAlign.Center
    )
    val centeredBody = bodyStyle.copy(textAlign = TextAlign.Center)
    val worstCaseStyle = bodyStyle.copy(color = Wear.Palette.Danger)
    val centeredWorstCase = worstCaseStyle.copy(textAlign = TextAlign.Center)
    val commandInSlot = layoutPlan.commandSlotHeightDp > 0f && commandText.isNotBlank()

    // 整层不透明度：与压暗层同一条曲线，常驻组合（= 提前预合成）靠它显隐。
    val layerAlpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = motionSpec(animationsEnabled, Wear.Motion.quick()),
        label = "approvalLayerAlpha"
    )
    val semanticsPresent = visible || layerAlpha > 0.01f

    val contentScroll = rememberScrollState()
    LaunchedEffect(contentScroll.maxValue, commandInSlot) {
        contentScroll.scrollTo(if (commandInSlot) 0 else contentScroll.maxValue)
    }

    ApprovalModalHost(
        visible = visible,
        modifier = modifier
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = layerAlpha }
                // 透明度只影响绘制。彻底隐去后移除语义和下方两个滚动节点；退场淡出中保留当前锁存语义。
                .then(if (semanticsPresent) Modifier else Modifier.clearAndSetSemantics { })
        ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                // 放行塌缩：压暗层与文案一起淡出
                .graphicsLayer { alpha = 1f - collapse }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Wear.Palette.Bg.copy(alpha = scrimAlpha))
            )
            // 径向暗晕铺满全屏层：位于底部预留区裁切之外，150dp 处归零透明，不在 104dp 处切出水平硬边。
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithCache {
                        val halo = Brush.radialGradient(
                            0.0f to Wear.Palette.Bg.copy(alpha = 0.86f),
                            0.62f to Wear.Palette.Bg.copy(alpha = 0.72f),
                            0.86f to accent.copy(alpha = 0.08f),
                            1.0f to Color.Transparent,
                            center = Offset(size.width / 2f, size.height * 0.42f),
                            radius = ApprovalHaloRadius.toPx()
                        )
                        onDrawBehind { drawRect(brush = halo) }
                    }
            )
            // 分带容器：底边钉在滑轨上方 [ApprovalBandMetrics.CONTENT_TO_TRACK_GAP_DP]。
            // 里面只有两条兄弟带：固定头 + 可滚动内容带；头高从内容带里扣（见 ApprovalBandMetrics 的守恒式）。
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = ApprovalContentBandReserve),
                contentAlignment = Alignment.Center
            ) {
                // 文案宽：屏宽 × 0.80，夹在 [148, 190] —— 全部由唯一真源算（ApprovalTextWidth 是同值上限）
                val safeApprovalWidth = screenMetrics.approvalTextWidthDp
                    .coerceAtMost(ApprovalTextWidth.value).dp
                // 分带列：撑满文案带，但自己**不滚动** —— 滚动只发生在下面的内容带里。
                Column(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(safeApprovalWidth)
                        // 塌缩只作用于文案：缩到工具胶囊尺度并下移，动画走完才退出审批态
                        .graphicsLayer {
                            scaleX = 1f - (1f - ApprovalCollapseScale) * collapse
                            scaleY = 1f - (1f - ApprovalCollapseScale) * collapse
                            translationY = ApprovalCollapseDrop.toPx() * collapse
                        },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // 固定头：等级标题 + 3 段危险条（标题定调，危险条按等级点亮几段）。
                    // 它是滚动容器的**兄弟节点**，不在任何可滚动子树里，也没有高度上限：
                    // "标题被滚动裁掉"因此在结构上不可能发生，与滚动位置、内容多少都无关。
                    FloatingApprovalText(slot = 0, visible = visible) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    top = if (layoutPlan.showsRiskBars) ApprovalBandMetrics.HEADER_TOP_PAD_DP.dp else 4.dp,
                                    bottom = if (layoutPlan.showsRiskBars) ApprovalTextBlockGap else 2.dp
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(
                                if (layoutPlan.showsRiskBars) Wear.Space.Sm else 1.dp
                            )
                        ) {
                            val unlitBarColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f)
                            val legendTextStyle = WearTypography.bodyExtraSmall.copy(color = Wear.Palette.TextSecondary)
                            if (layoutPlan.showsRiskBars) {
                                BasicText(
                                    text = stringResource(ApprovalTextRes.headlineResOf(level)),
                                    style = Wear.TextTitle.copy(color = accent),
                                    maxLines = 1
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    repeat(3) { index ->
                                        Box(
                                            modifier = Modifier
                                                .size(ApprovalBarWidth, ApprovalBarHeight)
                                                .clip(RoundedCornerShape(Wear.Space.Xs))
                                                .background(
                                                    if (index < riskBarsLit(level)) accent
                                                    else unlitBarColor
                                                )
                                        )
                                    }
                                }
                                ApprovalLegendDotPair(textStyle = legendTextStyle)
                            } else {
                                // 紧凑档（192dp）：标题与 3 段微晶风险刻度同行，绿/红图例紧贴其下，头高 <= 39dp 保住内容带可读高度
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    BasicText(
                                        text = stringResource(ApprovalTextRes.headlineResOf(level)),
                                        style = Wear.TextTitle.copy(color = accent),
                                        maxLines = 1
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                        repeat(3) { index ->
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp, 3.dp)
                                                    .clip(RoundedCornerShape(Wear.Radius.Pill))
                                                    .background(
                                                        if (index < riskBarsLit(level)) accent
                                                        else unlitBarColor
                                                    )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 命令行槽位（紧凑档 + 本次审批带命令原文时才在）：固定可见高度 = 两行正文（32dp）。
                    // 它是**独立于滚动带**的一块，钉底滚动再也切不到它 —— 真机上那条只剩 4px 的命令行
                    // 从此永远读得到。比槽位长的命令在槽位内可滚（底边 8dp 渐隐提示"下面还有"）。
                    if (layoutPlan.commandSlotHeightDp > 0f) {
                        val commandScroll = rememberScrollState()
                        FloatingApprovalText(
                            slot = 1,
                            visible = visible,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(layoutPlan.commandSlotHeightDp.dp)
                                .padding(bottom = 2.dp)
                                .drawWithCache {
                                    val maskHeightPx = ApprovalCommandOverflowMaskHeight.toPx()
                                    val mask = Brush.verticalGradient(
                                        colors = listOf(
                                            Wear.Palette.Bg.copy(alpha = 0f),
                                            Wear.Palette.Bg
                                        ),
                                        startY = size.height - maskHeightPx,
                                        endY = size.height
                                    )
                                    onDrawWithContent {
                                        drawContent()
                                        val maskAlpha = approvalCommandOverflowMaskAlpha(
                                            maxScrollValue = commandScroll.maxValue,
                                            scrollValue = commandScroll.value
                                        )
                                        if (maskAlpha > 0f) {
                                            drawRect(
                                                brush = mask,
                                                topLeft = Offset(0f, size.height - maskHeightPx),
                                                size = Size(size.width, maskHeightPx),
                                                alpha = maskAlpha
                                            )
                                        }
                                    }
                                }
                        ) {
                            BasicText(
                                text = approvalParagraph(
                                    stringResource(R.string.wearchat_approval_label_command),
                                    commandText,
                                    commandStyle,
                                    Wear.TextCaption
                                ),
                                style = commandStyle,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(if (visible) Modifier.verticalScroll(commandScroll) else Modifier)
                            )
                        }
                    }

                    // 内容带：固定头（与命令行槽位）之外剩下的全部高度都归它（weight(1f)），超出的内容滚在这里。
                    // 滚动位置钉在底部：「最坏情况」紧贴滑轨上方那 12dp 间隙、无需手势。
                    // 命令原文在紧凑档已挪到槽位里常驻可见（宽档仍在这里，往上滑才完整）。
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            // 顶边渐隐遮罩（高见 [ApprovalTopMaskHeight]）：先 drawContent() 再覆盖，
                            // 画在**这一带自己的坐标系**里 —— 必须排在 verticalScroll 之前，否则画刷会跟着内容滚走。
                            // 只落在这 12dp 高的矩形里：盖不到固定头（兄弟节点，在带子上方），也够不到滑轨（带子底边还差 12dp）。
                            // 刷子交给 drawWithCache：只在尺寸变化时重建，滚动时复用同一个 Brush；
                            // 滚动量读在绘制相位里，所以滚动只让这一次 draw 失效，不会重组合也不会重布局。
                            // 没有新增任何布局节点：这是同一个 Column 上的一条 draw modifier。
                            .drawWithCache {
                                val maskHeightPx = ApprovalTopMaskHeight.toPx()
                                val mask = Brush.verticalGradient(
                                    0.0f to Wear.Palette.Bg,
                                    0.45f to Wear.Palette.Bg.copy(alpha = 0.35f),
                                    1.0f to Wear.Palette.Bg.copy(alpha = 0f),
                                    startY = 0f,
                                    endY = maskHeightPx
                                )
                                onDrawWithContent {
                                    drawContent()
                                    val maskAlpha = approvalTopMaskAlphaFor(contentScroll.value)
                                    if (maskAlpha > 0f) {
                                        drawRect(
                                            brush = mask,
                                            size = Size(size.width, maskHeightPx),
                                            alpha = maskAlpha
                                        )
                                    }
                                }
                            }
                            // 禁用滚动仍会命中顶层节点，挡住下面的聊天列表。隐藏时根本不挂触摸节点。
                            .then(if (visible) Modifier.verticalScroll(contentScroll) else Modifier),
                        verticalArrangement = Arrangement.spacedBy(ApprovalTextBlockGap),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        if (commandInSlot) {
                            // 紧凑档有独立命令槽时：最坏情况优先置顶（scroll=0，不被顶缘遮罩压暗），
                            // 改动说明、调用工具与绿红语义图例紧随其后，保证全部审批信息均完整可滚可读。
                            FloatingApprovalText(slot = 1, visible = visible) {
                                ApprovalLegendDotPair(
                                    textStyle = WearTypography.bodyExtraSmall.copy(color = Wear.Palette.TextSecondary),
                                )
                            }
                            if (worstCase.isNotBlank()) {
                                FloatingApprovalText(slot = 2, visible = visible) {
                                    BasicText(
                                        text = approvalParagraph(
                                            stringResource(R.string.wearchat_approval_label_worst_case),
                                            worstCase,
                                            centeredWorstCase,
                                            Wear.TextCaption
                                        ),
                                        style = centeredWorstCase
                                    )
                                }
                            }
                            if (whatItDoes.isNotBlank()) {
                                FloatingApprovalText(slot = 3, visible = visible) {
                                    BasicText(
                                        text = approvalParagraph(
                                            stringResource(R.string.wearchat_approval_label_change),
                                            whatItDoes,
                                            centeredBody,
                                            Wear.TextCaption
                                        ),
                                        style = centeredBody
                                    )
                                }
                            }
                            FloatingApprovalText(slot = 4, visible = visible) {
                                BasicText(
                                    text = approvalParagraph(
                                        stringResource(R.string.wearchat_approval_label_call),
                                        toolDisplayName,
                                        centeredBody,
                                        Wear.TextCaption
                                    ),
                                    style = centeredBody
                                )
                            }
                        } else {
                            FloatingApprovalText(slot = 1, visible = visible) {
                                BasicText(
                                    text = approvalParagraph(
                                        stringResource(R.string.wearchat_approval_label_call),
                                        toolDisplayName,
                                        centeredBody,
                                        Wear.TextCaption
                                    ),
                                    style = centeredBody
                                )
                            }
                            if (commandText.isNotBlank()) {
                                FloatingApprovalText(slot = 2, visible = visible) {
                                    BasicText(
                                        text = approvalParagraph(
                                            stringResource(R.string.wearchat_approval_label_command),
                                            commandText,
                                            commandStyle,
                                            Wear.TextCaption
                                        ),
                                        style = commandStyle
                                    )
                                }
                            }
                            if (whatItDoes.isNotBlank()) {
                                FloatingApprovalText(slot = 3, visible = visible) {
                                    BasicText(
                                        text = approvalParagraph(
                                            stringResource(R.string.wearchat_approval_label_change),
                                            whatItDoes,
                                            centeredBody,
                                            Wear.TextCaption
                                        ),
                                        style = centeredBody
                                    )
                                }
                            }
                            if (worstCase.isNotBlank()) {
                                FloatingApprovalText(slot = 4, visible = visible) {
                                    BasicText(
                                        text = approvalParagraph(
                                            stringResource(R.string.wearchat_approval_label_worst_case),
                                            worstCase,
                                            centeredWorstCase,
                                            Wear.TextCaption
                                        ),
                                        style = centeredWorstCase
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }
}

/**
 * 审批头部绿/红圆点语义图例：始终配文字标签（放行 / 点击拒绝），不单靠颜色传递含义。
 */
@Composable
private fun ApprovalLegendDotPair(
    textStyle: TextStyle,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.testTag("approval-legend-row"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(ApprovalAllowDotColor)
                    .testTag("approval-legend-dot-allow")
            )
            BasicText(
                text = stringResource(R.string.ui_approval_allow),
                style = textStyle,
                maxLines = 1
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(ApprovalRejectDotColor)
                    .testTag("approval-legend-dot-reject")
            )
            BasicText(
                text = stringResource(R.string.ui_approval_reject_tap),
                style = textStyle,
                maxLines = 1
            )
        }
    }
}

/**
 * 审批浮层模态宿主：可见时提供顶层 `.zIndex(20f)` 与全屏兄弟指针拦截遮罩（隐藏态零拦截）。
 */
@Composable
internal fun ApprovalModalHost(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .then(if (visible) Modifier.zIndex(20f) else Modifier)
    ) {
        if (visible) {
            ModalPointerBlockerScrim()
        }
        content()
    }
}

/**
 * 一块审批文案的入场：同一个 [Animatable] 同时驱动 translationY（+48dp → 0）与 alpha（0 → 1），
 * 走 [Wear.Motion.micro]；第 [slot] 块再延后 slot×60ms 启动，于是文字依次从底下浮上来排到上面。
 * 浮层常驻组合后，入场必须由 [visible] 重新起跑，否则这套错峰只在页面首帧隐身着跑一次。
 */
@Composable
private fun FloatingApprovalText(
    slot: Int,
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val animationsEnabled = LocalAnimationsEnabled.current
    val enter = remember { Animatable(0f) }
    LaunchedEffect(enter, animationsEnabled, visible) {
        // 浮层现在常驻组合（见 ApprovalFloatingLayer 的预合成说明），入场动画必须靠 visible 重新起跑，
        // 否则四块文案只在页面首帧隐身着跑完一次，真审批弹出时是"啪"地直接出现。
        if (!visible) return@LaunchedEffect
        // 关闭动画时既不排队也不弹簧：四块文案一次性、无位移地出现
        if (!animationsEnabled) {
            enter.snapTo(1f)
            return@LaunchedEffect
        }
        enter.snapTo(0f)
        delay(ApprovalTextStaggerMs * slot)
        enter.animateTo(1f, Wear.Motion.micro())
    }
    Box(
        modifier = modifier.graphicsLayer {
            alpha = enter.value
            translationY = ApprovalTextFloatDistance.toPx() * (1f - enter.value)
        }
    ) {
        content()
    }
}
