package com.example.myapplication.presentation.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.settings.motionSpec
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import com.example.myapplication.presentation.ApprovalCollapseDurationMs
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp as lerpDp
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.channels.Channel
import androidx.annotation.StringRes
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.R
import com.example.myapplication.presentation.ui.chat.MetaballFieldMath
import com.example.myapplication.presentation.ui.metrics.ScreenMetrics
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.chat.WingMotionGate
import com.example.myapplication.presentation.ui.chat.MetaballLayer
import com.example.myapplication.presentation.ui.chat.MetaballLiquidTone
import com.example.myapplication.presentation.ui.chat.WingContainerTransformMath
import com.example.myapplication.presentation.ui.chat.WingLiquidMotion
import com.example.myapplication.presentation.ui.theme.Wear
import com.example.myapplication.presentation.ui.theme.accentRailOf
import androidx.wear.compose.material3.MaterialTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 底部多功能胶囊交互模式
 */
enum class BottomBlockMode {
    IDLE,               // 闲置单体主按键 (手势滑动可临时呼出副键)
    RECORDING,          // 录音中：按键微放大回弹
    THINKING_STOP,      // 正在思考：拉长为小巧胶囊显示“停止”
    ACTION_ALLOW        // 审批拦截：拉长为滑块横条，向左滑动放行
}

/** 审批扁胶囊的视觉高度：44dp 主键收成 32dp 的扁横条，可点热区仍取 [ApprovalTrackTouchHeight]。 */
internal val ApprovalCapsuleHeight = ScreenMetrics.ApprovalCapsuleHeightDp.dp

/** 审批滑轨的触控热区高度：视觉只有 [ApprovalCapsuleHeight]，热区保持 44dp 令牌不缩水。 */
internal val ApprovalTrackTouchHeight = ScreenMetrics.ApprovalTrackTouchHeightDp.dp

/** 扁胶囊内拇指与胶囊边缘的留白：32dp 胶囊留 3dp 边距，拇指直径 26dp。 */
private val ApprovalThumbInset = 3.dp

/** 收起态贴边弧条的视觉尺寸：总长 48dp、厚 6dp；圆头由描边自带（半径 = 半厚）。 */
internal val CollapsedStripWidth = ScreenMetrics.CollapsedStripLengthDp.dp
internal val CollapsedStripHeight = ScreenMetrics.CollapsedStripThicknessDp.dp

/**
 * 非审批态底栏块高度：常驻 58dp（主键 52dp + 上下余量）。
 *
 * 提成常量是因为镜头也要用它 —— 按钮"占住屏幕底部多高"是镜头判断可读区的输入，
 * 两侧各写一个 58.dp 就会出现"按钮改了、镜头还在按旧高度对齐"。
 */
internal val IdleBlockHeight = ScreenMetrics.BottomBarBlockHeightDp.dp

/**
 * 纵向基线全部搬到 [BottomBarBaseline]（唯一真源）。
 *
 * 这里曾经有两个常数：OrbRestSag = 6dp（静息下沉）与 CollapsedStripDrop = 32dp（收起再沉）。
 * 它们本身没错，错在**被三个节点各消费一次**：命中热区一份、视觉 Box（热区的子节点）再叠一份、
 * 液桥画布自己算一份 —— 收起态于是变成 145 + 2×32 = 209dp = 418px，整条落在 192dp 屏外。
 * 现在只剩一个函数、一个消费点，常数也只留在 [BottomBarBaseline] 里。
 */

/**
 * 熔球画布高度：底栏 58dp 上下各出血 10dp。
 * 旧实现画布 == 容器高度，液态桥上下隆起会被裁平，只剩一条贴边的细缝。
 */
internal val MetaballCanvasHeight = ScreenMetrics.BottomBarBlockHeightDp.dp + ScreenMetrics.MetaballCanvasBleedDp.dp * 2

/**
 * 底栏主球与两翼的视觉尺寸度量（与触控热区解耦，纯函数可单测）。
 * 保持触控命中框与 [WingContainerTransformMath.WingCenterOffsetXDp] 不变，
 * 收紧视觉直径以确保展开后球翼间拥有清晰可见的净空隙。
 */
internal object BottomBarVisualMetrics {
    val OrbVisualDiameter: Dp = ScreenMetrics.OrbVisualDiameterDp.dp
    val WingVisualDiameter: Dp = ScreenMetrics.WingVisualDiameterDp.dp

    val orbVisualRadiusDp: Float get() = OrbVisualDiameter.value / 2f
    val wingVisualRadiusDp: Float get() = WingVisualDiameter.value / 2f

    fun visualGapDp(wingCenterOffsetDp: Dp = WingContainerTransformMath.WingCenterOffsetXDp): Float =
        wingCenterOffsetDp.value - orbVisualRadiusDp - wingVisualRadiusDp
}

/**
 * 审批态底栏高度：轨道贴顶、[Wear.Size.BottomBarReserve] 再收 [Wear.Space.Md]。
 * 480px/2.0 密度下屏高 240dp、圆心 120dp，底栏顶边落在 240−12−64=164dp，
 * 32dp 胶囊居中于 44dp 热区后占 170dp..202dp，弦长 2√(120²−82²)≈175dp；
 * 于是正文底边最高可到 164dp，磨砂审批卡片（中心 96dp）拿到 26dp..166dp 的 y 区间。
 */
internal val ApprovalBlockHeight = ScreenMetrics.ApprovalBlockHeightDp.dp

/**
 * 「记住并放行」条带高度：正好吃掉审批块里滑轨热区之下那段空档（64 − 44 = 20dp）。
 *
 * 不新增高度、不向上借位：审批文案底边与滑轨热区都不动，184dp 宽的圆屏上也不需要第二列按钮。
 */
internal val ApprovalRememberBandHeight = ScreenMetrics.ApprovalBlockHeightDp.dp - ScreenMetrics.ApprovalTrackTouchHeightDp.dp

/**
 * 在列表和底栏的共同父级辨认左右滑动。整行透明底板若挂 pointerInput，即使未消费
 * 手势也已经挡住下层列表的命中。只在主键外缘起手且横向锁定后才消费指针。
 */
internal fun Modifier.observeBottomWingSwipe(
    enabled: Boolean,
    swipes: MutableSharedFlow<Unit>,
): Modifier {
    if (!enabled) return this
    return pointerInput(swipes) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val bottom = size.height - WingContainerTransformMath.BottomInsetDp.toPx()
            if (down.position.y !in (bottom - IdleBlockHeight.toPx())..bottom ||
                abs(down.position.x - size.width / 2f) <= Wear.Size.Orb.toPx() / 2f
            ) return@awaitEachGesture

            var isHorizontalDrag = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    if (isHorizontalDrag && !change.isConsumed) swipes.tryEmit(Unit)
                    break
                }
                if (!isHorizontalDrag) {
                    val dx = abs(change.position.x - down.position.x)
                    val dy = abs(change.position.y - down.position.y)
                    if (change.isConsumed || (dy >= viewConfiguration.touchSlop && dy >= dx)) break
                    if (dx > 18.dp.toPx() && dx > dy * 1.35f) isHorizontalDrag = true
                }
                if (isHorizontalDrag) change.consume()
            }
        }
    }
}

/**
 * 单体形态演变底栏控制器 (左右滑动弹性弹射两翼 · 点击弹性收回 · 绝无 Emoji)
 */
