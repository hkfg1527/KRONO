package com.example.myapplication.presentation.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.wear.compose.material3.SwipeToDismissBox
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import com.example.myapplication.presentation.ui.scroll.SilkyMotion
import com.example.myapplication.presentation.ui.scroll.SilkyMotions
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.agent.SandboxLevel
import com.example.myapplication.agent.SettingsChangeBus
import com.example.myapplication.agent.ToolApprovalPolicy
import com.example.myapplication.agent.runtime.HistoryRecoveryStatus
import com.example.myapplication.presentation.HistoryDrawerState
import com.example.myapplication.presentation.isUnavailable
import com.example.myapplication.presentation.ui.chat.ModalPointerBlockerScrim
import com.example.myapplication.presentation.ui.chat.WingContainerTransformMath
import com.example.myapplication.presentation.ui.chat.WingMenuHierarchy
import com.example.myapplication.presentation.ui.chat.WingMenuPage
import com.example.myapplication.presentation.ui.chat.WingMenuTransformMath
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.settings.SettingsGroupLabel
import com.example.myapplication.presentation.ui.settings.SettingsHeaderRow
import com.example.myapplication.presentation.ui.settings.SettingsInfoRow
import com.example.myapplication.presentation.ui.settings.SettingsLayout
import com.example.myapplication.presentation.ui.settings.SettingsNavRow
import com.example.myapplication.presentation.ui.settings.SettingsRowFrame
import com.example.myapplication.presentation.ui.settings.SettingsScreenScaffold
import com.example.myapplication.presentation.ui.settings.SettingsToggleRow
import com.example.myapplication.presentation.ui.settings.choiceRows
import com.example.myapplication.presentation.ui.settings.motionSpec
import com.example.myapplication.presentation.ui.settings.selectedChoiceIndex
import com.example.myapplication.presentation.ui.settings.vibrateTick
import com.example.myapplication.presentation.ui.theme.Wear
import com.example.myapplication.presentation.ui.theme.dangerContainerColor
import com.example.myapplication.presentation.ui.theme.dangerContentColor
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 切页只驱动一条入场弹簧。复用设置行的收边、表冠曲线，跳过各行自己的延迟淡入。
private val DrawerMotion = SilkyMotions.M3e.copy(enterMs = 0, enterMaxIndex = 0)

/**
 * 模型与会话管理独立全屏菜单。
 *
 * 整页就是一整个菜单：骨架、标题、行全部走设置页那一套 —— [SettingsScreenScaffold] 整屏铺开
 * （弧形时间 + 右侧滚动指示器 + 设置页默认内容留白），标题是列表里的第一项（根页用
 * [SettingsGroupLabel]，子页用 [SettingsHeaderRow]），行是 [SettingsNavRow] / [SettingsInfoRow] /
 * [SettingsToggleRow] 并逐行套 [SettingsRowFrame]。抽屉不再持有标题带、行形状、行高、字号或内边距，
 * 那些数字的唯一真源是 SettingsLayout / SettingsType，抽屉只做消费者。
 *
 * 层级只有两层：根页 4 行（模型管理 / 会话管理 / Agent 快捷 / 系统设置），三个二级页（模型 / 会话 / Agent 快捷）。
 * 右翼只作入场起点，关闭与返回使用底部月牙键、系统返回和手势。
 */
