package com.example.myapplication.presentation.ui.chat

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.State
import com.example.myapplication.agent.ApprovalVisualState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.core.content.ContextCompat
import com.example.myapplication.R
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ImageAttachmentProcessor
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.agent.remote.ConsoleChatInbox
import com.example.myapplication.presentation.ApprovalCollapseDurationMs
import com.example.myapplication.presentation.ApprovalTone
import com.example.myapplication.presentation.ChatViewModel
import com.example.myapplication.presentation.deriveBottomBlockMode
import com.example.myapplication.presentation.ExternalPrompt
import com.example.myapplication.presentation.ModelCycle
import com.example.myapplication.presentation.SESSION_SAVE_FAILED_HINT
import com.example.myapplication.presentation.ui.BarPresence
import com.example.myapplication.presentation.ui.BottomBarCollapseGate
import com.example.myapplication.presentation.ui.BottomBarMode
import com.example.myapplication.presentation.ui.BottomBarPresence
import com.example.myapplication.presentation.ui.PresenceEvent
import com.example.myapplication.presentation.ui.PresencePolicy
import com.example.myapplication.presentation.ui.PresenceState
import com.example.myapplication.presentation.ui.ApprovalBlockHeight
import com.example.myapplication.presentation.ui.RenderableConversationItem
import com.example.myapplication.presentation.ui.CollapsedStripHeight
import com.example.myapplication.presentation.ui.IdleBlockHeight
import com.example.myapplication.presentation.ui.BottomInteractiveBlock
import com.example.myapplication.presentation.ui.M3eMotionRole
import com.example.myapplication.presentation.ui.M3eMotionRouting
import com.example.myapplication.presentation.ui.ConversationGrouping
import com.example.myapplication.presentation.ui.SessionDrawer
import com.example.myapplication.presentation.ui.TopClockBar
import com.example.myapplication.presentation.ui.UnifiedMatrixCanvas
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.settings.motionSpec
import com.example.myapplication.presentation.ui.VoiceListeningOverlay
import com.example.myapplication.presentation.ui.components.Tone
import com.example.myapplication.presentation.ui.components.WearBanner
import com.example.myapplication.presentation.ui.theme.Wear
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import com.example.myapplication.voice.AsrProviderId
import com.example.myapplication.voice.VoiceInputManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/** 用户主动滚动（拖拽/表冠）后，镜头暂停这么久再继续跟随，避免和手指抢。 */
private const val CameraPauseAfterUserScrollMs = 1200L

/** 让位状态机的空闲探测间隔：250ms 足以判出 2000ms 的停顿，又不让主线程一直醒着。 */
private const val BottomBarPresenceIdlePollMs = 250L

/**
 * 变淡 / 回亮的过渡时长。
 *
 * 直接从 1.0 切到 0.55 是一帧跳变，看起来是"闪一下"而不是"变淡"；
 * 280ms 足够看出渐变，又短到不会和后续的收起动画撞在一起。
 */
private const val BottomBarPresenceFadeMs = 280

/**
 * 让位状态机的滚动续投节拍（毫秒）。
 *
 * 触摸拖动期间 isScrollInProgress 只翻转一次，投递必须按节拍续，否则一次长按拖动累计恒为 0；
 * 80ms 约等于 12Hz，既够平滑地累加"滚了多久"，又不会让主线程每帧醒一次。
 */
private const val BottomBarPresenceScrollTickMs = 80L

/** 审批态对话列表的残留不透明度：退到 35%，仍能辨认"这些内容还没走"。 */
private const val ApprovalListAlpha = 0.35f

/** 列表图层的模糊半径（px）：只糊列表、不糊点阵，密度 2.0 下约 4dp 的轻微虚化。 */
private const val ApprovalListBlurRadiusPx = 8f

/** 底栏底距：复用 WingContainerTransformMath.BottomInsetDp（18dp，避开 192dp 圆屏底部窄弦裁切）。 */
private val BottomBarBottomInset = WingContainerTransformMath.BottomInsetDp

/** 底栏在 ChatScreen 里的可保存状态键：输入弹窗期间它整块退场，重挂载时靠这个键还原两翼展开态。 */
private const val BottomBlockStateKey = "chat_bottom_block"

/** 主屏交互隔离契约：任何全屏模态或审批沉浸在场时，禁用主列表用户滚动。 */
internal object ChatModalIsolation {
    fun isConversationScrollEnabled(
        isDraftOpen: Boolean,
        isSessionDrawerOpen: Boolean,
        isApprovalFocus: Boolean,
    ): Boolean = !isDraftOpen && !isSessionDrawerOpen && !isApprovalFocus
}