@Composable
fun BottomInteractiveBlock(
    mode: BottomBlockMode,
    modifier: Modifier = Modifier,
    cooldownSeconds: Int = 0,               // 严格确认模式下的风险锁定倒计时
    riskExplanation: String = "",           // 最坏后果说明：审批改为滑块形态后不再单独成行，保留参数以兼容调用方
    onVoiceStartRecord: () -> Unit,
    onVoiceStopAndTrigger: () -> Unit,
    onLeftKeyboardClick: () -> Unit,
    onRightActionClick: () -> Unit,
    onStopClick: () -> Unit,
    onAllow: () -> Unit,
    onReject: () -> Unit,
    onSwipeUpSettings: () -> Unit,           // 阻尼跟手上滑进设置
    isApprovalCollapsing: Boolean = false,  // 放行塌缩中：底栏与中央浮层同步缩小退场
    onApprovalProgress: (Float) -> Unit = {}, // 审批滑块当前进度（0 拒绝红 → 1 放行绿），退出审批时回调 0f
    approvalTone: Color = Wear.Palette.Danger, // 审批强调色：随 AI 风险等级变化（调用方传入等级色）
    // 放行阈值：来自设置项 approval_allow_threshold，滑到多少算放行由它决定
    approvalAllowThreshold: Float = ApprovalSliderLogic.ALLOW_THRESHOLD,
    // 记住并放行：只有风险声明"可记住"（非破坏性 + 有命令原文）时才出现，见 ApprovalRememberPolicy
    rememberable: Boolean = false,
    onRememberAndAllow: () -> Unit = {},
    // 收展进度 1=完整按钮 0=收起。由 ChatScreen 统一持有，保证"按钮缩小"与"弧条成形"是同一条时间线，
    // 不会出现"下面突然冒出、上面自己收、两边各弹一下"的割裂感。
    // 参数是**绘制期读取器**（lambda），不是 Float：这条动画的每一帧只许失效绘制/布局，
    // 不许在组合期被读出来 —— 组合期读一次（旧实现直接把 .value 传进来）就等于整块每帧重组。
    // "是否收起"仍由它派生（collapseFraction < 0.5），但只在 derivedStateOf 里折叠成阈值布尔量，
    // **不再另收一个 collapsed 布尔** —— 两个来源在内容底部附近会互相打架，是两翼弹道被反复重启的输入端。
    collapseProgress: () -> Float = { 1f },
    // 让位状态机的不透明度（常亮 1.0 / 滚动即变淡 0.55）。和 collapseProgress 一样是
    // **绘制期读取器**，组合期绝不读成 Float；只改整簇不透明度，布局 / 热区 / 点击位置一个像素都不动。
    presenceAlpha: () -> Float = { 1f },
    // 底栏形态已切到收起：两翼必须先融合回主球，整簇才允许收成贴边弧条
    collapseRequested: Boolean = false,
    // 来自聊天页共同父级的主键外侧横滑。
    outerWingSwipes: SharedFlow<Unit>,
    // 小白条轻触、主键按下或两翼横滑时恢复亮度。
    onUserExpand: () -> Unit = {},
    // 两翼是否仍在场（展开或飞行中）：调用方据此把"收成小条"推迟到融合完成
    onWingsBusyChange: (Boolean) -> Unit = {},
    // 主键按下/抬起：只上报布尔状态的变化（不逐帧回调），用于让点阵跟手被顶开
    onOrbPressChange: (Boolean) -> Unit = {},
    // 左翼正由 TextInputDialog 形变代管时隐去静态左翼，避免双影叠加
    suppressLeftWing: Boolean = false,
    // 右翼正由 SessionDrawer 形变代管时同样隐去：抽屉从右翼矩形起形变，
    // 自己画了一份"右翼残影"，真翼不隐身就是两份图标同框。
    suppressRightWing: Boolean = false,
    approvalRequestId: String? = null,
) {
    val scope = rememberCoroutineScope()
    // 动画开关：关掉后所有形变/弹射/滑块回弹都走 snap，直接落到目标值，不残留中间态
    val animationsEnabled = LocalAnimationsEnabled.current
    val isApproval = mode == BottomBlockMode.ACTION_ALLOW
    val isBusy = mode in listOf(BottomBlockMode.RECORDING, BottomBlockMode.THINKING_STOP, BottomBlockMode.ACTION_ALLOW)

    // 组合期只允许读"是否已经算收起"这个阈值布尔量（derivedStateOf 只在翻转时通知）：
    // 连续进度本身不进组合 —— 它在下面全部于 graphicsLayer / drawBehind / measure 的 lambda 里读。
    val isCollapsedNow by remember(collapseProgress) {
        derivedStateOf { BottomBarBaseline.isCollapsed(collapseProgress()) }
    }

    // 分裂展开状态与两翼弹性动量。
    // 展开状态必须 rememberSaveable：draft.isOpen 期间 ChatScreen 卸载本块（`if (!state.draft.isOpen)`），
    // 对话框关闭重挂载时由可保存状态还原"翼是否展开"—— 从翼打开键盘再关掉，翼必须还在原位。
    var isSplitExpanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(outerWingSwipes, mode, isCollapsedNow, collapseRequested) {
        if (mode != BottomBlockMode.IDLE || isCollapsedNow || collapseRequested) return@LaunchedEffect
        outerWingSwipes.collect {
            onUserExpand()
            isSplitExpanded = !isSplitExpanded
        }
    }
    // 两翼各持一条进度（0..1，允许弹性过冲），左右**同规格同起跑**：一次形变只有一个节拍，
    // 不再有"左先右后"的错峰（用户否掉了这种观感）。位移吃 expressive 空间档
    // （Wear.Motion.expressiveSpatial，M0 javap：0.75/350）—— 位移不是 scale，允许过冲；
    // scale/alpha 分量在绘制处被 clamp 回 0..1，过冲只留在位移上（分流规则，WearTokens.kt:104）。
    // 初始值跟着还原后的展开状态走：重挂载首帧翼就位，不播入场动画、不闪一帧空位。
    val wingLeftProgress = remember { Animatable(if (isSplitExpanded) 1f else 0f) }
    val wingRightProgress = remember { Animatable(if (isSplitExpanded) 1f else 0f) }
    // 断桥卫星小珠进度（0=刚在断点冒出，1=飞回撞入主球）：展开过阈值时触发回吸
    val leftBeadProgress = remember { Animatable(if (isSplitExpanded) 1f else 0f) }
    val rightBeadProgress = remember { Animatable(if (isSplitExpanded) 1f else 0f) }
    var prevExpandedForBead by remember { mutableStateOf(isSplitExpanded) }
    var wingsMotionJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(isSplitExpanded, animationsEnabled) {
        val transitioningToClose = !isSplitExpanded && prevExpandedForBead
        prevExpandedForBead = isSplitExpanded
        if (!isSplitExpanded) {
            if (!transitioningToClose || !animationsEnabled) {
                leftBeadProgress.snapTo(0f)
                rightBeadProgress.snapTo(0f)
                return@LaunchedEffect
            }
            // 反向合拢：延长液桥与回流时间直到两翼完全归零、没有任何连接为止
            // 卫星珠同属断开过程：阻尼 1.0，不过冲
            val beadSpring = WingLiquidMotion.progressSpring()
            launch {
                snapshotFlow { wingLeftProgress.value }
                    .filter { it <= MetaballFieldMath.REVERSE_MERGE_ENTER_PROGRESS }
                    .first()
                val animJob = launch {
                    leftBeadProgress.snapTo(0f)
                    leftBeadProgress.animateTo(targetValue = 1f, animationSpec = beadSpring)
                }
                snapshotFlow { wingLeftProgress.value }
                    .filter { it <= 0.005f }
                    .first()
                animJob.join()
                leftBeadProgress.snapTo(0f)
            }
            launch {
                snapshotFlow { wingRightProgress.value }
                    .filter { it <= MetaballFieldMath.REVERSE_MERGE_ENTER_PROGRESS }
                    .first()
                val animJob = launch {
                    rightBeadProgress.snapTo(0f)
                    rightBeadProgress.animateTo(targetValue = 1f, animationSpec = beadSpring)
                }
                snapshotFlow { wingRightProgress.value }
                    .filter { it <= 0.005f }
                    .first()
                animJob.join()
                rightBeadProgress.snapTo(0f)
            }
            return@LaunchedEffect
        }
        // 展开时液滴位置直接由翼位移计算，不另起弹簧。
    }

    // 唯一输入是 isSplitExpanded：手势、收起判定只写这个状态，动画永远跟随状态。
    // 旧实现有五个调用点各自 cancel + 重启弹道 —— 起始值贴在目标上时只有尾段被重演，
    // 这就是真机"两翼展开尾帧重复几次"。状态是布尔量后，同值不会重入，重复起飞被结构性消灭。
    // 翼面色调通道：0 = 液态白，1 = 落定深面。颜色只走 effects 弹簧（阻尼 1.0），与位移解耦。
    val wingTone = remember { Animatable(if (isSplitExpanded) 1f else 0f) }
    // 仅装饰离散的两颗翼盘。反向展开时继续走完余下的收缩，不重播、不改变液桥进度。
    val retractPhase = remember { Animatable(1f) }
    // 正在跑的那条弹道的目标（null = 空闲）与序号：闸门据此判断"同向重复"，序号保证只有最新一条能清场。
    var wingsMotionTarget by remember { mutableStateOf<Float?>(null) }
    var wingsMotionToken by remember { mutableIntStateOf(0) }

    // 两翼是否仍在场（展开或飞行中）：整簇要等它们融合回主球，才允许收成贴边弧条。
    val wingsBusy by remember {
        derivedStateOf {
            isSplitExpanded ||
                wingLeftProgress.value > WingMotionGate.ProgressEpsilon ||
                wingRightProgress.value > WingMotionGate.ProgressEpsilon
        }
    }
    LaunchedEffect(wingsBusy) { onWingsBusyChange(wingsBusy) }
    DisposableEffect(Unit) { onDispose { onWingsBusyChange(false) } }

    LaunchedEffect(isSplitExpanded) {
        val expanding = isSplitExpanded
        val target = if (expanding) 1f else 0f
        // 反向请求立刻改道：进度阻尼 1.0 且初速被夹取，重启本身单调，不会再"重演尾帧"。
        wingsMotionJob?.cancel()
        val toneSettled = abs(wingTone.value - WingLiquidMotion.toneGoal(target, expanding)) <=
            WingMotionGate.ProgressEpsilon
        val allowed = WingMotionGate.shouldLaunch(
            nextTarget = target,
            inFlightTarget = wingsMotionTarget,
            leftProgress = wingLeftProgress.value,
            rightProgress = wingRightProgress.value,
            toneSettled = toneSettled,
        )
        if (!allowed) return@LaunchedEffect
        val spring = WingLiquidMotion.progressSpring()
        val progressSpec = motionSpec(animationsEnabled, spring)
        val toneSpec = motionSpec(animationsEnabled, WingLiquidMotion.toneSpec())
        if (!expanding && animationsEnabled && wingTone.value >= 1f - WingMotionGate.ProgressEpsilon &&
            min(wingLeftProgress.value, wingRightProgress.value) >= 1f - WingMotionGate.ProgressEpsilon &&
            !retractPhase.isRunning
        ) {
            scope.launch {
                retractPhase.snapTo(0f)
                retractPhase.animateTo(1f, toneSpec)
            }
        }
        val token = wingsMotionToken + 1
        wingsMotionToken = token
        wingsMotionTarget = target
        wingsMotionJob = scope.launch {
            try {
                if (expanding) {
                    // 展开：翼盘滑出去全程液态白，离开主球之后才把色调交给落定深面（连续渐变）。
                    coroutineScope {
                        val leftV0 = safeVelocity(wingLeftProgress, 1f, spring.stiffness)
                        val rightV0 = safeVelocity(wingRightProgress, 1f, spring.stiffness)
                        launch { wingLeftProgress.animateTo(1f, progressSpec, initialVelocity = leftV0) }
                        launch { wingRightProgress.animateTo(1f, progressSpec, initialVelocity = rightV0) }
                        launch {
                            snapshotFlow { min(wingLeftProgress.value, wingRightProgress.value) }
                                .filter { WingLiquidMotion.toneGoal(it, expanding = true) >= 1f }
                                .first()
                            wingTone.animateTo(WingLiquidMotion.toneGoal(1f, expanding = true), toneSpec)
                        }
                    }
                } else {
                    // 收回：先把色调拉回液态白（effects，不过冲），基本归白后立刻融合回主球（阻尼 1.0，不过冲）。
                    // 不等色调弹簧的尾巴走完：否则翼面已经白了还要干等一百多毫秒才动，收尾会"卡一下"。
                    coroutineScope {
                        launch { wingTone.animateTo(WingLiquidMotion.toneGoal(1f, expanding = false), toneSpec) }
                        launch {
                            snapshotFlow { wingTone.value }
                                .filter { it <= WingLiquidMotion.RetractMergeTone }
                                .first()
                            val leftV0 = safeVelocity(wingLeftProgress, 0f, spring.stiffness)
                            val rightV0 = safeVelocity(wingRightProgress, 0f, spring.stiffness)
                            launch { wingLeftProgress.animateTo(0f, progressSpec, initialVelocity = leftV0) }
                            launch { wingRightProgress.animateTo(0f, progressSpec, initialVelocity = rightV0) }
                        }
                    }
                }
            } finally {
                // 只清掉自己这条弹道的记录：被反向请求 cancel 时不能把新目标抹掉
                if (wingsMotionToken == token) wingsMotionTarget = null
            }
        }
    }

    // 主键按压缩放：录音时微放大做呼吸，按下时收 0.94 给出"按进去了"的即时反馈
    var isOrbPressed by remember { mutableStateOf(false) }

    // 按下/抬起只是一个布尔量的两次翻转，用 key 变化触发一次性外发：
    // 不订阅每一帧的手势事件，也就不存在"每帧回调"这种浪费
    LaunchedEffect(isOrbPressed) { onOrbPressChange(isOrbPressed) }

    val orbScaleAnim = animateFloatAsState(
        targetValue = when {
            // 按下反馈只在"翼都收在主球里"时给出：翼在场上时轻触主键的含义是"收回两翼"，
            // 那颗 0.94 会把收回途中的主球压小再弹回来 —— 真机上就是"白球突然缩一下然后变大"。
            // wingsBusy 是阈值派生的（不是每帧），收起末段归零后按下反馈照常可用。
            isOrbPressed && !isSplitExpanded && !wingsBusy -> OrbEdgeHighlight.PressedScale
            mode == BottomBlockMode.RECORDING -> 1.08f
            else -> 1.0f
        },
        // 这条动画改的是 scale：分流规则要求它走 DimensionalScale（damping 1.0 必不过冲 +
        // expressive 效果档刚度 500，M0 javap），决策表 = M3eMotionRouting。
        // 原来的 0.62 阻尼会过冲一下（按下时鼓过头再回弹），在 52dp 的键上能看出来 —— 早已按要求改掉。
        animationSpec = motionSpec(
            animationsEnabled,
            M3eMotionRouting.springFor(M3eMotionRole.DimensionalScale)
        ),
        label = "orbRecordScale"
    )

    val density = LocalDensity.current
    // 屏幕尺寸只从这里来（唯一真源）。px 只在圆弦计算里用，dp↔px 仍由 LocalDensity 换算。
    val screenMetrics = rememberScreenMetrics()
    val screenHeightDp = screenMetrics.heightDp
    val screenWidthPx = with(density) { screenMetrics.widthDp.dp.toPx() }
    val screenHeightPx = with(density) { screenMetrics.heightDp.dp.toPx() }
    // 栏心（屏幕坐标，dp）：底距 18 + 栏高 58 都收在 ScreenMetrics 里
    val blockCenterYDp = BottomBarBaseline.blockCenterYDp(screenMetrics)
    var blockTopPx by remember { mutableFloatStateOf(0f) }
    var blockSizePx by remember { mutableStateOf(IntSize.Zero) }

    // 审批滑块是整行唯一控件，宽度直接取满该 y 处的圆弦长：行顶贴齐底栏顶边，圆心取屏幕正中，
    // R = min(w,h)/2，弦长一半 = sqrt(R² - farEdge²)，于是滑块四角到圆心必然 ≤ R。
    // 480px/2.0 密度下弦长约 185dp。
    val approvalCapsuleWidth = remember(blockTopPx, screenWidthPx, screenHeightPx, density) {
        val radiusPx = min(screenWidthPx, screenHeightPx) / 2f
        val centerY = screenHeightPx / 2f
        val rowHeightPx = with(density) { Wear.Size.Touch.toPx() }
        if (blockTopPx <= 0f || radiusPx <= 0f) {
            Wear.Size.Orb
        } else {
            val farEdge = max(abs(blockTopPx - centerY), abs(blockTopPx + rowHeightPx - centerY))
            if (farEdge >= radiusPx) {
                Wear.Size.Orb
            } else {
                val halfChord = sqrt(radiusPx * radiusPx - farEdge * farEdge)
                with(density) { (2f * halfChord).toDp() }.coerceAtLeast(Wear.Size.Orb)
            }
        }
    }

    val approvalRememberWidth = remember(blockTopPx, screenWidthPx, screenHeightPx, density) {
        val radiusPx = min(screenWidthPx, screenHeightPx) / 2f
        val centerY = screenHeightPx / 2f
        val bottomY = blockTopPx + with(density) { ApprovalBlockHeight.toPx() }
        if (blockTopPx <= 0f || radiusPx <= 0f) {
            Wear.Size.Orb
        } else {
            val farEdge = abs(bottomY - centerY)
            if (farEdge >= radiusPx) {
                Wear.Size.Orb
            } else {
                val halfChord = sqrt(radiusPx * radiusPx - farEdge * farEdge)
                with(density) { (2f * halfChord).toDp() }.coerceAtLeast(Wear.Size.Orb)
            }
        }
    }

    val isThinkingStop = mode == BottomBlockMode.THINKING_STOP
    // 停止胶囊宽：只在待机 52dp 与停止 88dp 之间插值，绝不吃进审批宽 172dp 再回缩
    val stopWidth by animateDpAsState(
        targetValue = if (isThinkingStop) ScreenMetrics.ThinkingStopCapsuleWidthDp.dp else Wear.Size.Orb,
        animationSpec = motionSpec(animationsEnabled, Wear.Motion.micro()),
        label = "stopCapsuleWidth"
    )

    // 审批滑轨容器统一走连续形变（白球 ↔ 水平审批胶囊）与放行塌缩：
    // orbToApprovalAnim 驱动宽高/圆心/图标与滑轨内容交叉淡化，approvalRevealAnim 仅负责放行塌缩退场。
    val orbToApprovalAnim = remember { Animatable(if (isApproval && !isApprovalCollapsing) 1f else 0f) }
    val approvalRevealAnim = remember { Animatable(if (isApproval && !isApprovalCollapsing) 1f else 0f) }
    var wasApprovalCollapsing by remember { mutableStateOf(false) }

    // 拒绝退场形变回白球期间锁存上一轮审批参数，防止清空状态造成一帧变色或闪掉「记住并放行」。
    var latchedApprovalTone by remember { mutableStateOf(approvalTone) }
    var latchedCooldownSeconds by remember { mutableIntStateOf(cooldownSeconds) }
    var latchedAllowThreshold by remember { mutableFloatStateOf(approvalAllowThreshold) }
    var latchedRememberable by remember { mutableStateOf(rememberable) }
    var latchedApprovalRequestId by remember { mutableStateOf(approvalRequestId) }
    if (isApproval) {
        latchedApprovalTone = approvalTone
        latchedCooldownSeconds = cooldownSeconds
        latchedAllowThreshold = approvalAllowThreshold
        latchedRememberable = rememberable
        latchedApprovalRequestId = approvalRequestId
    }

    val showApprovalMorph by remember(isApproval, mode) {
        derivedStateOf {
            mode != BottomBlockMode.THINKING_STOP &&
                (isApproval || orbToApprovalAnim.isRunning || orbToApprovalAnim.value > 0.005f)
        }
    }

    LaunchedEffect(isApproval, isApprovalCollapsing, mode, animationsEnabled) {
        val morphSpring = spring<Float>(dampingRatio = 0.80f, stiffness = 420f)
        when {
            mode == BottomBlockMode.THINKING_STOP -> {
                wasApprovalCollapsing = false
                orbToApprovalAnim.snapTo(0f)
                approvalRevealAnim.snapTo(0f)
            }
            isApproval && isApprovalCollapsing -> {
                wasApprovalCollapsing = true
                approvalRevealAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = if (animationsEnabled) ApprovalCollapseDurationMs else 0)
                )
            }
            isApproval -> {
                wasApprovalCollapsing = false
                approvalRevealAnim.snapTo(1f)
                if (animationsEnabled) {
                    orbToApprovalAnim.animateTo(targetValue = 1f, animationSpec = morphSpring)
                } else {
                    orbToApprovalAnim.snapTo(1f)
                }
            }
            wasApprovalCollapsing -> {
                wasApprovalCollapsing = false
                approvalRevealAnim.snapTo(0f)
                orbToApprovalAnim.snapTo(0f)
            }
            else -> {
                approvalRevealAnim.snapTo(1f)
                if (animationsEnabled && orbToApprovalAnim.value > 0.005f) {
                    orbToApprovalAnim.animateTo(targetValue = 0f, animationSpec = morphSpring)
                } else {
                    orbToApprovalAnim.snapTo(0f)
                }
                approvalRevealAnim.snapTo(0f)
            }
        }
    }

    // 从停止/审批塌缩退回待机主键时的微缩入场（0.86 -> 1.0，damping 1.0 无过冲），拒绝反向形变完毕不再二次回弹
    var wasBusyMode by remember { mutableStateOf(isBusy) }
    val orbReturnScale = remember { Animatable(1f) }
    LaunchedEffect(isBusy, animationsEnabled) {
        if (!isBusy && wasBusyMode && animationsEnabled && orbToApprovalAnim.value <= 0.005f) {
            orbReturnScale.snapTo(0.86f)
            orbReturnScale.animateTo(1f, Wear.Motion.micro())
        } else if (!animationsEnabled || isBusy) {
            orbReturnScale.snapTo(1f)
        }
        wasBusyMode = isBusy
    }

    // 底栏高度：常驻 [IdleBlockHeight]；审批态取 [ApprovalBlockHeight]，让滑块落在圆心下方约 48dp 处
    val blockHeight by animateDpAsState(
        targetValue = if (isApproval) ApprovalBlockHeight else IdleBlockHeight,
        animationSpec = motionSpec(animationsEnabled, Wear.Motion.micro()),
        label = "bottomBlockHeight"
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(blockHeight)
            .onGloballyPositioned { coords ->
                blockTopPx = coords.positionInRoot().y
                blockSizePx = coords.size
            },
        contentAlignment = Alignment.Center
    ) {
        if (!showApprovalMorph && mode != BottomBlockMode.THINKING_STOP) {
            // ================= 纵向基线的唯一消费点 =================
            // 液桥层、两翼、主键同属"底栏簇"，整簇只在这里下沉一次：
            // 三个节点各自写一遍 translationY 就是真机上"314/302/290 三个位置 + 小条跑到 418px"的根因。
            // 位移值只来自 [BottomBarBaseline.offsetDp]，与 mode 无关 —— 形态切换不许动基线。
            // 收展进度是动画量：这里只放"读取器"，所有调用点都在绘制/布局阶段的 lambda 里。
            // collapseMorphFor = 线性形变系数（弧条形变/热区中心）；collapseFractionFor = 平方系数（主球尺寸/热区尺寸）。
            val collapseMorphFor: () -> Float = { collapseProgress().coerceIn(0f, 1f) }
            val collapseFractionFor: () -> Float = { BottomBarBaseline.collapseFractionOf(collapseProgress()) }
            val clusterOffsetDpFor: () -> Float = {
                BottomBarBaseline.offsetDp(collapseFractionFor())
            }
            // 一颗翼"在不在场"只由这一个入口决定（进度 + 抑制），shader 与实心翼读同一份，
            // 不再出现"液桥层按 0 画、实心翼按 1 画"的三处各写一遍。
            val leftWingProgressFor: () -> Float = {
                if (suppressLeftWing) 0f else wingLeftProgress.value
            }
            val rightWingProgressFor: () -> Float = {
                if (suppressRightWing) 0f else wingRightProgress.value
            }
            // 静息微放（唯一真源在 WingLiquidMotion）：绘制期读两翼进度，与液桥层读同一份。
            val idleRestBoostFor: () -> Float = {
                WingLiquidMotion.orbRestBoost(
                    wingOpenMax = max(leftWingProgressFor(), rightWingProgressFor()),
                    collapseFraction = collapseFractionFor(),
                )
            }
            val leftWingBeadFor: () -> Float = {
                when {
                    suppressLeftWing -> 1f
                    isSplitExpanded -> MetaballFieldMath.openingBeadProgress(leftWingProgressFor())
                    else -> leftBeadProgress.value
                }
            }
            val rightWingBeadFor: () -> Float = {
                when {
                    suppressRightWing -> 1f
                    isSplitExpanded -> MetaballFieldMath.openingBeadProgress(rightWingProgressFor())
                    else -> rightBeadProgress.value
                }
            }
            // 液态形变（唯一真源 MetaballFieldMath.orbDeformScale）：展开方向内收/外鼓，
            // 收回方向恒等。实心主球盘与液桥层读**同一个**倍率 —— 各算各的就会出现
            // "液桥层里的球小 5%、实心盘大 5%"的台阶，交接那一帧球突然一变大小。
            val orbDeformFor: () -> Float = {
                MetaballFieldMath.orbDeformScale(
                    leftProgress = leftWingProgressFor(),
                    rightProgress = rightWingProgressFor(),
                    leftBeadProgress = leftWingBeadFor(),
                    rightBeadProgress = rightWingBeadFor(),
                    collapsing = !isSplitExpanded,
                )
            }
            // 待机/录音主球视觉直径恒定锁在 48dp（OrbVisualDiameter），绝不跟随停止(88dp)/审批(172dp)宽度膨胀。
            val solidOrbDiameterScaleFor: () -> Float = { orbReturnScale.value }
            // 液桥层里那颗主球的半径倍率：把实心盘身上的**全部**缩放项乘回同一份，
            // 两端半径逐帧相等（收起进度让液桥层跟着弧条形变一起缩）。
            val orbRadiusScaleFor: () -> Float = {
                collapseFractionFor() * solidOrbDiameterScaleFor() * orbScaleAnim.value * idleRestBoostFor()
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationY = clusterOffsetDpFor().dp.toPx()
                        // 整簇变淡：绘制期读，动画每帧只失效绘制。只改不透明度 ——
                        // 纵向位移仍然只有上面这一处写者（BottomBarBaselineTest 的不变量）。
                        alpha = presenceAlpha()
                    },
                contentAlignment = Alignment.Center
            ) {
            // ================= 液态熔球层（画布比底栏高 20dp，上下隆起不再被 58dp 容器切掉） =================
            if (blockSizePx.width > 0 && blockSizePx.height > 0) {
                val orbRadiusPx =
                    with(density) { (BottomBarVisualMetrics.OrbVisualDiameter / 2).toPx() }
                val wingRadiusPx =
                    with(density) { (BottomBarVisualMetrics.WingVisualDiameter / 2).toPx() }
                val wingOffsetPx =
                    with(density) { WingContainerTransformMath.WingCenterOffsetXDp.toPx() }
                // 逐帧进度全部在绘制阶段读（MetaballLayer 内部求值）：组合期读一次 Animatable
                // 就等于整块每帧重组，这是主页 CPU 帧耗的主要来源之一。
                MetaballLayer(
                    orbBaseRadiusPx = orbRadiusPx,
                    // 与实心主球盘同一条倍率链（见 orbRadiusScaleFor）：只吃收起进度就会差 5%，
                    // 交接那一帧球突然变大 —— 真机 2026-12-12 的"回去时白球缩一下再变大"。
                    orbRadiusScale = orbRadiusScaleFor,
                    wingBaseRadiusPx = wingRadiusPx,
                    wingMaxOffsetPx = wingOffsetPx,
                    leftProgress = leftWingProgressFor,
                    rightProgress = rightWingProgressFor,
                    leftBeadProgress = leftWingBeadFor,
                    rightBeadProgress = rightWingBeadFor,
                    collapsing = {
                        !isSplitExpanded &&
                            (wingLeftProgress.value > 0.005f || wingRightProgress.value > 0.005f)
                    },
                    // 不再按 collapseFraction > 0.8 硬门控：那条门让液桥层在收起途中整层"啪"地消失一次。
                    // shader 自己会在两端落定后返回 inactive，多余的门只是多一个可见跳变。
                    animationsEnabled = animationsEnabled && !isBusy,
                    orbColor = Color.White,
                    wingColor = Color.White,
                    settledWingColor = Wear.Palette.SurfaceAlt,
                    wingTone = { wingTone.value },
                    // 画布不再自带 translationY：它和两翼、主键一起挂在上面的簇容器上，
                    // shader 以画布中心算主球心，簇容器平移即等同整簇平移，永远同心。
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(MetaballCanvasHeight),
                )
            }

            // ================= 左右副键：平移为主、轻微放大（0.86 → 1.0） =================
            // 实心翼是这一颗翼的**唯一绘制者**：shader 只画主球、液桥、液滴（翼盘区域在
            // MetaballLayer.kt 里被裁掉），所以这里的不透明度恒为 1，不再与 shader 交叉淡化 ——
            // "收回时两套翼同框"就是那条交叉淡化（collapse 期间被强制常亮）造成的。
            if (!isBusy) {
                // 可见性只认阈值翻转（derivedStateOf）：进度本身不进组合期读，避免每帧重组。
                // remember 必须按抑制位重新建：lambda 是组合期捕获的，不换 key 就永远拿着旧的抑制值。
                val leftWingShown by remember(suppressLeftWing) {
                    derivedStateOf { leftWingProgressFor() > 0.02f }
                }
                val rightWingShown by remember(suppressRightWing) {
                    derivedStateOf { rightWingProgressFor() > 0.02f }
                }
                val wingOffsetPx =
                    with(density) { WingContainerTransformMath.WingCenterOffsetXDp.toPx() }

                // 左副键：打开文字输入对话框。
                val leftInteractive by remember(suppressLeftWing) {
                    derivedStateOf { isSplitExpanded && leftWingProgressFor() >= 0.8f && wingTone.value >= 0.55f }
                }
                if (leftWingShown) {
                    // 纯图标副键：没有可见文字，无障碍名称只能由 contentDescription 提供
                    val leftWingDescription = stringResource(R.string.ui_bottom_open_keyboard)
                    Box(
                        // 外层只负责**位置与点击判定**：位移走 graphicsLayer，不触发重排
                        modifier = Modifier
                            .size(Wear.Size.Touch)
                            .graphicsLayer {
                                val p = leftWingProgressFor()
                                val pulse = WingLiquidMotion.retractPulse(p, retractPhase.value)
                                translationX = -wingOffsetPx * p - WingLiquidMotion.RetractOutsetDp.dp.toPx() * pulse
                                scaleX = 1f + WingLiquidMotion.RetractGrowth * pulse
                                scaleY = scaleX
                            }
                            .clickable(
                                enabled = leftInteractive,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.Button,
                                onClick = {
                                    // 缺陷 A：翼点击只打开键盘对话框，不折叠翼膀 ——
                                    // 对话框打开期间本块被卸载，关闭重挂载时翼保持展开回原位；
                                    // 主键点击的坍缩行为不动。
                                    onLeftKeyboardClick()
                                }
                            )
                            .semantics { contentDescription = leftWingDescription },
                        contentAlignment = Alignment.Center
                    ) {
                        // 内层只负责**视觉**：直径收紧到 WingVisualDiameter，命中区仍是外层 Touch。
                        WingSurface(progress = leftWingProgressFor, tone = { wingTone.value })
                        Box(
                            modifier = Modifier.graphicsLayer {
                                alpha = WingLiquidMotion.iconAlpha(leftWingProgressFor(), wingTone.value)
                            }
                        ) {
                            MinimalistKeyboardIcon(tint = Wear.Palette.TextSecondary)
                        }
                    }
                }

                // 右副键：固定打开会话抽屉 (横向手势已被系统占用，不再按偏好渲染三种图标)
                // 抽屉开场会从右翼矩形做容器形变（SessionDrawer 自己的"右翼残影"），
                // 期间真右翼必须让位：旧实现只传 suppressLeftWing，于是抽屉开场那几帧有两份右翼。
                val rightInteractive by remember(suppressRightWing) {
                    derivedStateOf { isSplitExpanded && rightWingProgressFor() >= 0.8f && wingTone.value >= 0.55f }
                }
                if (rightWingShown) {
                    val rightWingDescription = stringResource(R.string.ui_bottom_open_sessions)
                    Box(
                        modifier = Modifier
                            .size(Wear.Size.Touch)
                            .graphicsLayer {
                                val p = rightWingProgressFor()
                                val pulse = WingLiquidMotion.retractPulse(p, retractPhase.value)
                                translationX = wingOffsetPx * p + WingLiquidMotion.RetractOutsetDp.dp.toPx() * pulse
                                scaleX = 1f + WingLiquidMotion.RetractGrowth * pulse
                                scaleY = scaleX
                            }
                            .clickable(
                                enabled = rightInteractive,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.Button,
                                onClick = {
                                    // 与左翼同一条规矩：翼点击只做它的事（开抽屉），不折叠翼膀。
                                    onRightActionClick()
                                }
                            )
                            .semantics { contentDescription = rightWingDescription },
                        contentAlignment = Alignment.Center
                    ) {
                        WingSurface(progress = rightWingProgressFor, tone = { wingTone.value })
                        Box(
                            modifier = Modifier.graphicsLayer {
                                alpha = WingLiquidMotion.iconAlpha(rightWingProgressFor(), wingTone.value)
                            }
                        ) {
                            MinimalistLayersIcon(tint = Wear.Accent)
                        }
                    }
                }
            }

            // ================= 核心单体主按键 (手势感应、弹性伸缩、长按录音) =================
            // 收起进度 → 尺寸与圆角：56dp×8dp/4dp 的白色小条 <-> 52dp 圆形主键
            // 平方缓动：让主键在收起的**前半段**就迅速退到最小尺寸，
            // 让中段视觉让位给正在连续成形的弧条（P-M3E M1：弧条与坍缩进度连续插值，见 ChatScreen）。
            // 收起态（形变过半）时触摸归贴边弧条：主键只剩一条弧，手势节点只做"主动展开"，杜绝误起录音。
            // 阈值布尔量走 derivedStateOf（isCollapsedNow）：只在翻转时重组一次，不逐帧。
            // 收起时两翼必须先收干净，否则会从翼间掉下来。
            // 判据是"底栏形态已切到收起"或"主球已缩过半"：前者让两翼先融合，整簇随后才收成弧条。
            val wingsMustRetract = collapseRequested || isCollapsedNow
            LaunchedEffect(wingsMustRetract) {
                if (wingsMustRetract &&
                    (isSplitExpanded || wingLeftProgress.value > 0f || wingRightProgress.value > 0f)
                ) {
                    isSplitExpanded = false
                }
            }
            // 主球 ↔ 贴边弧条：一条与屏幕同心的弧形胶囊，形状只认这条线性时间线（总长锁死）。
            // 几何在绘制阶段现算（drawBehind 里调 stripArcFor），组合期不缓存 ——
            // collapseProgress 是动画量，缓存一次就等于整块每帧重组。
            val stripArcFor: () -> BottomBarBaseline.StripArc = {
                BottomBarBaseline.stripArc(
                    metrics = screenMetrics,
                    blockCenterYDp = blockCenterYDp,
                    morph = collapseMorphFor(),
                    orbDiameterDp = BottomBarVisualMetrics.OrbVisualDiameter.value * orbReturnScale.value * orbDeformFor(),
                    stripLengthDp = CollapsedStripWidth.value,
                    stripThicknessDp = CollapsedStripHeight.value,
                )
            }
            // 命中热区连续形变：展开态是主键热区，收起态下沉到贴边弧条上（热区底边与屏幕底齐平）。
            // 尺寸/位移全部在 measure 阶段读：读 state 只失效布局，不推翻组合。
            val hitAreaLayout = Modifier.layout { measurable, _ ->
                val fraction = collapseFractionFor()
                val touchWidth = lerpDp(CollapsedStripWidth, Wear.Size.Orb, fraction)
                val touchHeight = lerpDp(CollapsedStripHeight, Wear.Size.Orb, fraction)
                val hitWidth = lerpDp(CollapsedStripWidth + Wear.Space.Lg, touchWidth, fraction)
                val hitHeight = lerpDp(Wear.Size.ChipHeight, touchHeight, fraction)
                val collapsedHitCenterYDp = screenHeightDp - Wear.Size.ChipHeight.value / 2f
                val hitCenterYDp = collapsedHitCenterYDp +
                    (blockCenterYDp - collapsedHitCenterYDp) * collapseMorphFor()
                val hitOffsetDp = hitCenterYDp - blockCenterYDp - clusterOffsetDpFor()
                val placeable = measurable.measure(
                    Constraints.fixed(hitWidth.roundToPx(), hitHeight.roundToPx())
                )
                layout(placeable.width, placeable.height) {
                    placeable.place(0, hitOffsetDp.dp.roundToPx())
                }
            }
            // 组合期取色：Palette/Accent 是 @Composable 读取，不能进 drawBehind lambda
            val isRecordingMode = mode == BottomBlockMode.RECORDING
            val orbIdleColor = Color.White
            val orbRecordingColor = Wear.Palette.TextPrimary
            val orbBaseColor = if (isRecordingMode) orbRecordingColor else orbIdleColor
            val orbIconTint = if (isRecordingMode) {
                Wear.Palette.Danger
            } else {
                Wear.Palette.Bg
            }

            // ================= 主键视觉：圆 ↔ 贴边弧条（同一族形状里的连续形变，绝无发光特效）=================
            val band = remember { Path() }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    // scale 在绘制阶段读：orbScaleAnim 与静息微放均零重组（受击微弹通道已删除）
                    .graphicsLayer {
                        val idleRestBoost = idleRestBoostFor()
                        scaleX = orbScaleAnim.value * idleRestBoost
                        scaleY = orbScaleAnim.value * idleRestBoost
                        // 纵向基线**不在这里**：视觉是外层平移容器的子节点，再写一次就是
                        // 真机上那 12dp 的双重位移（旧实现把同一条表达式写了两遍，收起态 209dp）。
                    }
                    .drawBehind {
                        // 这颗主球只有这一位绘制者，**恒不透明**：旧实现飞行中把它降到 0.14、
                        // 让液桥层里的那颗球接棒，可两个绘制者在末段（p≈0.07）同时接近 0，
                        // 合成覆盖率只剩 0.26 —— 真机看到的就是"收回结束闪一下"。
                        // 收展形状在绘制阶段现算：collapseProgress 是动画量，组合期算一次就整块每帧重组。
                        val arc = stripArcFor()
                        val shape = BottomBarBaseline.stripArcShape(arc)
                        // 弧条圆心（屏幕坐标）→ 本节点局部坐标：本节点中心在屏幕上位于 栏心 + 整簇位移。
                        val centerYPx = (arc.centerYDp - arc.radiusDp - blockCenterYDp - clusterOffsetDpFor())
                            .dp.toPx() + size.height / 2f
                        // 颜色：主球与弧条同为白色，收起全程不换色 —— 白 → 白，只有形状连续变形。
                        // 形状 = 扫掠体（弧沿中线扫一个半径 = 半线宽的圆）：外弧 + 内弧（若有）+ 两端圆头。
                        // 内半径 ≤ 0 时用扇形代替内弧，并把两端圆头补满 —— m=1 时两个圆头几乎同心，
                        // 并集就是半径 24dp 的正圆（主球），不再依赖"描边宽度 > 半径"的退化描边。
                        val centerX = size.width / 2f
                        val dpToPx = 1.dp.toPx()
                        val outer = shape.outerRadiusDp * dpToPx
                        val inner = shape.innerRadiusDp * dpToPx
                        val cap = shape.capRadiusDp * dpToPx
                        val midRadius = arc.radiusDp * dpToPx
                        val startDeg = shape.startDegrees
                        val endDeg = startDeg + shape.sweepDegrees
                        fun onCircle(radius: Float, degrees: Float): Offset {
                            val rad = Math.toRadians(degrees.toDouble())
                            return Offset(
                                centerX + radius * cos(rad).toFloat(),
                                centerYPx + radius * sin(rad).toFloat()
                            )
                        }
                        band.rewind()
                        if (!shape.isPie && inner > 0f) {
                            val p0 = onCircle(outer, startDeg)
                            band.moveTo(p0.x, p0.y)
                            band.arcTo(
                                Rect(centerX - outer, centerYPx - outer, centerX + outer, centerYPx + outer),
                                startDeg, shape.sweepDegrees, false
                            )
                            val p1 = onCircle(inner, endDeg)
                            band.lineTo(p1.x, p1.y)
                            band.arcTo(
                                Rect(centerX - inner, centerYPx - inner, centerX + inner, centerYPx + inner),
                                endDeg, -shape.sweepDegrees, false
                            )
                            band.close()
                        } else {
                            band.moveTo(centerX, centerYPx)
                            val p0 = onCircle(outer, startDeg)
                            band.lineTo(p0.x, p0.y)
                            band.arcTo(
                                Rect(centerX - outer, centerYPx - outer, centerX + outer, centerYPx + outer),
                                startDeg, shape.sweepDegrees, false
                            )
                            band.close()
                        }
                        for (endIndex in 0..1) {
                            val degrees = if (endIndex == 0) startDeg else endDeg
                            val c = onCircle(midRadius, degrees)
                            // 方向必须显式指定：addOval 默认是 CounterClockwise，而上面那条弧带在
                            // NonZero 填充下是顺时针 —— 方向相反时重叠区绕数相加为 0，圆头与弧带
                            // 交界处就被挖出一道透镜形的黑洞。真机 0.0.0.326 上收起态那条小白条
                            // 两端各一格纯黑三角就是这么来的（不是发光特效残留）。
                            band.addOval(
                                Rect(c.x - cap, c.y - cap, c.x + cap, c.y + cap),
                                androidx.compose.ui.graphics.Path.Direction.Clockwise
                            )
                        }
                        drawPath(path = band, color = orbBaseColor)
                    },
                contentAlignment = Alignment.Center
            ) {
                // 图标随收起进度淡出并缩到 0.6：贴边弧条上不残留任何图形；位置跟着弧条中线走。
                Box(
                    modifier = Modifier
                        // 图标跟着贴边弧条中线走：位移仍是布局 offset（与旧实现同一语义），
                        // 但改在布局阶段读进度 —— 动画每帧只失效布局，不推翻组合。
                        .offset {
                            IntOffset(
                                0,
                                (stripArcFor().centerYDp - blockCenterYDp - clusterOffsetDpFor()).dp.roundToPx()
                            )
                        }
                        .graphicsLayer {
                            // 图标随收起连续淡出/缩放：绘制阶段读，动画每帧不触发重组。
                            val fraction = collapseFractionFor()
                            alpha = fraction
                            val iconScale = 0.6f + 0.4f * fraction
                            scaleX = iconScale
                            scaleY = iconScale
                        }
                ) {
                    if (mode == BottomBlockMode.RECORDING) {
                        // 录音中保留起伏波形：动态反馈比静态图标更能说明"正在收音"
                        MinimalistSoundwaveIcon(
                            tint = orbIconTint,
                            isRecording = true,
                            modifier = Modifier.size(22.dp, 22.dp)
                        )
                    } else {
                        // 待机主键：极简 Google 风格 22dp 麦克风，干净无光晕
                        MinimalistMicIcon(tint = orbIconTint)
                    }
                }
            }

            // ================= 主键命中热区（独立叠加，不带视觉；收起态跟着弧条走）=================
            Box(
                modifier = Modifier
                    .then(hitAreaLayout)
                    // 纵向基线不在这里写：整簇由外层容器统一位移一次，热区是它的子节点、自动跟随。
                    .pointerInput(isCollapsedNow) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (isCollapsedNow) {
                                // 收起态贴边弧条：轻触或上滑抬手 = 主动展开；下滑什么也不做（已经收起）。
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) {
                                        if (change.position.y - down.position.y <= 28.dp.toPx()) {
                                            onUserExpand()
                                        }
                                        break
                                    }
                                }
                                return@awaitEachGesture
                            }
                            onUserExpand()
                            isOrbPressed = true
                            val startX = down.position.x
                            val startY = down.position.y
                            var isLongPressActive = false
                            var isDraggingX = false
                            var isDraggingY = false
                            // 长按计时器提到 try 之外：手势被取消时整条协程立刻结束，
                            // 不 cancel 它就会在 340ms 后凭空开始录音。
                            var longPressJob: Job? = null

                            // 按下态必须由 finally 兜底：抬手、手势被打断、组合被取消这三条路都要回弹。
                            // 旧实现只在"抬手"分支里清 isOrbPressed，pointerInput 的 key 一变整条协程
                            // 就被取消，isOrbPressed 永久为 true → 主键长期缩在 PressedScale 0.94（"结束一直闪"）。
                            try {
                            // 语音起录只能由用户此刻的动作触发（这里按住 340ms，或收起态单触）。
                            // 亮屏 / 锁屏 / 摇腕 / 常驻监听等自动唤起已因续航整体删除，见 VoiceEntryPolicy：
                            // 常驻麦克风会在每次抬腕时唤醒音频链路，是手表端唯一不可接受的功耗形态。
                            longPressJob = scope.launch {
                                delay(340)
                                if (!isDraggingX && !isDraggingY && !isSplitExpanded) {
                                    isLongPressActive = true
                                    onVoiceStartRecord()
                                }
                            }

                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break

                                if (!change.pressed) {
                                    longPressJob?.cancel()
                                    if (isLongPressActive) {
                                        // 释放长按：松手回弹 + 发射水波纹 + 开始思考
                                        onVoiceStopAndTrigger()
                                    } else if (isDraggingY) {
                                        val totalDeltaY = change.position.y - startY
                                        if (totalDeltaY < -28.dp.toPx()) {
                                            // 展开态上滑：进设置（从小白条上滑先展开，再上滑一次才到这里）
                                            onSwipeUpSettings()
                                        }
                                        // 下滑不再收起（主键下滑手势已整体删除）。竖滑未到上滑阈值时
                                        // 什么都不做，但也不许掉进下面的"轻触"分支 —— 那会把一次竖滑
                                        // 当成录音起录。
                                    } else if (!isDraggingX) {
                                        // 轻触单击：
                                        if (isSplitExpanded) {
                                            // 已展开状态下轻触一次弹性收起
                                            isSplitExpanded = false
                                        } else if (mode == BottomBlockMode.RECORDING) {
                                            // 正在录音时单触：结束录音并触发
                                            onVoiceStopAndTrigger()
                                        } else {
                                            // 单触固定走语音起录 (设备若无录音引擎则弹出快捷输入)：
                                            // 文字输入由左翼直接打开，主键不再随某个持久化模式换行为
                                            onVoiceStartRecord()
                                        }
                                    }
                                    break
                                }

                                val deltaX = change.position.x - startX
                                val deltaY = change.position.y - startY

                                // 拖动期间独占指针流：不消费则 Wear 系统的"右滑返回"会把横向拖动抢成返回手势
                                change.consume()

                                // 上下滑与长按在同一次触摸里竞争：慢速滑动时，长按 340ms 会先到期，
                                // 于是整个手势被判成"录音"，滑动判不出来（实测连续 3 次失败）。
                                // 只要手指离开起点超过 8dp 就立刻取消长按计时，把这次触摸让给滑动判定。
                                if (!isLongPressActive && abs(deltaY) > 8.dp.toPx()) {
                                    longPressJob?.cancel()
                                }
                                if (!isDraggingX && !isDraggingY && !isLongPressActive) {
                                    if (abs(deltaX) > 18.dp.toPx() && abs(deltaX) > abs(deltaY) * 1.35f) {
                                        isDraggingX = true
                                        longPressJob?.cancel()
                                        // 锁定横轴即展开，松手不再重复触发。保持同一手势直到抬手。
                                        isOrbPressed = false
                                        isSplitExpanded = true
                                    } else if (abs(deltaY) > 28.dp.toPx() && abs(deltaY) > abs(deltaX) * 1.35f) {
                                        isDraggingY = true
                                        longPressJob?.cancel()
                                    }
                                }
                            }
                            } finally {
                                // 手势结束（含被取消）：按下态与长按计时器都必须归位，
                                // 不许把 0.94 的按压缩放或一次幽灵录音留到下一帧。
                                longPressJob?.cancel()
                                isOrbPressed = false
                            }
                        }
                    }
            )
            } // ← 底栏簇容器（整簇唯一一次纵向位移）到此结束
        } else if (showApprovalMorph) {
            // ================= 审批拦截：白球 ↔ 横向审批胶囊连续形变，单击=拒绝 / 左滑=放行 =================
            // 滑轨测量宽锁定目标弦长，入场/退出走连续形变，放行塌缩走 graphicsLayer 零重排同步退场
            val hideForCollapse = isApprovalCollapsing || wasApprovalCollapsing
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .width(approvalCapsuleWidth)
                    .graphicsLayer {
                        val p = if (hideForCollapse) approvalRevealAnim.value else 1f
                        scaleX = if (hideForCollapse) 0.52f + 0.48f * p else 1f
                        scaleY = if (hideForCollapse) 0.65f + 0.35f * p else 1f
                        alpha = if (hideForCollapse) (p * 1.15f).coerceIn(0f, 1f) else 1f
                        transformOrigin = if (hideForCollapse) TransformOrigin(0.5f, 1f) else TransformOrigin.Center
                    },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // An in-progress gesture/hold belongs to the request it started on.
                key(latchedApprovalRequestId) {
                    ApprovalTrack(
                        modifier = Modifier.fillMaxWidth(),
                        trackWidth = approvalCapsuleWidth,
                        trackHeight = ApprovalCapsuleHeight,
                        cooldownSeconds = latchedCooldownSeconds,
                        approvalTone = latchedApprovalTone,
                        allowThreshold = latchedAllowThreshold,
                        interactive = isApproval && !isApprovalCollapsing,
                        morphProgress = { orbToApprovalAnim.value },
                        onAllow = onAllow,
                        onReject = onReject,
                        onApprovalProgress = onApprovalProgress
                    )
                    if (latchedRememberable) {
                        RememberAndAllowBand(
                            modifier = Modifier
                                .width(approvalRememberWidth)
                                .height(ApprovalRememberBandHeight)
                                .graphicsLayer {
                                    alpha = OrbApprovalMorphMath.sliderContentAlpha(orbToApprovalAnim.value)
                                },
                            onRememberAndAllow = {
                                if (isApproval && !isApprovalCollapsing) onRememberAndAllow()
                            }
                        )
                    }
                }
            }
        } else {
            // ================= 思考中：白色停止按钮 =================
            // 与主键同色（Orb 冷银白），文字用 Bg 深色保证对比；不再加边框，白底在深色点阵上已经足够分离。
            val stopShape = RoundedCornerShape(Wear.Radius.Control)
            Box(
                modifier = Modifier
                    .size(stopWidth, Wear.Size.Touch)
                    .clip(stopShape)
                    .background(Wear.Palette.Orb)
                    .clickable { onStopClick() },
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Wear.Space.Xs)
                ) {
                    Box(modifier = Modifier.size(8.dp).background(Wear.Palette.Danger, CircleShape))
                    BasicText(
                        text = stringResource(R.string.ui_bottom_stop),
                        style = Wear.TextCaption.copy(color = Wear.Palette.Bg),
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/** 临界阻尼弹道的初速夹取：保证任何时刻改道都不越过落点（纯函数见 WingLiquidMotion）。 */
private fun safeVelocity(
    progress: Animatable<Float, AnimationVector1D>,
    target: Float,
    stiffness: Float,
): Float = WingLiquidMotion.clampedInitialVelocity(progress.value, target, progress.velocity, stiffness)

/** 长按完成时间：500ms。"记住"是一次永久的放行决定，单击不够，按住不放才生效。 */
private const val RememberHoldMs = 500

/** 「记住并放行」标签：与该命令一起进 allowlist，下次同一条命令不再弹这一页。 */
private const val RememberAndAllowLabel = "记住并放行"

/**
 * 「记住并放行」条带：滑轨之下 20dp 空档里的一条细字，长按 [RememberHoldMs] 才生效。
 *
 * 单击不生效的理由是安全而非手感：记忆一旦落盘就没有第二次确认，误触等于永久放行一条特权命令；
 * 按住期间底部那条 1dp 细线从中间长到满宽，进度可见，松手早于完成就撤回、什么也不发生。
 */
@Composable
private fun RememberAndAllowBand(
    modifier: Modifier = Modifier,
    onRememberAndAllow: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val animationsEnabled = LocalAnimationsEnabled.current
    val hold = remember { Animatable(0f) }
    val latestAllow by rememberUpdatedState(onRememberAndAllow)

    val bandShape = CircleShape
    val bandContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f)
    Box(
        modifier = modifier
            .padding(vertical = 1.dp)
            .clip(bandShape)
            .background(bandContainerColor)
            .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                // 动画倍速不能改变实际确认时长。移出、多指和系统取消均撤销。
                val holdJob = scope.launch {
                    if (animationsEnabled) launch {
                        hold.snapTo(0f)
                        hold.animateTo(1f, tween(durationMillis = RememberHoldMs, easing = LinearEasing))
                    }
                    delay(RememberHoldMs.toLong())
                    latestAllow()
                }
                try {
                    while (true) {
                        val change = awaitPointerEvent().changes.singleOrNull() ?: break
                        if (change.id != down.id || !change.pressed || change.isConsumed ||
                            change.position.x !in 0f..size.width.toFloat() ||
                            change.position.y !in 0f..size.height.toFloat()
                        ) break
                    }
                } finally {
                    holdJob.cancel()
                    scope.launch { hold.animateTo(0f, motionSpec(animationsEnabled, Wear.Motion.quick())) }
                }
            }
        },
        contentAlignment = Alignment.Center
    ) {
        val accent = Wear.Accent
        // 进度细线：1dp、只占条带底缘，从中间向两侧长满 —— 与主键高光同一种"细而透"的语言
        Canvas(modifier = Modifier.matchParentSize()) {
            val progress = hold.value
            if (progress <= 0.01f) return@Canvas
            val linePx = 1.dp.toPx()
            val lineWidth = size.width * progress
            drawRect(
                color = accent.copy(alpha = 0.85f),
                topLeft = Offset((size.width - lineWidth) / 2f, size.height - linePx),
                size = Size(lineWidth, linePx)
            )
        }
        BasicText(
            text = RememberAndAllowLabel,
            style = Wear.TextCaption.copy(
                color = lerp(Wear.Palette.TextSecondary, accent, hold.value)
            ),
            maxLines = 1
        )
    }
}