@Composable
fun SessionDrawer(
    isOpen: Boolean,
    sessions: List<ChatSession>,
    activeSessionId: String,
    currentModelName: String = "",
    availableModels: List<String> = emptyList(),
    onSelectModel: ((String) -> Unit)? = null,
    onSelectSession: (String) -> Unit,
    onCreateSession: () -> Unit,
    onDeleteSession: (String) -> Unit,
    onOpenSettings: () -> Unit = {},
    onCompactNow: () -> Unit = {},
    onClose: () -> Unit,
    preferences: AgentPreferences? = null,
    modifier: Modifier = Modifier,
    history: HistoryDrawerState? = null,
    onShowHistory: () -> Unit = {},
    onLeaveHistory: () -> Unit = {},
    onHistoryPage: (Int) -> Unit = {},
    historyReadOnly: Boolean = false,
    onHistoryQuery: ((String) -> Unit)? = null,
    onOpenTask: (String) -> Unit = onSelectSession,
    onStopTask: ((String) -> Unit)? = null,
    taskPhases: Map<String, Int> = emptyMap(),
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val screenMetrics = rememberScreenMetrics()
    val animationsEnabled = LocalAnimationsEnabled.current

    val positionProgress = remember { Animatable(if (isOpen && !animationsEnabled) 1f else 0f) }
    val sizeProgress = remember { Animatable(if (isOpen && !animationsEnabled) 1f else 0f) }

    LaunchedEffect(isOpen, animationsEnabled) {
        if (isOpen) {
            if (!animationsEnabled) {
                positionProgress.snapTo(1f)
                sizeProgress.snapTo(1f)
                return@LaunchedEffect
            }
            launch {
                positionProgress.animateTo(
                    1f,
                    M3eMotionRouting.springFor(M3eMotionRole.ElasticDisplacement),
                )
            }
            launch {
                sizeProgress.animateTo(
                    1f,
                    M3eMotionRouting.springFor(M3eMotionRole.DimensionalScale),
                )
            }
        } else {
            // 关闭不留动画：位置与尺寸一次性落到终点，透明度与圆角都从这两条通道派生，
            // 于是位置/尺寸/透明度/圆角"一次到位"。必须 snap 到 0f —— 落到别处会让下次
            // isOpen 从 1f 之外起跳，打开动画直接消失（只剩尾帧重演）。
            positionProgress.snapTo(0f)
            sizeProgress.snapTo(0f)
        }
    }

    // 必须在关闭的同一帧撤掉模态遮层，不能等下一帧的 LaunchedEffect 再重建一次根页。
    if (!isOpen) return

    var menu by remember { mutableStateOf(WingMenuHierarchy.initial()) }
    val page = history?.page
    val liveTasks = sessions.filter {
        it.taskStatus == TaskStatus.WAITING_APPROVAL || it.taskStatus == TaskStatus.RUNNING
    }.sortedBy { it.taskStatus != TaskStatus.WAITING_APPROVAL }
    val visibleSessions = if (history == null) sessions else page?.sessions.orEmpty()
    // Only the displayed page is composed; the owner snapshot is used solely to gate deletion.
    val deleteAvailableIds = remember(sessions, visibleSessions) {
        val visibleIds = visibleSessions.mapTo(mutableSetOf()) { it.id }
        sessions.asSequence().map { it.id }.filter(visibleIds::contains).toSet()
    }
    // Agent 快捷是抽屉自己的二级页：右翼共享的 WingMenuPage 只有根/模型/会话三档。
    // 层级判据仍然只有一个（在根页 / 在子页），所以这里用布尔表达，不另立第三套状态机。
    var quickPageOpen by remember { mutableStateOf(false) }
    var artifactsOpen by remember { mutableStateOf(false) }
    val rootState = rememberTransformingLazyColumnState()
    if (artifactsOpen) {
        WearMaterialTheme {
            Box(Modifier.fillMaxSize().background(Wear.Palette.Bg)) {
                com.example.myapplication.presentation.ui.settings.OwnerArtifactsPage { artifactsOpen = false }
            }
            BackHandler { artifactsOpen = false }
        }
        return
    }

    WearMaterialTheme {
        val motionScheme = MaterialTheme.motionScheme
        val itemFadeInSpec = remember(animationsEnabled, motionScheme) {
            motionSpec(animationsEnabled, motionScheme.defaultEffectsSpec<Float>())
        }
        val itemPlacementSpec = remember(animationsEnabled, motionScheme) {
            motionSpec(animationsEnabled, motionScheme.defaultSpatialSpec<IntOffset>())
        }
        val itemFadeOutSpec = remember(animationsEnabled, motionScheme) {
            motionSpec(animationsEnabled, motionScheme.fastEffectsSpec<Float>())
        }
        val hasModels = !ModelLabels.isEmpty(availableModels)
        val rawConfigs = preferences?.modelConfigsJson
        val aliases = remember(rawConfigs) {
            ModelConfigCodec.decode(rawConfigs).configs.filter { it.displayName.isNotBlank() && it.displayName != it.id }
                .associate { it.id.lowercase() to it.displayName }
        }
        val activeModelLabel = remember(currentModelName, availableModels, aliases) {
            aliases[currentModelName.lowercase()]
                ?: DrawerModelMenuMath.activeModelDisplayLabel(currentModelName, availableModels).orEmpty()
        }
        val atRoot = WingMenuHierarchy.isRoot(menu) && !quickPageOpen
        var prefRevision by remember { mutableStateOf(0) }
        val thinkingEnabled = remember(prefRevision, isOpen) { preferences?.defaultThinkingEnabled ?: true }
        val subAgentEnabled = remember(prefRevision, isOpen) { preferences?.subAgentEnabled ?: false }
        val mcpEnabled = remember(prefRevision, isOpen) { preferences?.isMcpEnabled ?: false }
        val autoSpeak = remember(prefRevision, isOpen) { preferences?.autoSpeakReplies ?: false }
        val reasoningEffort = remember(prefRevision, isOpen) {
            ReasoningEffort.fromStored(preferences?.reasoningEffort)
        }
        val sandboxLevel = remember(prefRevision, isOpen) {
            preferences?.sandboxLevel ?: SandboxLevel.WORKSPACE
        }
        val approvalPolicy = remember(prefRevision, isOpen) {
            preferences?.toolApprovalPolicy ?: ToolApprovalPolicy.RISKY
        }

        val onBack: () -> Unit = {
            if (quickPageOpen) {
                quickPageOpen = false
            } else if (atRoot) {
                onClose()
            } else {
                if (menu.page == WingMenuPage.Session) onLeaveHistory()
                menu = WingMenuHierarchy.back(menu)
            }
        }

        SessionDrawerModalHost(
            visible = true,
            modifier = modifier
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .drawBehind {
                        drawRect(
                            Wear.Palette.Bg.copy(
                                alpha = WingContainerTransformMath.ScrimAlphaFraction *
                                    positionProgress.value.coerceIn(0f, 1f) *
                                    (1f - sizeProgress.value.coerceIn(0f, 1f))
                            )
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                val containerWidthDp = maxWidth
                val containerHeightDp = maxHeight
                // 形变起点是**底栏右翼**：它的坐标属于屏幕（ScreenMetrics），不属于这个容器。
                // 以前用容器 maxWidth/maxHeight 现算，容器一旦不是满屏（浮层/内嵌）起点就和底栏错位。
                val wingStartRect = remember(screenMetrics) {
                    WingContainerTransformMath.rightWingStartRectDp(screenMetrics)
                }
                val endRect = remember(containerWidthDp, containerHeightDp) {
                    Rect(0f, 0f, containerWidthDp.value, containerHeightDp.value)
                }

                fun currentMorph() = WingContainerTransformMath.morphTransformOf(
                    start = wingStartRect,
                    end = endRect,
                    positionProgress = positionProgress.value,
                    sizeProgress = sizeProgress.value,
                )

                Box(Modifier.fillMaxSize()) {
                    val morphClipPath = remember { Path() }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                val morph = currentMorph()
                                scaleX = morph.scaleX
                                scaleY = morph.scaleY
                                transformOrigin = TransformOrigin.Center
                                translationX = morph.translationX * density.density
                                translationY = morph.translationY * density.density
                            }
                            .drawWithContent {
                                val sizeP = sizeProgress.value.coerceIn(0f, 1f)
                                if (sizeP < 0.99f) {
                                    val cornerPx = (WingContainerTransformMath.StartArcRadiusDp * (1f - sizeP)).toPx()
                                    morphClipPath.rewind()
                                    morphClipPath.addRoundRect(
                                        RoundRect(0f, 0f, size.width, size.height, cornerPx, cornerPx)
                                    )
                                    clipPath(morphClipPath) {
                                        this@drawWithContent.drawContent()
                                    }
                                } else {
                                    drawContent()
                                }
                            }
                    ) {
                        Box(
                            modifier = Modifier.fillMaxSize()
                                .graphicsLayer { alpha = currentMorph().contentAlpha }
                        ) {
                            DrawerPageList(
                                rootState = rootState,
                                page = menu.page,
                                quickPageOpen = quickPageOpen,
                                onBack = onBack,
                            ) { motion, showRoot, entrance ->
                                item(key = "title") {
                                    if (showRoot) {
                                        SettingsRowFrame(index = 0, motion = motion, playEnter = false) {
                                            SettingsGroupLabel(
                                                stringResource(if (liveTasks.isEmpty()) R.string.ui_drawer_title else R.string.ui_live_tasks),
                                                alignment = Alignment.Center,
                                            )
                                        }
                                    } else {
                                        SettingsHeaderRow(
                                            title = when {
                                                quickPageOpen -> stringResource(R.string.ui_drawer_quick)
                                                menu.page == WingMenuPage.Model ->
                                                    stringResource(R.string.ui_drawer_section_models)

                                                else -> stringResource(R.string.ui_drawer_section_sessions)
                                            },
                                            motion = motion,
                                            onBack = {
                                                context.vibrateTick()
                                                onBack()
                                            },
                                            pillWrapped = true,
                                            pillBorderColor = MaterialTheme.colorScheme.primary,
                                            pillContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        )
                                    }
                                }

                                when {
                                    !showRoot && quickPageOpen -> {
                                        val prefs = preferences
                                        if (prefs != null) {
                                            DrawerQuickRow.entries.forEachIndexed { index, row ->
                                                item(key = "quick_${row.name}_$index") {
                                                    SettingsRowFrame(
                                                        index = index + 1,
                                                        motion = motion,
                                                        playEnter = false,
                                                    ) {
                                                        when (row) {
                                                            DrawerQuickRow.Thinking -> SettingsToggleRow(
                                                                title = stringResource(R.string.settings_row_default_thinking),
                                                                checked = thinkingEnabled,
                                                                onCheckedChange = { next ->
                                                                    prefs.defaultThinkingEnabled = next
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                            )

                                                            DrawerQuickRow.ReasoningEffort -> SettingsNavRow(
                                                                title = stringResource(R.string.settings_row_reasoning_effort),
                                                                value = stringResource(
                                                                    DrawerQuickLabels.reasoningEffortLabel(reasoningEffort)
                                                                ),
                                                                onClick = {
                                                                    context.vibrateTick()
                                                                    prefs.reasoningEffort = DrawerQuickLabels
                                                                        .nextReasoningEffort(reasoningEffort).name
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                            )

                                                            DrawerQuickRow.SubAgent -> SettingsToggleRow(
                                                                title = stringResource(R.string.ui_drawer_subagent),
                                                                checked = subAgentEnabled,
                                                                onCheckedChange = { next ->
                                                                    prefs.subAgentEnabled = next
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                            )

                                                            DrawerQuickRow.Mcp -> SettingsToggleRow(
                                                                title = stringResource(R.string.settings_row_mcp_enabled),
                                                                checked = mcpEnabled,
                                                                onCheckedChange = { next ->
                                                                    prefs.isMcpEnabled = next
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                            )

                                                            DrawerQuickRow.Sandbox -> SettingsNavRow(
                                                                title = stringResource(R.string.ui_drawer_sandbox_level),
                                                                value = stringResource(
                                                                    DrawerQuickLabels.sandboxLabel(sandboxLevel)
                                                                ),
                                                                onClick = {
                                                                    context.vibrateTick()
                                                                    prefs.sandboxLevel =
                                                                        DrawerQuickLabels.nextSandbox(sandboxLevel)
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                            )

                                                            DrawerQuickRow.Approval -> SettingsNavRow(
                                                                title = stringResource(R.string.ui_drawer_tool_approval),
                                                                value = stringResource(
                                                                    DrawerQuickLabels.approvalLabel(approvalPolicy)
                                                                ),
                                                                onClick = {
                                                                    context.vibrateTick()
                                                                    prefs.toolApprovalPolicy =
                                                                        DrawerQuickLabels.nextApproval(approvalPolicy)
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                            )

                                                            DrawerQuickRow.AutoSpeak -> SettingsToggleRow(
                                                                title = stringResource(R.string.settings_row_auto_speak),
                                                                checked = autoSpeak,
                                                                onCheckedChange = { next ->
                                                                    prefs.autoSpeakReplies = next
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    !showRoot && menu.page == WingMenuPage.Model -> {
                                        item(key = "model_hero") {
                                            SettingsRowFrame(index = 1, motion = motion, playEnter = false) {
                                                SettingsInfoRow(
                                                    title = stringResource(R.string.ui_drawer_current_model),
                                                    value = activeModelLabel.ifBlank {
                                                        stringResource(R.string.ui_drawer_no_models)
                                                    },
                                                    subtitle = if (hasModels) {
                                                        stringResource(
                                                            R.string.ui_drawer_model_count,
                                                            availableModels.size,
                                                        )
                                                    } else {
                                                        null
                                                    },
                                                    valueColor = MaterialTheme.colorScheme.primary,
                                                )
                                            }
                                        }
                                        if (hasModels) {
                                            val selectedIdx = selectedChoiceIndex(availableModels, currentModelName)
                                            choiceRows(
                                                options = availableModels,
                                                selectedIndex = selectedIdx,
                                                motion = motion,
                                                keyOf = { "model_$it" },
                                                labelOf = { aliases[it.lowercase()] ?: ModelLabels.label(it) },
                                                firstFrameIndex = 2,
                                                itemModifier = { index ->
                                                    Modifier.animateItem(
                                                        fadeInSpec = itemFadeInSpec,
                                                        placementSpec = itemPlacementSpec,
                                                        fadeOutSpec = itemFadeOutSpec,
                                                    ).graphicsLayer {
                                                        // 首屏候选只轻微错峰位移，首帧保持可读，不重复淡入。
                                                        val progress = WingMenuTransformMath.childProgress(
                                                            entrance.value, index, SilkyMotions.M3e.enterMaxIndex,
                                                        )
                                                        translationY = WingMenuTransformMath.ChildRiseDp.toPx() * (1f - progress)
                                                    }
                                                },
                                                onPick = { model ->
                                                    onSelectModel?.invoke(model)
                                                }
                                            )
                                        }
                                    }

                                    !showRoot && menu.page == WingMenuPage.Session -> {
                                        // Keep navigation at fixed keys/positions while replacing the page.
                                        if (history != null) {
                                            if (onHistoryQuery != null) item(key = "history_search") {
                                                SettingsRowFrame(index = 1, motion = motion, playEnter = false) {
                                                    BasicTextField(
                                                        value = history.query,
                                                        onValueChange = onHistoryQuery,
                                                        modifier = Modifier.fillMaxWidth().padding(Wear.Space.Sm),
                                                        singleLine = true,
                                                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                                                            color = MaterialTheme.colorScheme.onSurface),
                                                        decorationBox = { field ->
                                                            Box {
                                                                if (history.query.isEmpty()) androidx.wear.compose.material3.Text(
                                                                    stringResource(R.string.ui_history_search_title),
                                                                    style = MaterialTheme.typography.bodySmall)
                                                                field()
                                                            }
                                                        },
                                                    )
                                                }
                                            }
                                            if (onHistoryQuery != null && history.query.isNotBlank()) item(key = "history_search_clear") {
                                                SettingsNavRow(title = stringResource(R.string.ui_history_search_clear),
                                                    value = "", onClick = { onHistoryQuery("") })
                                            }
                                            item(key = "history_next") {
                                                SettingsRowFrame(index = 1, motion = motion, playEnter = false) {
                                                    val next = page?.nextOffset
                                                    SettingsNavRow(
                                                        title = stringResource(R.string.ui_history_next),
                                                        value = "",
                                                        enabled = next != null,
                                                        onClick = { next?.let(onHistoryPage) },
                                                    )
                                                }
                                            }
                                            item(key = "history_previous") {
                                                SettingsRowFrame(index = 2, motion = motion, playEnter = false) {
                                                    val previous = page?.previousOffset
                                                    SettingsNavRow(
                                                        title = stringResource(R.string.ui_history_previous),
                                                        value = "",
                                                        enabled = previous != null,
                                                        onClick = { previous?.let(onHistoryPage) },
                                                    )
                                                }
                                            }
                                        }
                                        item(key = "session_compact") {
                                            SettingsRowFrame(index = 1, motion = motion, playEnter = false) {
                                                SettingsNavRow(
                                                    title = stringResource(R.string.ui_drawer_compact_now),
                                                    value = "",
                                                    enabled = !historyReadOnly,
                                                    onClick = {
                                                        context.vibrateTick()
                                                        onCompactNow()
                                                    },
                                                )
                                            }
                                        }
                                        item(key = "session_new") {
                                            SettingsRowFrame(index = 2, motion = motion, playEnter = false) {
                                                SettingsNavRow(
                                                    title = stringResource(R.string.ui_drawer_new_chat),
                                                    value = "",
                                                    enabled = !historyReadOnly,
                                                    onClick = {
                                                        context.vibrateTick()
                                                        onCreateSession()
                                                    },
                                                )
                                            }
                                        }
                                        if (history != null) {
                                            if (history.loading) item(key = "history_loading") {
                                                SettingsInfoRow(
                                                    title = stringResource(R.string.ui_history_loading), value = "",
                                                )
                                            }
                                            if (history.pageFailed) item(key = "history_retry") {
                                                SettingsNavRow(
                                                    title = stringResource(R.string.ui_history_page_failed),
                                                    value = stringResource(R.string.ui_history_retry),
                                                    onClick = { onHistoryPage(history.requestedOffset) },
                                                )
                                            }
                                            if (history.selectionFailed) item(key = "history_open_failed") {
                                                SettingsInfoRow(
                                                    title = stringResource(R.string.ui_history_open_failed),
                                                    subtitle = stringResource(R.string.ui_history_open_retry),
                                                )
                                            }
                                            if (historyReadOnly) item(key = "history_read_only") {
                                                SettingsInfoRow(title = stringResource(R.string.ui_history_read_only), value = "")
                                            } else if (page?.limited == true) item(key = "history_limited") {
                                                SettingsInfoRow(
                                                    title = stringResource(R.string.ui_history_limited),
                                                    subtitle = stringResource(R.string.ui_history_originals_kept),
                                                )
                                            }
                                            if (page != null) {
                                                if (visibleSessions.isEmpty()) item(key = "history_empty") {
                                                    SettingsInfoRow(
                                                        title = stringResource(R.string.ui_history_empty), value = "",
                                                    )
                                                } else item(key = "history_range") {
                                                    SettingsInfoRow(
                                                        title = stringResource(
                                                            R.string.ui_history_range,
                                                            page.offset + 1,
                                                            page.offset + visibleSessions.size,
                                                        ),
                                                        value = "",
                                                    )
                                                }
                                            }
                                        }
                                        items(
                                            count = visibleSessions.size,
                                            key = { idx -> "session_${visibleSessions[idx].id}" }
                                        ) { idx ->
                                            val session = visibleSessions[idx]
                                            val unavailable = page?.isUnavailable(session.id) == true
                                            SettingsRowFrame(index = idx + 3, motion = motion, playEnter = false) {
                                                SessionRow(
                                                    session = session,
                                                    isSelected = session.id == activeSessionId,
                                                    unavailable = unavailable,
                                                    recoveryStatus = page?.recoveryStatus?.get(session.id),
                                                    opening = session.id == history?.openingId,
                                                    onClick = { onSelectSession(session.id) },
                                                    onDelete = if (!historyReadOnly && !unavailable && session.id in deleteAvailableIds) {
                                                        { onDeleteSession(session.id) }
                                                    } else null,
                                                )
                                            }
                                        }
                                        // 与根页那颗「系统设置」并存：会话页尾也留一个出口（HEAD 的既有行为，
                                        // QuickMenuAndInboxTest 从会话子页一路点到这里，删除等于让用户翻回根页）。
                                        item(key = "session_settings") {
                                            SettingsRowFrame(
                                                index = visibleSessions.size + 3,
                                                motion = motion,
                                                playEnter = false,
                                            ) {
                                                SettingsNavRow(
                                                    title = stringResource(R.string.ui_drawer_settings),
                                                    value = "",
                                                    onClick = {
                                                        context.vibrateTick()
                                                        onOpenSettings()
                                                    },
                                                )
                                            }
                                        }
                                    }

                                    else -> {
                                        // 底部月牙常驻，窄屏只留标题，宽屏把附加信息放在同一行。
                                        liveTasks.forEachIndexed { index, task ->
                                            item(key = "live_${task.id}") {
                                                SettingsRowFrame(index = index + 1, motion = motion, playEnter = false) {
                                                    val waiting = task.taskStatus == TaskStatus.WAITING_APPROVAL
                                                    SettingsNavRow(
                                                        title = task.title,
                                                        titleMaxLines = 1,
                                                        value = "",
                                                        subtitle = stringResource(
                                                            if (waiting) R.string.ui_live_waiting
                                                            else taskPhases[task.id] ?: R.string.ui_live_running
                                                        ),
                                                        trailing = onStopTask?.let { stop ->
                                                            {
                                                                ConfirmDeleteButton(
                                                                    label = stringResource(R.string.ui_bottom_stop),
                                                                    color = dangerContentColor(),
                                                                    onClick = { stop(task.id) },
                                                                )
                                                            }
                                                        },
                                                        onClick = {
                                                            context.vibrateTick()
                                                            onOpenTask(task.id)
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                        val rootRows = DrawerRootRow.entries.filter {
                                            it != DrawerRootRow.AgentQuick || preferences != null
                                        }
                                        rootRows.forEachIndexed { index, row ->
                                            if (row == DrawerRootRow.Settings) {
                                                item(key = "owner_artifacts") {
                                                    SettingsRowFrame(index = index + 1, motion = motion, playEnter = false) {
                                                        SettingsNavRow(
                                                            title = stringResource(R.string.settings_owner_artifacts),
                                                            value = "",
                                                            onClick = { artifactsOpen = true },
                                                        )
                                                    }
                                                }
                                            }
                                            item(key = "root_${row.name}") {
                                                SettingsRowFrame(
                                                    index = index + 1,
                                                    motion = motion,
                                                    playEnter = false,
                                                ) {
                                                    when (row) {
                                                        DrawerRootRow.Models -> SettingsNavRow(
                                                            title = stringResource(R.string.ui_drawer_section_models),
                                                            value = if (screenMetrics.rootEntryShowsSubtitle && density.fontScale < 1.15f) activeModelLabel.ifBlank {
                                                                stringResource(R.string.ui_drawer_no_models)
                                                            } else "",
                                                            onClick = {
                                                                context.vibrateTick()
                                                                menu = WingMenuHierarchy.enter(menu, WingMenuPage.Model)
                                                            },
                                                        )

                                                        DrawerRootRow.Sessions -> SettingsNavRow(
                                                            title = stringResource(R.string.ui_drawer_section_sessions),
                                                            value = if (screenMetrics.rootEntryShowsSubtitle && history == null) {
                                                                stringResource(R.string.ui_drawer_sessions_count, sessions.size)
                                                            } else "",
                                                            onClick = {
                                                                context.vibrateTick()
                                                                menu = WingMenuHierarchy.enter(menu, WingMenuPage.Session)
                                                                onShowHistory()
                                                            },
                                                        )

                                                        DrawerRootRow.AgentQuick -> SettingsNavRow(
                                                            title = stringResource(R.string.ui_drawer_quick),
                                                            value = "",
                                                            onClick = {
                                                                context.vibrateTick()
                                                                quickPageOpen = true
                                                            },
                                                        )

                                                        DrawerRootRow.Settings -> SettingsNavRow(
                                                            title = stringResource(R.string.ui_drawer_settings),
                                                            value = "",
                                                            onClick = {
                                                                context.vibrateTick()
                                                                onOpenSettings()
                                                            },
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
            }

            BackHandler(onBack = onBack)
        }
    }
}

@Composable
private fun DrawerPageList(
    rootState: androidx.wear.compose.foundation.lazy.TransformingLazyColumnState,
    page: WingMenuPage,
    quickPageOpen: Boolean,
    onBack: () -> Unit,
    content: TransformingLazyColumnScope.(SilkyMotion, Boolean, State<Float>) -> Unit,
) {
    val atRoot = page == WingMenuPage.Root && !quickPageOpen
    val compact = rememberScreenMetrics().isCompact
    // 手势宿主不随层级重建。根页右滑时透出真实聊天，子页预览同一份根列表位置。
    SwipeToDismissBox(
        onDismissed = onBack,
        backgroundScrimColor = if (atRoot) Color.Transparent else MaterialTheme.colorScheme.background,
    ) { isBackground ->
        if (isBackground && atRoot) return@SwipeToDismissBox
        key(page, quickPageOpen) {
            val showRoot = atRoot || isBackground
            val compactRoot = compact && showRoot
            val state = if (showRoot) rootState else rememberTransformingLazyColumnState()
            val leftProgress = remember { mutableFloatStateOf(0f) }
            val animate = LocalAnimationsEnabled.current
            val entrance = remember { Animatable(if (showRoot || !animate) 1f else 0f) }
            LaunchedEffect(animate, showRoot) {
                if (animate && !showRoot) entrance.animateTo(1f, WingMenuTransformMath.morphSpring())
                else entrance.snapTo(1f)
            }
            Box(
                Modifier.fillMaxSize()
                    .then(if (showRoot) Modifier else Modifier.drawerLeftBack(leftProgress, onBack))
                    .graphicsLayer {
                        val fraction = if (animate) leftProgress.floatValue else 0f
                        val arriving = 1f - entrance.value
                        scaleX = 1f - 0.05f * fraction - 0.02f * arriving
                        scaleY = scaleX
                        translationX = size.width * (0.025f * arriving - 0.035f * fraction)
                    }
                    .background(MaterialTheme.colorScheme.background)
            ) {
                SettingsScreenScaffold(
                    state = state,
                    onBack = onBack,
                    pinEdgeButton = true,
                    showTimeText = !compactRoot,
                    rowSpacing = if (compactRoot) SettingsLayout.RowSpacing / 2 else SettingsLayout.RowSpacing,
                    motion = DrawerMotion,
                    rotaryTarget = !isBackground,
                    userScrollEnabled = !isBackground,
                ) { motion -> content(motion, showRoot, entrance.asState()) }
            }
        }
    }
}

// 只接管已锁定的左滑，右滑及其取消动画交给 Wear。坐标在变换层外采样。
private fun Modifier.drawerLeftBack(
    progress: androidx.compose.runtime.MutableFloatState,
    onBack: () -> Unit,
) = pointerInput(onBack) {
    coroutineScope {
        var resetJob: Job? = null
        val threshold = 46.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            resetJob?.cancel()
            var dragging = false
            var triggered = false
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    val delta = change.position - down.position
                    if (!dragging) {
                        if (!change.pressed) break
                        if (delta.getDistance() < viewConfiguration.touchSlop) continue
                        if (!DrawerGestureMath.isLeftSwipe(delta.x, delta.y)) break
                        dragging = true
                    }
                    change.consume()
                    progress.floatValue = DrawerGestureMath.progress(delta.x, threshold)
                    if (!change.pressed) {
                        if (progress.floatValue >= 1f) {
                            triggered = true
                            onBack()
                        }
                        break
                    }
                }
            } finally {
                if (triggered) {
                    progress.floatValue = 0f
                } else if (progress.floatValue > 0.001f) {
                    val start = progress.floatValue
                    resetJob = launch {
                        animate(
                            initialValue = start,
                            targetValue = 0f,
                            animationSpec = Wear.Motion.quick(),
                        ) { value, _ ->
                            progress.floatValue = value
                        }
                    }
                } else {
                    progress.floatValue = 0f
                }
            }
        }
    }
}

@Composable
private fun SessionRow(
    session: ChatSession,
    isSelected: Boolean,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?,
    unavailable: Boolean = false,
    recoveryStatus: HistoryRecoveryStatus? = null,
    opening: Boolean = false,
) {
    val timeStr = remember(session.createdAt) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(session.createdAt))
    }
    var confirmingDelete by remember(session.id, onDelete != null, opening, unavailable) { mutableStateOf(false) }

    LaunchedEffect(session.id, confirmingDelete) {
        if (confirmingDelete) {
            delay(3000)
            confirmingDelete = false
        }
    }

    val containerColor = when {
        // 武装态 = 主题唯一的危险容器档（tonal 政策），与设置页清空记忆同一套
        confirmingDelete -> dangerContainerColor()
        isSelected -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainer
    }

    // 与设置页同一条行原语（胶囊 / 行高 / 内边距全取 SettingsLayout），只把删除确认塞进 trailing
    SettingsNavRow(
        title = if (confirmingDelete) stringResource(R.string.ui_drawer_delete_confirm) else session.title,
        value = if (confirmingDelete || unavailable || opening) "" else timeStr,
        subtitle = when {
            opening -> stringResource(R.string.ui_history_opening)
            recoveryStatus == HistoryRecoveryStatus.TOO_LARGE -> stringResource(R.string.ui_history_too_large)
            recoveryStatus == HistoryRecoveryStatus.DAMAGED -> stringResource(R.string.ui_history_damaged)
            unavailable -> stringResource(R.string.ui_history_unavailable)
            recoveryStatus == HistoryRecoveryStatus.BACKUP -> stringResource(R.string.ui_history_backup)
            else -> null
        },
        onClick = onClick,
        enabled = !confirmingDelete && !unavailable && !opening,
        containerColor = containerColor,
        leading = {
            // 当前会话唯一高亮标记点（6dp）
            Box(
                modifier = Modifier
                    .size(Wear.Size.StatusBlock)
                    .clip(CircleShape)
                    .background(if (isSelected) Wear.Accent else MaterialTheme.colorScheme.outline)
            )
        },
        trailing = {
            if (confirmingDelete) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Wear.Space.Xs)
                ) {
                    ConfirmDeleteButton(
                        label = stringResource(R.string.ui_common_delete),
                        color = dangerContentColor(),
                        onClick = {
                            confirmingDelete = false
                            onDelete?.invoke()
                        }
                    )
                    ConfirmDeleteButton(
                        label = stringResource(R.string.ui_common_cancel),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = { confirmingDelete = false }
                    )
                }
            } else if (onDelete != null && !opening) {
                DeleteButton(onClick = { confirmingDelete = true })
            }
        },
    )
}

@Composable
internal fun SessionDrawerModalHost(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .then(if (visible) Modifier.zIndex(40f) else Modifier)
    ) {
        if (visible) {
            ModalPointerBlockerScrim()
        }
        content()
    }
}

@Composable
private fun DeleteButton(onClick: () -> Unit) {
    val deleteDescription = stringResource(R.string.ui_drawer_delete_session)
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier
            .size(Wear.Size.Touch)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = deleteDescription },
        contentAlignment = Alignment.Center
    ) {
        CrossMark(tint)
    }
}

@Composable
private fun ConfirmDeleteButton(label: String, color: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .heightIn(min = Wear.Size.Touch)
            .clip(RoundedCornerShape(Wear.Radius.Control))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Wear.Space.Sm),
        contentAlignment = Alignment.Center
    ) {
        Text(text = label, style = MaterialTheme.typography.labelMedium, color = color)
    }
}

@Composable
private fun CrossMark(color: Color) {
    Canvas(modifier = Modifier.size(10.dp)) {
        val stroke = 1.6.dp.toPx()
        drawLine(color, Offset(0f, 0f), Offset(size.width, size.height), stroke, StrokeCap.Round)
        drawLine(color, Offset(size.width, 0f), Offset(0f, size.height), stroke, StrokeCap.Round)
    }
}

// ---------------------------------------------------------------------------
// 抽屉的行序 / 手势 / 取值文案：全部是纯函数，单测钉住语义，UI 只做消费者。
// ---------------------------------------------------------------------------

/**
 * 根页条目，顺序即自上而下。
 *
 * 瘦身的判据就写在这里：根页只留四个入口。「关闭」不占行（列表末尾可返回）；
 * 「系统设置」留在根页 —— 它是离开抽屉的入口，藏进二级页等于让用户多翻一层。行高仍由设置页行原语给 56dp。
 */
internal enum class DrawerRootRow { Models, Sessions, AgentQuick, Settings }

/** Agent 快捷二级页的条目，顺序即自上而下（与设置页同义的项复用 settings_* 文案）。 */
internal enum class DrawerQuickRow { Thinking, ReasoningEffort, SubAgent, Mcp, Sandbox, Approval, AutoSpeak }

internal object DrawerGestureMath {
    fun isLeftSwipe(dx: Float, dy: Float): Boolean = -dx > abs(dy) * 1.4f
    fun progress(dx: Float, threshold: Float): Float = (-dx / threshold).coerceIn(0f, 1f)
}

/**
 * 快捷页取值档位的文案与循环。
 *
 * 文案只认设置页已有的键：推理档位复用 settings_reasoning_*，避免"推理深度 / 推理努力"
 * 这种同一件事两个名字的老问题；沙箱与审批在设置页没有同名行，才各立一组 ui_drawer_* 键。
 */
internal object DrawerQuickLabels {

    fun reasoningEffortLabel(effort: ReasoningEffort): Int = when (effort) {
        ReasoningEffort.NONE -> R.string.settings_reasoning_off
        ReasoningEffort.LOW -> R.string.settings_reasoning_low
        ReasoningEffort.MEDIUM -> R.string.settings_reasoning_medium
        ReasoningEffort.HIGH -> R.string.settings_reasoning_high
    }

    /** 循环顺序：关闭 → 低 → 中 → 高 → 关闭（点击一次前进一档）。 */
    fun nextReasoningEffort(effort: ReasoningEffort): ReasoningEffort {
        val order = ReasoningEffort.entries
        return order[(order.indexOf(effort) + 1) % order.size]
    }

    fun sandboxLabel(level: SandboxLevel): Int = when (level) {
        SandboxLevel.READ_ONLY -> R.string.ui_drawer_sandbox_read_only
        SandboxLevel.WORKSPACE -> R.string.ui_drawer_sandbox_workspace
        SandboxLevel.FULL -> R.string.ui_drawer_sandbox_full
    }

    fun nextSandbox(level: SandboxLevel): SandboxLevel {
        val order = SandboxLevel.entries
        return order[(order.indexOf(level) + 1) % order.size]
    }

    fun approvalLabel(policy: ToolApprovalPolicy): Int = when (policy) {
        ToolApprovalPolicy.ALWAYS -> R.string.ui_drawer_approval_always
        ToolApprovalPolicy.RISKY -> R.string.ui_drawer_approval_risky
        ToolApprovalPolicy.NEVER -> R.string.ui_drawer_approval_never
    }

    fun nextApproval(policy: ToolApprovalPolicy): ToolApprovalPolicy {
        val order = ToolApprovalPolicy.entries
        return order[(order.indexOf(policy) + 1) % order.size]
    }
}