/**
 * 聊天主界面：只读 [ChatViewModel.uiState] 并回调 ViewModel，不再自己持有会话/执行/审批状态。
 * 动画、焦点、镜头与弹窗入场留在这一层——它们属于"看上去怎么动"，不属于业务状态。
 */
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    preferences: AgentPreferences,
    voiceInputManager: VoiceInputManager,
    liveSpacingDp: Float,
    onOpenSettings: () -> Unit,
    /** R2-1 空态入口的深跳动作：进设置页连接分区（「配置连接」入口与问候卡警示微行共用）。 */
    onOpenConnectionSettings: () -> Unit = {},
    externalPrompt: ExternalPrompt? = null,
    onClearExternalPrompt: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by viewModel.uiState.collectAsState()

    // 动画特效总开关（唯一真值来自 AgentPreferences，由 WearAgentApp 注入）：
    // 关掉后点阵整块不参与组合、激荡进度恒为 -1（没有波），底栏与审批的弹性由各组件自己降级
    val animationsEnabled = LocalAnimationsEnabled.current

    // 底栏激荡波纹：每一轮被接受的新执行播一次 (纯白微晶光波)
    val shockwaveAnim = remember { Animatable(-1f) }

    // 主键按压 → 点阵被顶开的幅度：底栏只上报布尔的按下/抬起，弹簧在这里把它驱动成 0..1。
    // 按下瞬间是 0（点阵与静息逐像素相同），随后 ~150ms 弹到位；松开同一条弹簧回 0，不留残影。
    var isOrbPressed by remember { mutableStateOf(false) }
    val orbPressAnim = remember { Animatable(0f) }
    LaunchedEffect(isOrbPressed) {
        orbPressAnim.animateTo(
            targetValue = if (isOrbPressed) 1f else 0f,
            // 与主键自身的压下手感同一组参数：点阵和键是同一个动作的两个面。
            // P-M3E M1 分流：点阵顶开是**位移**不是 scale（径向推开点，不改任何尺寸），
            // 属品牌弹性时刻 —— 吃 expressive 空间档（0.75/350，M0 javap），允许过冲。
            animationSpec = motionSpec(
                animationsEnabled,
                M3eMotionRouting.springFor(M3eMotionRole.ElasticDisplacement)
            )
        )
    }
    val conversationItems = remember(state.blocks) {
        ConversationGrouping.groupBlocks(state.blocks)
    }

    // ================= 空态引导判定（EmptyStatePolicy，唯一判定来源，R2-1） =================
    val apiKeySet = preferences.apiKey.isNotBlank()
    val emptyStateGuidance = EmptyStatePolicy.resolve(conversationItems, apiKeySet)

    // 用 ViewModel 保存的位置初始化：空态且未保存位置时锚定第 0 项（问候卡）避免被末尾入口顶出屏顶
    val rawInitialIndex = EmptyStatePolicy.initialCenterItemIndex(
        savedIndex = viewModel.savedCenterItemIndex,
        guidance = emptyStateGuidance
    )
    val initialAnchorIndex = rawInitialIndex.coerceIn(0, (conversationItems.size - 1).coerceAtLeast(0))
    val listState = rememberTransformingLazyColumnState(
        initialAnchorItemIndex = initialAnchorIndex,
        initialAnchorItemScrollOffset = if (rawInitialIndex == initialAnchorIndex) {
            viewModel.savedCenterItemScrollOffset
        } else {
            0
        }
    )
    val mainFocusRequester = remember { FocusRequester() }

    val isApprovalFocus = state.isApprovalFocus

    // 列表退场渐变：审批态 1f -> 35%，与遮罩同一条 180ms 曲线，不做硬切
    val listAlpha by animateFloatAsState(
        targetValue = if (isApprovalFocus) ApprovalListAlpha else 1f,
        animationSpec = Wear.Motion.base(),
        label = "conversationListAlpha"
    )

    // 模糊效果只建一次：图形层每帧都会跑 lambda，不能在里面反复 new RenderEffect。
    // 这里在建 ChatScreen 首帧就把 BlurEffect 值对象建好；真正挂到列表图层上仍是审批那一帧，
    // 因此页面里另有一个 1×1 的预热节点（见下方"模糊层预热"）把同参数的效果也先建一遍。
    val listBlurEffect = remember {
        BlurEffect(ApprovalListBlurRadiusPx, ApprovalListBlurRadiusPx, TileMode.Clamp)
    }

    // 放行塌缩：先播 220ms 塌缩动画，动画走完 ViewModel 才把结论交回 Agent
    val approvalCollapse = remember { Animatable(0f) }
    LaunchedEffect(state.pendingApproval) {
        // 新一轮审批从完整态开始：上一轮放行留下的塌缩进度必须归零
        if (state.pendingApproval != null) approvalCollapse.snapTo(0f)
    }
    LaunchedEffect(state.isApprovalCollapsing) {
        if (state.isApprovalCollapsing) {
            approvalCollapse.animateTo(1f, tween(ApprovalCollapseDurationMs))
        }
    }

    // 审批弹出的瞬间给一次触觉反馈：全屏接管需要腕上的一记"咔"
    LaunchedEffect(state.pendingApproval) {
        if (state.pendingApproval != null) {
            context.getSystemService(Vibrator::class.java)?.let { vib ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    vib.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
                }
            }
        }
    }

    // 水波纹自底栏向中心扩散激荡：每一次被接受的执行都在这里起波，入口（键盘/语音/外部 intent）无需各自实现
    LaunchedEffect(state.isExecuting, animationsEnabled) {
        if (state.isExecuting && animationsEnabled) {
            shockwaveAnim.snapTo(0f)
            shockwaveAnim.animateTo(1f, tween(360, easing = LinearEasing))
        }
    }

    // 表冠只有在列表节点持有焦点时才收得到 rotary 事件：首帧、抽屉/输入弹窗/审批浮层关闭、
    // 从设置页返回（整页重组）都要重新抢一次焦点。请求必须排到下一帧 —— 首帧里节点还没挂上树，
    // 直接 requestFocus() 会落到未初始化的 requester 上（真表上表现为表冠彻底没反应）。
    LaunchedEffect(state.isSessionDrawerOpen, state.draft.isOpen, isApprovalFocus) {
        if (state.isSessionDrawerOpen || state.draft.isOpen || isApprovalFocus) return@LaunchedEffect
        withFrameNanos { }
        runCatching { mainFocusRequester.requestFocus() }
    }

    var launchVoiceInputAction by remember { mutableStateOf<() -> Unit>({}) }

    val speechInputLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spokenText = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spokenText.isNullOrBlank()) {
                viewModel.triggerAgent(spokenText)
            }
        }
    }

    val handlePickedImageUri: (Uri?) -> Unit = { uri ->
        if (uri != null) {
            scope.launch {
                ImageAttachmentProcessor.loadAndCompress(context, uri)
                    .onSuccess { dataUrl -> viewModel.addDraftImage(dataUrl) }
                    .onFailure { viewModel.showNotice(R.string.ui_image_load_failed, isError = true) }
            }
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
        onResult = handlePickedImageUri
    )

    val getContentImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
        onResult = handlePickedImageUri
    )

    var showAttachmentPicker by remember { mutableStateOf(false) }
    LaunchedEffect(state.draft.isOpen) {
        if (!state.draft.isOpen) showAttachmentPicker = false
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            launchVoiceInputAction()
        }
    }

    // 管理页自己按层处理返回，避免两个回调同时持有关闭逻辑。
    BackHandler(enabled = isApprovalFocus) {
        viewModel.rejectPending()
    }

    val recognizerPrompt = stringResource(R.string.wearchat_recognizer_prompt)

    DisposableEffect(Unit) {
        fun launchVoiceInput() {
            val hasPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPerm) {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }

            val asr = preferences.asrSettings()
            if (asr.enabled && asr.providerId == AsrProviderId.BAIDU && asr.hasBaiduCredentials) {
                voiceInputManager.startThirdPartyListening(asr)
                return
            }

            val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PROMPT, recognizerPrompt)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            val activities = context.packageManager.queryIntentActivities(speechIntent, 0)
            if (activities.isNotEmpty()) {
                try {
                    speechInputLauncher.launch(speechIntent)
                    return
                } catch (e: Exception) {
                    // 回退到应用内录音
                }
            }
            voiceInputManager.startListening()
        }
        launchVoiceInputAction = { launchVoiceInput() }

        onDispose { }
    }

    // emptyStateGuidance 已在 listState 前算好；入场队列如下：

    // ================= 消息入场判定（MessageEntranceState，唯一判定来源） =================
    // 冷启动/翻历史会话恢复出的整份历史按"旧消息"渲染，一条都不入场；
    // 只有基线之后新出现的条目 key（用户消息 = block id，助手回合 = 首块 id）进入入场队列。
    // 会话切换换一整套 key：key(...) 丢弃旧的 saveable 判定状态、对新一轮历史重开基线，
    // 避免恢复会话时全部条目被误判成新消息集体弹出。
    // 旋转/滚动回收的"只播一次"由 AnimatedMessageCard 的 saveable 一次性标记保证，判定层只管谁算新。
    val entrancePendingKeys = key(state.activeSessionId) {
        val entranceState = rememberSaveable(stateSaver = MessageEntranceState.Saver) {
            mutableStateOf(MessageEntranceState.initial())
        }
        val currentKeys = remember(conversationItems) { conversationItems.map { itemKeyOf(it) } }
        val nextEntranceState = remember(currentKeys, entranceState.value) {
            entranceState.value.observe(currentKeys)
        }
        SideEffect {
            if (entranceState.value != nextEntranceState) entranceState.value = nextEntranceState
        }
        nextEntranceState.entrancePendingKeys
    }

    // ================= 底栏形态与收展进度（镜头要读，必须声明在镜头循环之前）=================
    // 底栏形态存在 ViewModel 里：切到设置再回来时不会重置成展开（否则会弹一下）
    val bottomBarMode by viewModel.bottomBarMode.collectAsState()
    // ★ 唯一收展进度：1 = 完整主键，0 = 贴边弧条。
    // 主球的形状（圆 ↔ 与屏幕同心的弧）全部由它插值 —— 一条时间线、一个连续形变。
    val collapseProgress = remember { Animatable(1f) }
    // 收展进度只以**稳定 lambda** 下传：底栏在绘制/布局阶段调用它，组合期不读。
    // 旧实现把 .value 在组合期读出来当 Float 传下去，这条动画的每一帧都会让
    // ChatScreen → BottomInteractiveBlock → MetaballLayer/主球/热区整棵重组
    // （真机"展开/收起有点小卡"的结构性根因，见 BottomBarCollapseProgressReadPhaseGuardTest）。
    val collapseProgressFor: () -> Float = remember { { collapseProgress.value } }
    // 两翼是否仍在场（展开或飞行中）：整簇必须等它们先融合回主球，才允许收成贴边弧条。
    // 否则主球先缩没，两颗深色翼盘悬在半空再凭空消失 —— 真机上就是"白按钮收回去却剩两颗黑按钮"。
    var wingsBusy by remember { mutableStateOf(false) }
    LaunchedEffect(bottomBarMode, wingsBusy) {
        if (bottomBarMode == BottomBarMode.Collapsed && wingsBusy) return@LaunchedEffect
        collapseProgress.animateTo(
            targetValue = if (bottomBarMode == BottomBarMode.Collapsed) 0f else 1f,
            // P-M3E M1 分流：这条时间线同时驱动主键宽高/圆角（scale 路径），必须锁稳不过冲 ——
            // 走 DimensionalScale（damping 1.0 + expressive 效果档刚度 500，决策表 M3eMotionRouting；
            // 硬约束依据 WearTokens.kt:104，M0 javap 效果档 = spring(1.0/500)）。
            // 旧的 0.62 阻尼弹性在这里会被 scale 路径禁掉；颜色/alpha/描边分量的弹性
            // 在弧条插值曲线（CurvedBottomHandleMath）与 OrbEdgeHighlight 里表达。
            animationSpec = motionSpec(
                animationsEnabled,
                M3eMotionRouting.springFor(M3eMotionRole.DimensionalScale)
            )
        )
    }

    // 已移除强制追焦的 ScrollFollow 阅读镜头循环：滚动完全归还用户手势与表冠，避免输入与阅读抢焦点
    val activeTurnKey = remember(conversationItems) {
        conversationItems.lastOrNull { it is RenderableConversationItem.AssistantTurn }?.let { itemKeyOf(it) }
    }


    // ================= 底栏形态的唯一写入口 =================
    // 形态（闲置 / 录音 / 停止 / 审批）由 state.deriveBottomBlockMode() 这一个纯函数派生
    // （审批 > 录音 > 执行中 > 空闲）；这里只管"收 / 展"这一维。
    // 全文件只有这一个函数能写底栏形态：以前五处各自 set，后写者覆盖先写者，
    // collapseProgress 被来回拉扯 —— 用户看到的就是"点过按钮之后状态混乱"。
    fun applyBarMode(next: BottomBarMode) {
        if (bottomBarMode != next) viewModel.setBottomBarMode(next)
    }

    // 协程/绘制期读的"当前形态"：两条收起理由（旧闸与本状态机）都会改它，
    // 变淡判定与滚动判定读的都是这个最新值，不是组合期捕获的旧值。
    val barModeNow by rememberUpdatedState(bottomBarMode)

    // ================= 底栏三段式让位（纯状态机接线）=================
    // 主人口径：常亮 → 滚约 0.3s 轻微变淡 → 累计滚约 3s 收成小白条；点一下小白条就展开，本轮不再自动收。
    // 阈值、累计、接管全部在 BottomBarPresence（纯函数、毫秒级单测覆盖），这里只负责把六个真实输入接上：
    //   Scroll ← 用户滚动收集器 / Idle ← 空闲探测 / TurnStart ← 新一轮
    //   ReachedBottom ← 内容结尾可见 / Forced ← 强制态 / TapStrip ← 轻触收起态小白条。
    // AutoCollapse（新对话后压根没滚也自动收起）是下一轮的扩展点，本轮不接线。
    //
    // presence 只以 MutableState 持有、**组合期一次都不读**：每投一格 Scroll 都会改写它，
    // 组合期读一次就等于整棵 ChatScreen 每次滚动重组一遍（和 collapseProgress 同一条规矩）。
    // 变淡走绘制期读取器下传，形态切换走 snapshotFlow（在组合外读快照）。
    // 节奏参数只有这一份（0.3s 变淡 / 3s 收起 / 2s 清零）：宿主读它来决定空闲探测何时到点，
    // 阈值本身仍由 reducer 判定，界面不自己比大小。
    val presencePolicy = remember { PresencePolicy() }
    val presence = remember { mutableStateOf(PresenceState()) }
    fun dispatchPresence(event: PresenceEvent) {
        presence.value = BottomBarPresence.reduce(presence.value, event, presencePolicy)
    }
    // 整簇变淡的唯一出口：稳定 lambda，绘制期才读。
    // 收起态一律不淡 —— 只管 presence 自己收起的会漏掉旧闸（轮末自动收）收起的那一半场景：
    // 那时 presence 还是 Expanded 且累计刚过 300ms，贴边小白条会被画成半透明，看着像没画上去。
    //
    // 组合期只读「目标值」：它只在阈值翻转时变，不是逐帧值。
    val presenceTargetAlpha = if (barModeNow == BottomBarMode.Collapsed) 1f else presence.value.alpha
    // 变淡必须有过渡：直接把 1.0 与 0.55 来回切是一帧跳变，屏幕上就是"啪"地闪一下。
    // 主人 2026-12-12 的口径是「慢慢变淡」，所以这里挂一条短过渡，绘制期读动画后的值。
    val presenceAlphaAnim = animateFloatAsState(
        targetValue = presenceTargetAlpha,
        animationSpec = tween(durationMillis = if (animationsEnabled) BottomBarPresenceFadeMs else 0),
        label = "presenceFade",
    )
    val presenceAlphaFor: () -> Float = remember {
        { presenceAlphaAnim.value }
    }

    // 形态切换：收起态 → 贴边小白条；展开态（轻触 / 到底 / 新回合 / 强制态）→ 完整主键。
    // 这是叠加在旧闸之上的第二条收起理由：旧闸（轮末自动收）全部保留，两条都写同一个唯一入口。
    // drop(1)：首帧的 Expanded 只是初值、不是一次形态变化 —— 拿它去 apply 会把切屏前存进
    // ViewModel 的收起态顶回展开（从设置页回来会弹一下）。
    LaunchedEffect(presence) {
        snapshotFlow { presence.value.presence }
            .distinctUntilChanged()
            .drop(1)
            .collect { next ->
                when (next) {
                    BarPresence.Collapsed -> applyBarMode(BottomBarMode.Collapsed)
                    BarPresence.Expanded -> applyBarMode(BottomBarMode.Expanded)
                }
            }
    }

    // 空闲探测：状态机判断"停顿是否超过 idleResetMs"的唯一时钟。表冠一格一格转（一格几十毫秒、
    // 换格间隙一两百毫秒），没有主动探测就永远判不出"人已经停了"：累计会卡在中间值、alpha 停在
    // 55% 回不到常亮。有累计才转；清零或用户接管后挂起等状态变化 —— 没有累计时不空转。
    //
    // 采样节奏 250ms，但**只在"停顿已经越过 idleResetMs"的那一刻才真的投 Idle**：
    // reducer 的短停顿分支会把观测点前移（onIdle 的"只是换格间隙"分支：lastScrollAtMs = atMs）。
    // 每 250ms 盲投一次，观测点就被探测自己一路推着走，2001ms 的停顿永远量不出来 ——
    // 那样 alpha 会永久停在 55%、累计也永不归零（"停顿超过 2s 清零"这条契约在真机上等于没接）。
    // 到点判据取自状态里自己的 lastScrollAtMs 与 policy，界面不另写一份阈值。
    LaunchedEffect(presence) {
        while (isActive) {
            snapshotFlow { presence.value.scrolledMs > 0L && !presence.value.userTookOver }
                .first { it }
            while (isActive) {
                val current = presence.value
                if (current.scrolledMs <= 0L || current.userTookOver) break
                val now = SystemClock.uptimeMillis()
                val dueInMs = current.lastScrollAtMs + presencePolicy.idleResetMs + 1 - now
                if (dueInMs > 0L) {
                    // 没到"停顿越线"的时刻：按采样节奏睡，滚动会把 lastScrollAtMs 顺手推后
                    delay(minOf(dueInMs, BottomBarPresenceIdlePollMs))
                } else {
                    dispatchPresence(PresenceEvent.Idle(now))
                }
            }
        }
    }

    // ================= 自动收起的闸（纯状态机）=================
    // 规则：自动收起只在本轮对话刚开始、用户滚动时生效；用户一旦主动收起或主动展开过，
    // 直到下一轮对话开始之前底栏都不再自己动。
    var collapseGate by remember { mutableStateOf(BottomBarCollapseGate.State()) }
    // "刚开始"的窗口长度沿用设置项 bottom_bar_auto_hide_ms（1~8 秒）
    val autoHideMs = remember { AgentPreferences(context).bottomBarAutoHideMs }
    val forceExpandedNow by rememberUpdatedState(state.isBottomBarForceExpanded)
    val itemCountNow by rememberUpdatedState(conversationItems.size)

    val bottomBarForceExpanded = state.isBottomBarForceExpanded
    // 进入强制态（执行/审批/录音/弹窗/抽屉）立即展开并锁住，离开强制态不自动收起
    LaunchedEffect(bottomBarForceExpanded) {
        if (bottomBarForceExpanded) {
            // 强制态同时通知让位状态机：形态被锁成强制时 alpha 必须回到 1.0、累计清零（接管标记不动）。
            // 按"强制态翻转"投一次，不在逐帧/逐滚动路径上。
            dispatchPresence(PresenceEvent.Forced(SystemClock.uptimeMillis()))
            applyBarMode(BottomBarMode.Expanded)
        }
    }

    // 用户自己把列表滚走了：这是"追加后要不要跟随"唯一的用户意愿来源。
    // 只有用户手势（拖拽 / 表冠，同一把 scroll 互斥锁）会把 isScrollInProgress 置真；
    // 跟随走的是 requestScrollToItem（测量期的索引请求），不进互斥锁，所以不会被误判成用户。
    var userScrolledAway by remember { mutableStateOf(false) }
    // 用户滚动的唯一上报口：拖拽与表冠同源 —— 官方 RotaryScrollLogic 也在同一把 scroll 互斥锁里驱动，
    // 两者都会把 isScrollInProgress 置真；镜头自己走 dispatchRawDelta 不会置真，所以这里只认用户。
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .filter { it }
            .collect {
                userScrolledAway = true
                val now = SystemClock.uptimeMillis()
                // 旧闸（轮末自动收）只关心"用户滚过一次"，一次手势投一次即可。
                val outcome = BottomBarCollapseGate.onUserScroll(
                    mode = barModeNow,
                    state = collapseGate,
                    nowMs = now,
                    atBottom = isContentEndVisible(listState, itemCountNow),
                    forceExpanded = forceExpandedNow,
                    delayMs = autoHideMs
                )
                collapseGate = outcome.state
                applyBarMode(outcome.mode)
                // 让位状态机要的是"滚了多久"，不是"滚过几次"。
                // isScrollInProgress 在按住拖动期间只翻转一次（按下那一帧），若这里只投一次 Scroll，
                // 一次长按拖动累计恒为 0ms —— 变淡与 3 秒收起在手指上永远不触发（表冠一格一个事件，不受影响）。
                // 所以滚动进行中按 80ms 节拍续投；松手/惯性结束后循环自己退出。
                // 拖拽与表冠仍然共用这一个来源（同一把 scroll 互斥锁），不另起第二个：
                // 同一次滚动被算两遍时间差，累计会翻倍，"3 秒收起"提前一半发生。
                while (listState.isScrollInProgress) {
                    dispatchPresence(PresenceEvent.Scroll(SystemClock.uptimeMillis()))
                    delay(BottomBarPresenceScrollTickMs)
                }
            }
    }

    // 兜底：惯性甩动到底部时，isScrollInProgress 可能已经变 false 才耗尽动量，
    // 上面那次滚动判断会漏掉 → 这里直接盯"内容结尾是否已进入可视区"的翻转。
    LaunchedEffect(listState, conversationItems.size) {
        snapshotFlow { isContentEndVisible(listState, conversationItems.size) }
            .filter { visible -> visible }
            .collect {
                // 滚到最新消息处：收起态必须自己展开 —— 收起不能是要额外操作才能退出的死状态。
                dispatchPresence(PresenceEvent.ReachedBottom(SystemClock.uptimeMillis()))
                val outcome = BottomBarCollapseGate.onContentEndVisible(barModeNow, collapseGate)
                collapseGate = outcome.state
                applyBarMode(outcome.mode)
            }
    }

    // ================= 阅读镜头：追加后跟随（判据只有 ConversationFollowPolicy 一个）=================
    // 老缺陷（docs/SESSION-2026-12-08-315.md §3.2）：失败提示是列表末尾的独立 item，追加后列表不跟，
    // 它落在视口外，主人永远看不到"为什么失败"。旧实现的逐帧追焦已被 Ui60FpsMotionAuditTest 钉死为必须移除
    // （它每帧重算目标、和手势抢方向），所以这里只做**一次索引请求**：追加发生的那一帧之后把最新一条
    // 请求到锚点（下一帧 measure 生效），没有循环、没有速度曲线、没有和手势抢锁。
    val errorBannerVisible = !state.agentState.errorMessage.isNullOrBlank()
    // 失败提示也算一条：它是 LazyColumn 末尾的 item{}，只盯 items.size 的触发器根本不会响。
    val listContentItemCount = ConversationFollowPolicy.listItemCount(
        itemCount = conversationItems.size,
        errorBannerVisible = errorBannerVisible
    )
    // 回到"看到结尾"就解除让路：用户自己滑回底部、或跟随把结尾送进可视区，都算回来。
    val listContentItemCountNow by rememberUpdatedState(listContentItemCount)
    LaunchedEffect(listState) {
        snapshotFlow { isContentEndVisible(listState, listContentItemCountNow) }
            .filter { visible -> visible }
            .collect { userScrolledAway = false }
    }
    var followedContentItemCount by remember { mutableStateOf(listContentItemCount) }
    LaunchedEffect(listContentItemCount) {
        val previous = followedContentItemCount
        followedContentItemCount = listContentItemCount
        val follow = ConversationFollowPolicy.shouldFollow(
            previousItemCount = previous,
            currentItemCount = listContentItemCount,
            userScrolledAway = userScrolledAway,
            // 判据读的是**追加前**的贴底状态：新条目刚追加时它落在视口外，读"现在"必然得到 false，
            // 跟随就会被自己的判据掐死（315 文档记的"先有鸡还是先有蛋"）。
            // isContentEndVisible 按旧条目数求值就够了：新条目还没进可视区，不在 visibleItems 里，
            // 最后一条可见条目仍是追加前那条，它当时贴底 → true。
            atBottomBeforeAppend = isContentEndVisible(listState, previous),
            streaming = state.isExecuting
        )
        if (!follow) return@LaunchedEffect
        listState.requestScrollToItem(listContentItemCount - 1)
    }

    // 新一轮对话到达：自动收起的闸重新上膛（本轮"刚开始"的窗口从这里起算）
    LaunchedEffect(activeTurnKey) {
        val key = activeTurnKey ?: return@LaunchedEffect
        if (!viewModel.claimAutoCollapseTurn(key)) return@LaunchedEffect
        val now = SystemClock.uptimeMillis()
        // 让位状态机同样认"新一轮"：清零累计、回到常亮、解除上一轮的接管。
        // 只在 claim 成功时投一次：重进界面（切设置再回来）同一个 turnKey 会让这个 effect 重跑，
        // 那时再投一次就等于把用户手动收起的底栏又顶开。
        dispatchPresence(PresenceEvent.TurnStart(now))
        collapseGate = BottomBarCollapseGate.onTurnStart(collapseGate, now)
    }

    // 外部 intent prompt：进入主界面且空闲时触发一次，随后回清并记录序号防止重组重放
    LaunchedEffect(externalPrompt, state.isExecuting) {
        if (viewModel.consumeExternalPrompt(externalPrompt)) {
            onClearExternalPrompt()
        }
    }

    LaunchedEffect(Unit) {
        voiceInputManager.onListeningStateChanged = { listening ->
            viewModel.onVoiceListeningChanged(listening)
        }
        voiceInputManager.onSpeechPartial = { partial -> viewModel.onVoicePartial(partial) }
        voiceInputManager.onSpeechResult = { recognizedText ->
            viewModel.onVoiceResult(recognizedText)
        }
        voiceInputManager.onSpeechError = { rawMessage ->
            viewModel.onVoiceError(rawMessage)
        }
    }

    // 持续把当前锚点位置写回 ViewModel：切屏前就有最新值可恢复
    LaunchedEffect(listState) {
        // 用 Long 把 (index, offset) 编成单值：滚动时每帧都会求值，Pair 分配是实打实的垃圾
        snapshotFlow { (listState.anchorItemIndex.toLong() shl 32) or (listState.anchorItemScrollOffset.toLong() and 0xFFFFFFFFL) }
            .collect { packed ->
                viewModel.saveListPosition(
                    centerItemIndex = (packed shr 32).toInt(),
                    centerItemScrollOffset = packed.toInt()
                )
            }
    }



    // 点阵常驻做空间底（低对比），审批态让位给遮罩（见下方 isApprovalFocus 判断）。
    // 曾经算过一个 matrixActive 想只在活动态显示，但那个变量从未被消费 —— 已删除，
    // 免得注释和行为对不上。

    WearMaterialTheme {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Wear.Palette.Bg)
    ) {
        // ================= 1. 全局唯一点阵坐标系 (仅活动状态可见) =================
        // 审批弹层的首帧最贵：全屏遮罩组合 + 模糊层 + 点阵切到审批绘制路径（红瀑）三件事同时发生。
        // 审批期间点阵直接让位成纯色底，把首帧的绘制预算全部留给遮罩，弹出不再卡一下。
        // 点阵常驻：滚动期间不再冻结。曾试过 isScrollInProgress 门控，实测 janky 只从
        // 69.8% 降到 66.3%（收益边际），但滚动时背景突然静止再接上，观感比省下的那点帧更差。
        if (animationsEnabled && !isApprovalFocus) {
            ChatMatrix(
                approval = state.agentState.approvalVisualState,
                thinking = state.isThinkingActive,
                recording = state.isRecordingVoice,
                shockwave = shockwaveAnim.asState(),
                press = orbPressAnim.asState(),
                spacing = liveSpacingDp,
                approvalProgress = state.approvalProgress,
            )
        } else {
            // 关闭动效：呼吸、冲击波、审批红瀑、完工掠影全部随点阵一起消失，
            // 只留底板纯色（不使用静态点阵，避免"最后一个呼吸相位"被当成常驻状态留在屏上）
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Wear.Palette.Bg)
            )
        }

        // ================= 1.5 模糊层预热 =================
        // 审批那一帧如果要同时建 RenderEffect，成本会叠在"遮罩组合 + 文案浮起"上，真表上就是一次闪切。
        // 用一个 1×1 的透明节点在页面首帧就把同参数效果建一次，审批时只剩"挂到列表图层"这一步。
        Box(
            modifier = Modifier
                .size(1.dp)
                .graphicsLayer {
                    renderEffect = listBlurEffect
                    alpha = 0.01f
                }
        )

        // ================= 2. 文字与卡片一体联动滚动流 (M3 圆屏标准：边缘缩小淡出，不做整块抹除) =================
        ConversationList(
            items = conversationItems,
            listState = listState,
            focusRequester = mainFocusRequester,
            listAlpha = listAlpha,
            isApprovalFocus = isApprovalFocus,
            listBlurEffect = listBlurEffect,
            errorMessage = state.agentState.errorMessage,
            isStreamingBurst = state.isStreamingBurst,
            approvalVisualState = state.agentState.approvalVisualState,
            expandedCapsules = state.expandedCapsules,
            compactMode = state.compactMode,
            entrancePendingKeys = entrancePendingKeys,
            emptyStateGuidance = emptyStateGuidance,
            onConfigureConnection = onOpenConnectionSettings,
            onOpenEmptyStateSettings = onOpenSettings,
            userScrollEnabled = ChatModalIsolation.isConversationScrollEnabled(
                isDraftOpen = state.draft.isOpen,
                isSessionDrawerOpen = state.isSessionDrawerOpen,
                isApprovalFocus = isApprovalFocus
            ),
            onToggleCapsule = { key -> viewModel.toggleCapsule(key) }
        )

        // ================= 3. 顶部弧形微晶时间 (遵循穿戴纯净规范，不再常驻会话胶囊) =================
        // 曲线坐标系取整屏圆形；绘制在内容列表之后，正文从时钟下方穿过时只被轻微压暗，不会被抹掉。
        // 审批态由居中文字浮层接管，文字顶边会扫到弧形时钟字形，
        // 因此审批期间隐藏时钟：沉浸要的是干净，而不是留下一条状态栏残影。
        if (!isApprovalFocus) {
            // 时间状态由时钟自己持有：避免每秒让整棵 ChatScreen 重组
            TopClockBar(modifier = Modifier.fillMaxSize())
        }

        // ================= 3.5 审批浮层：没有卡片也没有描边，文字浮在径向暗晕之上 =================
        ApprovalFloatingLayer(
            visible = isApprovalFocus,
            toolName = state.pendingApproval?.toolName.orEmpty(),
            risk = state.pendingApproval?.risk,
            collapse = approvalCollapse.value
        )

        // 收起态由 BottomInteractiveBlock 唯一容器变形条承担（单轨微透明胶囊 + 点击恢复，彻底移除重影弧线）

        // ================= 4. 单体演变底栏控制器 =================
        // 文字输入弹窗是模态：打开时底栏整体退场，避免卡片与主键互相压叠。
        // 退场 = 本块离开组合：它内部"两翼是否展开"是 rememberSaveable，但只靠 rememberSaveable
        // 撑不过这次卸载（值随离开组合一起失效）。这里用 SaveableStateHolder 把那份状态寄存在
        // ChatScreen 这一层：卸载时存、重挂载时还原 —— 从翼打开键盘再取消，翼必须回到原展开位。
        val bottomBlockStates = rememberSaveableStateHolder()
        var dialogSteadyOpen by remember { mutableStateOf(false) }
        var dialogMorphActive by remember { mutableStateOf(false) }
        // 管理页打开时隐藏底栏右翼，避免入口图标留在展开中的页面背后。
        if (!dialogSteadyOpen) bottomBlockStates.SaveableStateProvider(BottomBlockStateKey) {
            BottomInteractiveBlock(
            // 形态只认派生值：底栏不会再被某个写者单独改出"半套"状态
            mode = state.deriveBottomBlockMode(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                // 审批态需高于 ApprovalModalHost(20f)，保留滑轨/放行/拒绝交互，同时低于弹窗(30f)/抽屉(40f)
                .then(if (isApprovalFocus) Modifier.zIndex(25f) else Modifier)
                .padding(bottom = BottomBarBottomInset),
            cooldownSeconds = state.pendingApproval?.risk?.requireCooldownSeconds ?: 0,
            riskExplanation = state.pendingApproval?.risk?.riskSummary ?: "",
            // 放行阈值来自设置项：滑到多少算放行由用户调，不在代码里写死
            approvalAllowThreshold = preferences.approvalAllowThreshold,
            onVoiceStartRecord = {
                launchVoiceInputAction()
            },
            onVoiceStopAndTrigger = {
                scope.launch {
                    shockwaveAnim.snapTo(0f)
                    shockwaveAnim.animateTo(1f, tween(480, easing = LinearEasing))
                }
                voiceInputManager.stopListening()
            },
            onLeftKeyboardClick = {
                viewModel.openTextInput()
            },
            onRightActionClick = {
                // 右翼固定打开会话抽屉：横向手势已被 Wear 系统占用，入口只走显式按钮
                context.getSystemService(Vibrator::class.java)?.let { vib ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        vib.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                    }
                }
                viewModel.openSessionDrawer()
            },
            onStopClick = {
                voiceInputManager.cancel()
                viewModel.stopAgent()
            },
            onAllow = {
                // 放行不立刻退出：先让整页塌缩成工具胶囊尺度，动画走完再交回结论
                viewModel.approvePending()
            },
            // 记住并放行：先把归一化命令写进 allowlist，再走同一条放行路径 —— 下一条相同命令不再弹这一页
            rememberable = state.pendingApproval?.rememberable == true,
            onRememberAndAllow = { viewModel.approvePendingAndRemember() },
            onReject = {
                viewModel.rejectPending()
            },
            onSwipeUpSettings = {
                onOpenSettings() // 阻尼跟手上滑进入设置
            },
            onApprovalProgress = { viewModel.onApprovalProgress(it) },
            // 滑块着色跟着审批等级走：低风险绿、中度黄、重度黄红、致命红，滑到底仍是绿
            approvalTone = ApprovalTone.accentOf(
                state.pendingApproval?.risk?.aiRiskLevel ?: RiskLevel.MEDIUM
            ),
            collapseProgress = collapseProgressFor,
            // 整簇变淡：绘制期读取器下传，布局 / 热区 / 点击位置一个像素都不动
            presenceAlpha = presenceAlphaFor,
            collapseRequested = bottomBarMode == BottomBarMode.Collapsed,
            onOrbPressChange = { isOrbPressed = it },
            onUserExpand = {
                // 轻触收起态小白条 = "这一轮我要看着底栏"：让位状态机展开并接管本轮，之后滚多久都不收。
                dispatchPresence(PresenceEvent.TapStrip(SystemClock.uptimeMillis()))
                val outcome = BottomBarCollapseGate.onUserExpand(barModeNow, collapseGate, forceExpandedNow)
                collapseGate = outcome.state
                applyBarMode(outcome.mode)
            },
            onWingsBusyChange = { wingsBusy = it },
            suppressLeftWing = state.draft.isOpen || dialogMorphActive,
            // 右翼与左翼同一条规矩：抽屉打开或形变中，这颗翼由浮层代管
            suppressRightWing = state.isSessionDrawerOpen,
            )
        }

        // ================= 5. 瞬时提示条 (语音错误 / 模型切换反馈) =================
        val inlineNotice = state.notice
        if (inlineNotice != null) {
            val noticeText = stringResource(inlineNotice.textRes, *inlineNotice.args.toTypedArray())
            if (noticeText.isNotBlank()) {
                WearBanner(
                    text = noticeText,
                    tone = if (inlineNotice.isError) Tone.DANGER else Tone.ACCENT,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .zIndex(50f)
                        .padding(
                            start = Wear.Space.Lg,
                            end = Wear.Space.Lg,
                            bottom = Wear.Size.BottomBarReserve
                        )
                )
            }
        }

        // ================= 5.1 会话落盘失败：一行常驻说明，不会自己消失 =================
        // 与瞬时提示共用底部同一个槽位：同时在场会叠成两层，而提示条本身是"刚刚发生"的最高优先级，
        // 落盘失败等它消失后再露出来。手表上不弹窗、不 Toast，这一行就是全部反馈。
        if (inlineNotice == null && state.sessionSaveFailed) {
            WearBanner(
                text = SESSION_SAVE_FAILED_HINT,
                tone = Tone.DANGER,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = Wear.Space.Lg,
                        end = Wear.Space.Lg,
                        bottom = Wear.Size.BottomBarReserve
                    )
            )
        }

        // ================= 6. 自定义文本输入弹窗 (M3E 卡片 + 左翼 container transform) =================
        // 无条件组合、传 visible 门控：形变宿主必须常驻（旧的 if 开关会在收起动画的第一帧
        // 把宿主拆掉，退场动画根本播不出来）。Hidden 态内部零像素出场。
        TextInputDialog(
            visible = state.draft.isOpen,
            draft = state.draft,
            onChange = { viewModel.changeDraft(it) },
            onCancel = { viewModel.cancelTextInput() },
            onSubmit = { viewModel.submitDraft() },
            visionEnabled = preferences.visionEnabled,
            onPickImage = {
                showAttachmentPicker = true
            },
            onRemoveImage = { idx -> viewModel.removeDraftImage(idx) },
            suppressClosingMorph = isApprovalFocus,
            onMorphPhaseChanged = { steadyOpen, morphActive ->
                dialogSteadyOpen = steadyOpen
                dialogMorphActive = morphActive
            }
        )

        ImageAttachmentPickerSheet(
            visible = state.draft.isOpen && showAttachmentPicker,
            phonePushedImageDataUrl = if (showAttachmentPicker) {
                ConsoleChatInbox.peekLatest()?.imageDataUrls?.firstOrNull()
            } else {
                null
            },
            onPickFromGallery = {
                showAttachmentPicker = false
                val outcome = launchSystemImagePickerSafe(
                    launchVisualMedia = {
                        imagePickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    launchGetContent = {
                        getContentImageLauncher.launch("image/*")
                    }
                )
                if (outcome == SystemImagePickerOutcome.Unavailable) {
                    viewModel.showNotice(R.string.wearchat_attachment_gallery_unavailable, isError = true)
                }
            },
            onAttachPhonePushImage = { _ ->
                showAttachmentPicker = false
                val packet = ConsoleChatInbox.consumeLatest()
                if (packet != null && packet.imageDataUrls.isNotEmpty()) {
                    packet.imageDataUrls.forEach { url -> viewModel.addDraftImage(url) }
                    if (packet.prompt.isNotBlank() && state.draft.text.isBlank()) {
                        viewModel.changeDraft(packet.prompt)
                    }
                } else {
                    viewModel.showNotice(R.string.wearchat_attachment_phone_push_empty, isError = false)
                }
            },
            onAttachSampleImage = { dataUrl ->
                showAttachmentPicker = false
                viewModel.addDraftImage(dataUrl)
            },
            onDismiss = { showAttachmentPicker = false }
        )

        // ================= 7. Google M3 原生贴边自适应多会话抽屉 (支持快捷调试模型) =================
        SessionDrawer(
            isOpen = state.isSessionDrawerOpen,
            sessions = state.sessions,
            activeSessionId = state.activeSessionId,
            currentModelName = preferences.modelName,
            availableModels = ModelCycle.parse(preferences.cachedRemoteModels),
            onSelectModel = { selectedModel -> viewModel.selectModel(selectedModel) },
            onSelectSession = { id -> viewModel.switchToSession(id) },
            onCreateSession = { viewModel.createNewSession() },
            onDeleteSession = { id -> viewModel.deleteSession(id) },
            onCompactNow = { viewModel.compactContextNow() },
            onOpenSettings = {
                viewModel.closeSessionDrawer()
                onOpenSettings()
            },
            onClose = { viewModel.closeSessionDrawer() },
            preferences = preferences
        )

        // ================= 8. 应用内语音录制与倾听悬浮层 =================
        if (state.isRecordingVoice) {
            VoiceListeningOverlay(
                onCancel = {
                    voiceInputManager.cancel()
                    viewModel.onVoiceListeningChanged(false)
                }
            )
        }
    }
    }
}