/**
 * 审批滑块：整行唯一控件，白色主键底条拉长成占满弦长的扁胶囊（视觉 36dp，热区仍是 44dp），
 * 30dp 拇指自右端向左拖动。胶囊内"点击拒绝"与"放行"两个 label 叠在同一位置随进度交叉淡化。
 * 底座保持主键冷银白不变，只给"已滑过区域"上色：progress 0 是当前等级的强调色（[approvalTone]）、
 * 1 恒为放行绿，中间由 [ApprovalTrackTone.colorOf] 连续插值，于是越往左越绿、滑回去退回等级色。
 * 未滑过区域保留 0.34 的等级色调，已滑过区域取 0.72 的插值调；
 * 交互只有两种结局：位移都在 [ApprovalSliderLogic.TAP_SLOP_PX] 内是单击（拒绝），
 * 左滑松手达到 [allowThreshold]（默认 [ApprovalSliderLogic.ALLOW_THRESHOLD]，生产取设置项）才放行，
 * 滑不够则弹簧回弹且什么都不发生。
 */
@Composable
private fun ApprovalTrack(
    modifier: Modifier = Modifier,
    trackWidth: Dp,
    trackHeight: Dp,
    cooldownSeconds: Int,
    approvalTone: Color,
    allowThreshold: Float,
    interactive: Boolean = true,
    morphProgress: () -> Float = { 1f },
    onAllow: () -> Unit,
    onReject: () -> Unit,
    onApprovalProgress: (Float) -> Unit
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val animationsEnabled = LocalAnimationsEnabled.current
    val dragProgress = remember { Animatable(0f) }
    val dragProgressChannel = remember { Channel<Float>(Channel.CONFLATED) }
    var trackPx by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(dragProgress) {
        for (target in dragProgressChannel) {
            dragProgress.snapTo(target)
        }
    }

    // 严格确认模式：倒计时结束前拇指锁定在右端，不可拖动
    var remainingCooldown by remember(cooldownSeconds) { mutableIntStateOf(cooldownSeconds) }
    val isLocked = remainingCooldown > 0
    LaunchedEffect(cooldownSeconds) {
        remainingCooldown = cooldownSeconds
        while (remainingCooldown > 0) {
            delay(1000)
            remainingCooldown--
        }
    }
    // 进入审批态（ApprovalTrack 重新组合）时进度必须归零：否则上一轮残留会让文案一进审批就显示"松开即放行"
    LaunchedEffect(Unit) {
        dragProgress.snapTo(0f)
    }
    LaunchedEffect(isLocked) {
        if (isLocked) dragProgress.snapTo(0f)
    }
    LaunchedEffect(interactive) {
        if (!interactive) onApprovalProgress(0f)
    }

    // 拖动进度逐帧回传（snapshotFlow 天然按帧合并），退出审批时归零，主界面可跟着变绿
    LaunchedEffect(dragProgress, interactive) {
        snapshotFlow { dragProgress.value }
            .distinctUntilChanged()
            .collect { if (interactive) onApprovalProgress(it) }
    }
    DisposableEffect(Unit) {
        onDispose { onApprovalProgress(0f) }
    }

    val insetPx = with(density) { ApprovalThumbInset.toPx() }
    val thumbSlotPx = with(density) { trackHeight.toPx() }
    val thumbDiameter = (trackHeight - ApprovalThumbInset * 2).coerceAtLeast(20.dp)
    val travelPx = (trackPx - thumbSlotPx).coerceAtLeast(1f)
    // 单击容差：设计值 22dp，按本机密度换算成 px 后交给纯逻辑判定
    val tapSlopPx = with(density) { ApprovalSliderLogic.TAP_SLOP_PX.dp.toPx() }
    val orbSizeDp = BottomBarVisualMetrics.OrbVisualDiameter
    val orbCenterYDp = IdleBlockHeight / 2f
    val sliderCenterYDp = ApprovalTrackTouchHeight / 2f
    val pillIdleColor = Color.White
    val pillOrbColor = Wear.Palette.Orb
    val trackContentWidthPx = with(density) { trackWidth.toPx() }
    val trackContentHeightPx = with(density) { trackHeight.toPx() }

    // 44dp 触控热区包住 36dp 扁胶囊：热区不缩水，外观更扁；指针坐标与轨道同宽，进度换算语义不变
    Box(
        modifier = modifier
            .width(trackWidth)
            .height(ApprovalTrackTouchHeight)
            .testTag("approval-track")
            .onGloballyPositioned { coords -> trackPx = coords.size.width.toFloat() }
            .pointerInput(interactive, isLocked, trackPx, thumbSlotPx, tapSlopPx, allowThreshold) {
                // 退出形变中或锁定倒计时内单击与滑动都无效
                if (!interactive || isLocked) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val startX = down.position.x
                    val startY = down.position.y
                    val morphAtDown = morphProgress().coerceIn(0f, 1f)
                    val trackWasExpanded = morphAtDown >= 0.999f
                    val downStartedOnMorphSurface = if (trackWasExpanded) {
                        true
                    } else {
                        val morphWidthPx = with(density) {
                            lerpDp(
                                orbSizeDp,
                                trackWidth,
                                OrbApprovalMorphMath.widthFraction(morphAtDown),
                            ).roundToPx().toFloat()
                        }
                        val morphHeightPx = with(density) {
                            lerpDp(
                                orbSizeDp,
                                trackHeight,
                                OrbApprovalMorphMath.heightFraction(morphAtDown),
                            ).roundToPx().toFloat()
                        }
                        val morphCenterYPx = with(density) {
                            OrbApprovalMorphMath.centerYOffsetDp(
                                morphAtDown,
                                orbCenterYDp.value,
                                sliderCenterYDp.value,
                            ).dp.roundToPx().toFloat()
                        }
                        isInsideApprovalMorphCapsule(
                            x = startX,
                            y = startY,
                            centerX = trackPx / 2f,
                            centerY = morphCenterYPx,
                            width = morphWidthPx,
                            height = morphHeightPx,
                        )
                    }
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            // 松手定性：位移都落在 touchSlop 内 = 单击 → 拒绝；
                            // 否则是滑动，左滑完成度达标才放行，滑不够就回弹（回弹不算拒绝）
                            val totalDxPx = change.position.x - startX
                            val totalDyPx = change.position.y - startY
                            if (ApprovalSliderLogic.isRejectTap(totalDxPx, totalDyPx, tapSlopPx)) {
                                if (trackWasExpanded || downStartedOnMorphSurface) onReject()
                            } else if (trackWasExpanded) {
                                val releasedProgress = ApprovalSliderLogic.progress(
                                    startX = startX,
                                    currentX = change.position.x,
                                    trackWidthPx = trackPx,
                                    thumbWidthPx = thumbSlotPx
                                )
                                while (dragProgressChannel.tryReceive().isSuccess) {}
                                if (ApprovalSliderLogic.shouldAllow(releasedProgress, allowThreshold)) {
                                    scope.launch { dragProgress.snapTo(1f) }
                                    onAllow()
                                } else {
                                    scope.launch {
                                        dragProgress.animateTo(
                                            0f,
                                            motionSpec(
                                                animationsEnabled,
                                                Wear.Motion.micro()
                                            )
                                        )
                                    }
                                }
                            }
                            break
                        }
                        // 独占指针流：不消费则 Wear 系统的"右滑返回"会把横向拖动抢成返回手势
                        change.consume()
                        if (trackWasExpanded) {
                            val nextProgress = ApprovalSliderLogic.progress(
                                startX = startX,
                                currentX = change.position.x,
                                trackWidthPx = trackPx,
                                thumbWidthPx = thumbSlotPx
                            )
                            dragProgressChannel.trySend(nextProgress)
                        }
                    }
                }
            }
    ) {
        // 变形白胶囊：layout 阶段连续插值宽高与圆心 Y（避免新增 translationY 写者）
        Box(
            modifier = Modifier
                .layout { measurable, _ ->
                    val t = morphProgress()
                    val wFraction = OrbApprovalMorphMath.widthFraction(t)
                    val hFraction = OrbApprovalMorphMath.heightFraction(t)
                    val wPx = lerpDp(orbSizeDp, trackWidth, wFraction).roundToPx().coerceAtLeast(1)
                    val hPx = lerpDp(orbSizeDp, trackHeight, hFraction).roundToPx().coerceAtLeast(1)
                    val placeable = measurable.measure(Constraints.fixed(wPx, hPx))
                    val parentW = trackWidth.roundToPx()
                    val parentH = ApprovalTrackTouchHeight.roundToPx()
                    val centerYPx = OrbApprovalMorphMath
                        .centerYOffsetDp(t, orbCenterYDp.value, sliderCenterYDp.value)
                        .dp.roundToPx()
                    layout(parentW, parentH) {
                        placeable.place((parentW - wPx) / 2, centerYPx - hPx / 2)
                    }
                }
                .clip(CircleShape)
                .testTag("approval-morph-surface")
                .drawBehind {
                    val wFraction = OrbApprovalMorphMath.widthFraction(morphProgress())
                    drawRect(color = lerp(pillIdleColor, pillOrbColor, wFraction))
                },
            contentAlignment = Alignment.Center
        ) {
            // 滑轨内容层：始终按完整目标轨道尺寸测量，由外层圆角胶囊裁剪，入场时不挤扁文字
            Box(
                modifier = Modifier
                    .layout { measurable, parentConstraints ->
                        val wPx = trackContentWidthPx.roundToInt().coerceAtLeast(1)
                        val hPx = trackContentHeightPx.roundToInt().coerceAtLeast(1)
                        val placeable = measurable.measure(Constraints.fixed(wPx, hPx))
                        layout(parentConstraints.maxWidth, parentConstraints.maxHeight) {
                            placeable.place(
                                (parentConstraints.maxWidth - wPx) / 2,
                                (parentConstraints.maxHeight - hPx) / 2
                            )
                        }
                    }
                    .graphicsLayer {
                        alpha = OrbApprovalMorphMath.sliderContentAlpha(morphProgress())
                    },
                contentAlignment = Alignment.Center
            ) {
                // 着色层：边界精确落在拇指圆心，圆心两侧完整被白色圆形拇指盖住，消掉左缘竖直切缝
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val p = dragProgress.value
                    val splitX = ApprovalSliderLogic.thumbCenterX(size.width, thumbSlotPx, p)
                    drawRect(
                        color = approvalTone.copy(alpha = ApprovalTrackUnswipedAlpha),
                        size = Size(splitX, size.height)
                    )
                    drawRect(
                        color = ApprovalTrackTone.colorOf(approvalTone, p)
                            .copy(alpha = ApprovalTrackSwipedAlpha),
                        topLeft = Offset(splitX, 0f),
                        size = Size(size.width - splitX, size.height)
                    )
                }

                // 左端放行绿点（#4ADE80）：拖动向左接近放行时放大变亮
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = ApprovalEndDotStartInset)
                        .graphicsLayer {
                            val emphasis = OrbApprovalMorphMath.dotPulse(dragProgress.value, isAllowSide = true)
                            scaleX = emphasis.scale
                            scaleY = emphasis.scale
                            alpha = emphasis.alpha
                        }
                        .size(ApprovalEndDotSize)
                        .clip(CircleShape)
                        .background(ApprovalAllowDotColor)
                        .testTag("approval-dot-allow")
                )

                // 右端拒绝红点（#F87171）：紧邻静止拇指左侧以确保首帧可见，左滑时柔和退让
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = ApprovalThumbInset + thumbDiameter + ApprovalRejectDotGap)
                        .graphicsLayer {
                            val emphasis = OrbApprovalMorphMath.dotPulse(dragProgress.value, isAllowSide = false)
                            scaleX = emphasis.scale
                            scaleY = emphasis.scale
                            alpha = emphasis.alpha
                        }
                        .size(ApprovalEndDotSize)
                        .clip(CircleShape)
                        .background(ApprovalRejectDotColor)
                        .testTag("approval-dot-reject")
                )

                // 文案：拖动只经 derivedStateOf 在 50% 临界点切换一次，不在每像素拖动时重组整条滑轨
                val pastMidpoint by remember {
                    derivedStateOf { dragProgress.value >= ApprovalSliderLogic.LABEL_SWITCH_PROGRESS }
                }
                val reachedAllow by remember(allowThreshold) {
                    derivedStateOf { dragProgress.value >= allowThreshold }
                }
                if (isLocked) {
                    BasicText(
                        text = stringResource(ApprovalTextRes.sliderLabelResOf(0f, isLocked = true)),
                        style = Wear.TextCaption.copy(color = Wear.Palette.Bg),
                        modifier = Modifier.padding(start = 18.dp, end = 41.dp),
                        maxLines = 1
                    )
                } else {
                    Box(
                        modifier = Modifier.padding(start = 18.dp, end = 41.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        BasicText(
                            text = stringResource(ApprovalTextRes.actionLabelResOf(if (pastMidpoint) 1f else 0f)),
                            style = Wear.TextCaption.copy(color = Wear.Palette.Bg),
                            maxLines = 1
                        )
                    }
                }

                // 拇指：位移动画走 graphicsLayer { translationX } 零重排，未锁定时显示清晰左滑引导箭 ‹ / 放行对勾 ✓
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = ApprovalThumbInset)
                        .graphicsLayer {
                            translationX = -(dragProgress.value * travelPx)
                        }
                        .size(thumbDiameter)
                        .shadow(elevation = 3.dp, shape = CircleShape)
                        .clip(CircleShape)
                        .background(Wear.Palette.Orb)
                        .border(1.5.dp, Wear.Palette.TextPrimary, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    if (isLocked) {
                        BasicText(
                            text = "${remainingCooldown}",
                            style = Wear.TextCaption.copy(color = Wear.Palette.Bg),
                            maxLines = 1
                        )
                    } else {
                        val thumbGlyphColor = if (reachedAllow) Wear.Palette.Success else Wear.Palette.Bg
                        Canvas(modifier = Modifier.size(12.dp)) {
                            val strokePx = 1.8.dp.toPx()
                            if (reachedAllow) {
                                drawLine(
                                    color = thumbGlyphColor,
                                    start = Offset(size.width * 0.2f, size.height * 0.54f),
                                    end = Offset(size.width * 0.42f, size.height * 0.76f),
                                    strokeWidth = strokePx,
                                    cap = StrokeCap.Round
                                )
                                drawLine(
                                    color = thumbGlyphColor,
                                    start = Offset(size.width * 0.42f, size.height * 0.76f),
                                    end = Offset(size.width * 0.82f, size.height * 0.26f),
                                    strokeWidth = strokePx,
                                    cap = StrokeCap.Round
                                )
                            } else {
                                drawLine(
                                    color = thumbGlyphColor,
                                    start = Offset(size.width * 0.62f, size.height * 0.22f),
                                    end = Offset(size.width * 0.30f, size.height * 0.50f),
                                    strokeWidth = strokePx,
                                    cap = StrokeCap.Round
                                )
                                drawLine(
                                    color = thumbGlyphColor,
                                    start = Offset(size.width * 0.30f, size.height * 0.50f),
                                    end = Offset(size.width * 0.62f, size.height * 0.78f),
                                    strokeWidth = strokePx,
                                    cap = StrokeCap.Round
                                )
                            }
                        }
                    }
                }
            }

            // 待机麦克风图标在形变初段（0..0.28）淡出，避免与滑轨内容重影
            Box(
                modifier = Modifier.graphicsLayer {
                    val mAlpha = OrbApprovalMorphMath.micAlpha(morphProgress())
                    alpha = mAlpha
                    val iconScale = 0.78f + 0.22f * mAlpha
                    scaleX = iconScale
                    scaleY = iconScale
                }
            ) {
                MinimalistMicIcon(tint = Wear.Palette.Bg)
            }
        }
    }
}