/** 将点阵的逐帧读取限制在背景，消息列表无需跟随波纹和主键按压重组。 */
@Composable
private fun ChatMatrix(
    approval: ApprovalVisualState,
    thinking: Boolean,
    recording: Boolean,
    shockwave: State<Float>,
    press: State<Float>,
    spacing: Float,
    approvalProgress: Float,
) {
    val intensity by animateFloatAsState(
        targetValue = if (thinking) 1f else 0f,
        animationSpec = tween(durationMillis = 800, easing = FastOutSlowInEasing),
        label = "thinkingIntensity",
    )
    UnifiedMatrixCanvas(
        modifier = Modifier.fillMaxSize(),
        approvalVisualState = approval,
        thinkingIntensity = intensity,
        isRecordingVoice = recording,
        shockwaveProgress = shockwave.value,
        gridSpacingDp = spacing,
        approvalProgress = approvalProgress,
        keyPressAmplitude = press.value,
    )
}

/**
 * 是否已经"看到内容结尾"：最后一条已经出现在可视区，或已经无法继续向前滚。
 *
 * 为什么不能只看 canScrollForward：列表底部有 76dp 预留，内容到底之后仍可再滚 152px，
 * 于是"最后一行已经显示出来"时 canScrollForward 依然是 true —— 用户视角早就到底了，
 * 而按 canScrollForward 判断会永远不成立。
 */
private fun isContentEndVisible(
    listState: TransformingLazyColumnState,
    itemCount: Int
): Boolean {
    if (itemCount <= 0) return true
    if (!listState.canScrollForward) return true
    val info = listState.layoutInfo
    val last = info.visibleItems.lastOrNull() ?: return false
    if (last.index < itemCount - 1) return false
    val viewportHeightPx = info.viewportSize.height.toFloat()
    val lastItemBottom = last.offset.toFloat() + last.transformedHeight.toFloat()
    return lastItemBottom <= viewportHeightPx
}