private fun isInsideApprovalMorphCapsule(
    x: Float,
    y: Float,
    centerX: Float,
    centerY: Float,
    width: Float,
    height: Float,
): Boolean {
    if (width <= 0f || height <= 0f) return false
    val halfWidth = width / 2f
    val radius = height.coerceAtMost(width) / 2f
    val dxFromCenter = kotlin.math.abs(x - centerX)
    val dxFromStraightSection = (dxFromCenter - (halfWidth - radius)).coerceAtLeast(0f)
    val dy = y - centerY
    return dxFromCenter <= halfWidth &&
        kotlin.math.abs(dy) <= radius &&
        dxFromStraightSection * dxFromStraightSection + dy * dy <= radius * radius
}

/** 滑轨两端状态圆点直径与间距。 */
private val ApprovalEndDotSize = 6.dp
private val ApprovalEndDotStartInset = 10.dp
private val ApprovalRejectDotGap = 4.dp

/** 审批滑轨与浮层图例共用的「放行」绿点色（#4ADE80）与「拒绝」红点色（#F87171）。 */
internal val ApprovalAllowDotColor: Color = Wear.Palette.Success
internal val ApprovalRejectDotColor: Color = Color(0xFFF87171)

/** 圆点强调态（缩放 + 不透明度）。 */
internal data class ApprovalDotEmphasis(
    val scale: Float,
    val alpha: Float,
)

/**
 * 白球 ↔ 审批滑块形变与圆点强调纯函数（无 Compose 运行时依赖，JVM 单测直接覆盖）。
 *
 * - `t = 0f`：48dp 圆形白球（麦克风完全可见，滑轨内容透明）；
 * - `t = 1f`：占满弦长的横向审批胶囊（滑轨内容完全可见，麦克风透明）；
 * - `t ∈ (0.28, 0.42)` 为纯白形变过渡窗，避免图标与文字重影。
 */
internal object OrbApprovalMorphMath {
    const val MicFadeOutEnd = 0.28f
    const val SliderFadeInStart = 0.42f

    fun widthFraction(t: Float): Float {
        val p = t.coerceIn(0f, 1f)
        return 1f - (1f - p) * (1f - p)
    }

    fun heightFraction(t: Float): Float {
        val p = t.coerceIn(0f, 1f)
        return p * p * (3f - 2f * p)
    }

    fun micAlpha(t: Float): Float {
        val p = t.coerceIn(0f, 1f)
        return (1f - p / MicFadeOutEnd).coerceIn(0f, 1f)
    }

    fun sliderContentAlpha(t: Float): Float {
        val p = t.coerceIn(0f, 1f)
        return ((p - SliderFadeInStart) / (1f - SliderFadeInStart)).coerceIn(0f, 1f)
    }

    fun centerYOffsetDp(t: Float, orbCenterYDp: Float, sliderCenterYDp: Float): Float {
        val p = t.coerceIn(0f, 1f)
        return orbCenterYDp + (sliderCenterYDp - orbCenterYDp) * p
    }

    fun dotPulse(dragProgress: Float, isAllowSide: Boolean): ApprovalDotEmphasis {
        val p = dragProgress.coerceIn(0f, 1f)
        return if (isAllowSide) {
            ApprovalDotEmphasis(
                scale = 1f + 0.35f * p,
                alpha = 0.72f + 0.28f * p,
            )
        } else {
            ApprovalDotEmphasis(
                scale = 1f - 0.18f * p,
                alpha = 0.92f - 0.57f * p,
            )
        }
    }
}

/** 滑轨未滑过区的着色不透明度：等级色的淡调，足够看出等级又不抢拇指。 */
private const val ApprovalTrackUnswipedAlpha = 0.34f

/** 滑轨已滑过区的着色不透明度：拖动痕迹要压过未滑过区。 */
private const val ApprovalTrackSwipedAlpha = 0.72f

/**
 * 审批滑轨的着色逻辑：已滑过区从当前等级色连续插值到放行绿，progress 到底恒为绿。
 * 纯函数，无 Compose 运行时依赖，JVM 单测可直接覆盖。
 */
internal object ApprovalTrackTone {
    fun colorOf(tone: Color, progress: Float): Color =
        lerp(tone, Wear.Palette.Success, progress.coerceIn(0f, 1f))
}

/**
 * 主键边缘高光的唯一强度/色调来源（纯函数，无 Compose 运行时依赖，JVM 单测直接覆盖）。
 *
 * 主键底色永远是 [Wear.Palette.Orb]（冷银白 #CDD3DC）—— 高光只叠在**边缘那 1dp** 上，
 * 绝不拿底色去换明暗：用户明确要求过"按钮要亮的，不要灰色"。
 * 四个时刻各一档：静息最淡、录音随呼吸脉动、按下最亮、发送后点满再衰减回静息。
 */
internal object OrbEdgeHighlight {
    /** 细光宽度：1dp。再粗就是一圈边框，那不是高光。 */
    const val StrokeWidthDp = 1f

    /** 按下时主键缩放：收 0.94，给出"按进去了"的即时反馈。 */
    const val PressedScale = 0.94f

    /** 静息档：只是让边缘有一层反光，不参与注意力竞争。 */
    const val IdleLevel = 0.22f

    /** 录音档：一眼能看出"正在听"，但不抢中间的波形图标。 */
    const val RecordingLevel = 0.62f

    /** 发送档：抬手发出去那一刻点到这里，随后衰减回静息。 */
    const val SendLevel = 0.86f

    /** 按下档：细光最亮的一档。 */
    const val PressedLevel = 1f

    /** 录音呼吸的下限：再低就会和静息档分不出来。 */
    const val PulseFloor = 0.6f

    fun intensityOf(
        mode: BottomBlockMode,
        isPressed: Boolean,
        sendFlash: Float = 0f,
        pulse: Float = 1f
    ): Float {
        if (isPressed) return PressedLevel
        val base = when (mode) {
            BottomBlockMode.RECORDING -> RecordingLevel * pulse.coerceIn(PulseFloor, 1f)
            else -> IdleLevel
        }
        val flash = sendFlash.coerceIn(0f, 1f)
        return (base + (SendLevel - base) * flash).coerceIn(0f, 1f)
    }

    /**
     * 高光只允许这三种色：静息取强调色的轨道位，录音取强调色本身，按下取 TextPrimary。
     *
     * 强调色由调用方传入而不是在这里读 Wear.Accent：本对象是零 Compose 依赖的纯函数（JVM 单测
     * 直接覆盖），而运行时投影是 @Composable 的。静息档复用页面同一份轨道位算法（[accentRailOf]），
     * 不另记一个系数 —— 换色时边缘高光跟着变，而不是停在默认蓝上。
     */
    fun toneOf(mode: BottomBlockMode, isPressed: Boolean, accent: Color): Color = when {
        isPressed -> Wear.Palette.TextPrimary
        mode == BottomBlockMode.RECORDING -> accent
        else -> accentRailOf(accent)
    }
}

/**
 * 极简微晶键盘图标
 */
@Composable
fun MinimalistKeyboardIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(15.dp, 11.dp)) {
        val strokeW = 1.2.dp.toPx()
        drawRoundRect(
            color = tint,
            topLeft = Offset(strokeW / 2, strokeW / 2),
            size = Size(size.width - strokeW, size.height - strokeW),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx(), 2.dp.toPx()),
            style = Stroke(width = strokeW)
        )
        val dotRadius = 0.75.dp.toPx()
        drawCircle(color = tint, radius = dotRadius, center = Offset(size.width * 0.28f, size.height * 0.35f))
        drawCircle(color = tint, radius = dotRadius, center = Offset(size.width * 0.50f, size.height * 0.35f))
        drawCircle(color = tint, radius = dotRadius, center = Offset(size.width * 0.72f, size.height * 0.35f))
        drawLine(
            color = tint,
            start = Offset(size.width * 0.30f, size.height * 0.72f),
            end = Offset(size.width * 0.70f, size.height * 0.72f),
            strokeWidth = 1.2.dp.toPx(),
            cap = StrokeCap.Round
        )
    }
}

/**
 * 极简麦克风图标：胶囊收音头 + 半圆托架 + 短杆，2.5dp 圆头描边，22dp 图形盒。
 *
 * 取代原来的"输入框轮廓"（16×11.5dp，只占 52dp 主键圆的 31%，语义也不是"说话"）。
 * 22 / 52 = 42%，主键圆里第一次有了一个读得出动作的语义图形。
 */
@Composable
fun MinimalistMicIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(ChatVisualMetrics.OrbGlyphDp.dp)) {
        // 视觉区收紧到 ~20dp：四周留 2dp 光学呼吸空间，不顶格贴边
        val inset = size.minDimension * 0.09f
        val glyphW = size.width - inset * 2f
        val glyphH = size.height - inset * 2f
        val centerX = size.width / 2f
        val top = inset

        // M3E 实心收音头：圆角胶囊，取代旧的 2.5dp 粗黑空心框
        val headWidth = glyphW * 0.34f
        val headHeight = glyphH * 0.46f
        drawRoundRect(
            color = tint,
            topLeft = Offset(centerX - headWidth / 2f, top),
            size = Size(headWidth, headHeight),
            cornerRadius = CornerRadius(headWidth / 2f, headWidth / 2f)
        )

        // 纤细托架：半圆弧（1.8dp 圆头），与实心收音头留出细缝
        val stroke = 1.8.dp.toPx()
        val cradleRadius = glyphW * 0.30f
        val cradleCenterY = top + headHeight * 0.82f
        drawArc(
            color = tint,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(centerX - cradleRadius, cradleCenterY - cradleRadius),
            size = Size(cradleRadius * 2f, cradleRadius * 2f),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )

        // 底座：短杆 + 一条微短横线收束，不再是拖到画布底边的长杆
        val stemBottom = top + glyphH
        drawLine(
            color = tint,
            start = Offset(centerX, cradleCenterY + cradleRadius),
            end = Offset(centerX, stemBottom - stroke * 0.6f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(centerX - glyphW * 0.16f, stemBottom),
            end = Offset(centerX + glyphW * 0.16f, stemBottom),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

/**
 * 翼面：这颗翼的**唯一绘制者**。
 *
 * 旧实现让 shader 在飞行中画一颗（白、近满不透明）、Compose 这层几乎透明，落定后交叉淡化；
 * 两端各自为政，收回时 shader 那颗还被强制常亮 → 真机"同时出现两套翼"。
 * 现在飞行→落定只用一个**颜色插值**表达（亮白 → 落定深面），不透明度恒 1，描边只在落定后淡入：
 * 观感与旧实现一致，但任何一帧都只有一个绘制者。
 * 几何与色调全部在绘制阶段读进度：不触发组合重组，也不触发重排。
 */
@Composable
private fun WingSurface(progress: () -> Float, tone: () -> Float) {
    val liquidColor = Color.White
    val settledColor = Wear.Palette.SurfaceAlt
    val borderColor = Wear.Palette.Border
    Box(
        modifier = Modifier
            .size(BottomBarVisualMetrics.WingVisualDiameter)
            .graphicsLayer {
                val p = progress()
                val wingScale = MetaballFieldMath.wingScaleOf(p)
                scaleX = wingScale
                scaleY = wingScale
                // 唯一绘制者：恒不透明，不许再与 shader 的翼面交叉淡化
                alpha = 1f
            }
            .clip(CircleShape)
            .drawBehind {
                val p = progress()
                // 色调读与液桥层**同一个通道**（effects 弹簧，阻尼 1.0）：翼面与颈部任何一帧都同色。
                drawCircle(color = lerp(liquidColor, settledColor, tone().coerceIn(0f, 1f)))
                // 描边只在"落定"这一段淡入：飞行中的液态翼面本来就没有描边
                val borderAlpha = WingLiquidMotion.surfaceAlpha(p, tone())
                if (borderAlpha > 0.01f) {
                    val strokePx = 1.dp.toPx()
                    drawCircle(
                        color = borderColor.copy(alpha = borderAlpha),
                        radius = size.minDimension / 2f - strokePx / 2f,
                        style = Stroke(strokePx)
                    )
                }
            }
    )
}

/**
 * 极简声波/麦克风图标 (录音中动态起伏波形)
 */
@Composable
fun MinimalistSoundwaveIcon(
    tint: Color,
    isRecording: Boolean,
    modifier: Modifier = Modifier
) {
    val animationsEnabled = LocalAnimationsEnabled.current
    // 只有真在录音且动效开启时才挂无限动画，并把相位以 State 形式交给绘制阶段读取：
    // 空闲时既不创建动画，也不因为读相位而重组
    val wave1: State<Float>
    val wave2: State<Float>
    val wave3: State<Float>
    if (isRecording && animationsEnabled) {
        val infiniteTransition = rememberInfiniteTransition(label = "waveAnim")
        wave1 = infiniteTransition.animateFloat(
            initialValue = 0.3f, targetValue = 1.0f,
            animationSpec = infiniteRepeatable(tween(450, easing = LinearEasing), RepeatMode.Reverse),
            label = "w1"
        )
        wave2 = infiniteTransition.animateFloat(
            initialValue = 0.9f, targetValue = 0.4f,
            animationSpec = infiniteRepeatable(tween(380, easing = LinearEasing), RepeatMode.Reverse),
            label = "w2"
        )
        wave3 = infiniteTransition.animateFloat(
            initialValue = 0.4f, targetValue = 0.85f,
            animationSpec = infiniteRepeatable(tween(520, easing = LinearEasing), RepeatMode.Reverse),
            label = "w3"
        )
    } else {
        // 关闭动效 / 未录音：三条波形钉在中位，形态与动画开启时一致，不会"卡在某一帧"
        val flat = remember { mutableStateOf(0.65f) }
        wave1 = flat
        wave2 = flat
        wave3 = flat
    }

    Canvas(modifier = modifier.size(13.dp, 13.dp)) {
        val barWidth = 1.8.dp.toPx()
        val spacing = size.width / 4f
        val centerY = size.height / 2f

        val h1 = if (isRecording) size.height * (0.35f + 0.65f * wave1.value) else size.height * 0.45f
        val h2 = if (isRecording) size.height * (0.45f + 0.55f * wave2.value) else size.height * 0.90f
        val h3 = if (isRecording) size.height * (0.35f + 0.65f * wave3.value) else size.height * 0.45f

        drawLine(
            color = tint,
            start = Offset(spacing * 1, centerY - h1 / 2),
            end = Offset(spacing * 1, centerY + h1 / 2),
            strokeWidth = barWidth,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(spacing * 2, centerY - h2 / 2),
            end = Offset(spacing * 2, centerY + h2 / 2),
            strokeWidth = barWidth,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(spacing * 3, centerY - h3 / 2),
            end = Offset(spacing * 3, centerY + h3 / 2),
            strokeWidth = barWidth,
            cap = StrokeCap.Round
        )
    }
}

/**
 * 极简模型分层图标 (对应模型切换)
 */
@Composable
fun MinimalistLayersIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(18.dp)) {
        val stroke = 1.5.dp.toPx()
        val r = 2.dp.toPx()
        for (index in 0..2) {
            val y = center.y + (index - 1) * 5.dp.toPx()
            val x = size.width * if (index == 1) 0.68f else 0.32f
            drawLine(tint, Offset(stroke, y), Offset(x - r, y), stroke, StrokeCap.Round)
            drawLine(tint, Offset(x + r, y), Offset(size.width - stroke, y), stroke, StrokeCap.Round)
            drawCircle(tint, r, Offset(x, y), style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
        }
    }
}

/**
 * 审批文案的资源映射：等级标题、滑块提示与操作词都以资源 id 返回，
 * 让 [ApprovalTone]/[ApprovalSliderLogic] 里原本写死的中文随系统语言切换。
 */
internal object ApprovalTextRes {
    /** 风险等级 -> 审批页标题：中风险只提示确认，高与致命共用高风险标题。 */
    @StringRes
    fun headlineResOf(level: RiskLevel): Int = when (level) {
        RiskLevel.LOW -> R.string.ui_approval_headline_low
        RiskLevel.MEDIUM -> R.string.ui_approval_headline_confirm
        RiskLevel.HIGH, RiskLevel.CRITICAL -> R.string.ui_approval_headline_high
    }

    /** 胶囊内左侧提示：锁定倒计时优先，其次在"点拒绝 · 左滑放行 / 松开即放行"之间切换。 */
    @StringRes
    fun sliderLabelResOf(progress: Float, isLocked: Boolean): Int = when {
        isLocked -> R.string.ui_approval_locked
        progress < ApprovalSliderLogic.LABEL_SWITCH_PROGRESS -> R.string.ui_approval_slider_hint
        else -> R.string.ui_approval_release_to_allow
    }

    /** 正中操作词：过半前是"点击拒绝"，过半后是"放行"。 */
    @StringRes
    fun actionLabelResOf(progress: Float): Int =
        if (progress < ApprovalSliderLogic.LABEL_SWITCH_PROGRESS) R.string.ui_approval_reject_tap
        else R.string.ui_approval_allow
}
