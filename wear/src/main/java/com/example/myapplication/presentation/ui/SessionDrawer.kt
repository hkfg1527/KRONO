package com.example.myapplication.presentation.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.wear.compose.material3.SwipeToDismissBox
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.example.myapplication.agent.ContextCompactor
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.LocalContentColor
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TextButton
import androidx.wear.compose.material3.TitleCard
import com.example.myapplication.presentation.RotaryBus
import com.example.myapplication.presentation.ui.brand.BrandId
import com.example.myapplication.presentation.ui.scroll.SilkyMotion
import com.example.myapplication.presentation.ui.scroll.SilkyMotions
import com.example.myapplication.R
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ApiProtocol
import com.example.myapplication.agent.ModelConfig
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
import com.example.myapplication.presentation.ui.theme.dangerButtonColors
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
// Keep the round-screen scale, but avoid offscreen alpha compositing for
// every moving row above the live chat surface.
private val DrawerMotion = SilkyMotions.M3e.copy(enterMs = 0, enterMaxIndex = 0, edgeAlphaMin = 1f)

/** Official Wear M3 actions share one rotary list and one swipe-back host. */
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
    onChatCovered: (Boolean) -> Unit = {},
    startOnQuickPage: Boolean = false,
    projectionLimited: Boolean = false,
    onShortcutDraft: ((String) -> Unit)? = null,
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

    DisposableEffect(Unit) {
        RotaryBus.acquire("SessionDrawer")
        onDispose { RotaryBus.release("SessionDrawer") }
    }

    // The chat stays composed for instant swipe-back. Suppress its drawing
    // only after both entrance springs settle and no preview is showing.
    val expanded by remember {
        derivedStateOf { positionProgress.value == 1f && sizeProgress.value == 1f }
    }
    var previewingChat by remember { mutableStateOf(false) }
    DisposableEffect(expanded, previewingChat, onChatCovered) {
        onChatCovered(expanded && !previewingChat)
        onDispose { onChatCovered(false) }
    }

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
    var quickPageOpen by remember { mutableStateOf(startOnQuickPage) }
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
        val listMotion = rememberTransformationSpec()
        val hasModels = !ModelLabels.isEmpty(availableModels)
        val rawConfigs = preferences?.modelConfigsJson
        val modelConfigsById = remember(rawConfigs) {
            ModelConfigCodec.decode(rawConfigs).configs.associateBy { it.id.lowercase() }
        }
        val aliases = remember(modelConfigsById) {
            modelConfigsById.values
                .filter { it.displayName.isNotBlank() && it.displayName != it.id }
                .associate { it.id.lowercase() to it.displayName }
        }
        val activeModelLabel = remember(currentModelName, availableModels, aliases) {
            aliases[currentModelName.lowercase()]
                ?: DrawerModelMenuMath.activeModelDisplayLabel(currentModelName, availableModels).orEmpty()
        }
        val atRoot = WingMenuHierarchy.isRoot(menu) && !quickPageOpen
        var prefRevision by remember { mutableStateOf(0) }
        val baseUrl = remember(prefRevision, isOpen) { preferences?.baseUrl.orEmpty() }
        val activeMeta = remember(currentModelName, availableModels, modelConfigsById, baseUrl) {
            DrawerModelPresenter.projectActiveModel(
                currentModelName = currentModelName,
                availableModels = availableModels,
                configsById = modelConfigsById,
                baseUrl = baseUrl,
            )
        }
        val heroStatus = remember(sessions.size, liveTasks) {
            DrawerModelPresenter.heroStatusSummary(
                sessionCount = sessions.size,
                liveTaskCount = liveTasks.size,
                waitingApprovalCount = liveTasks.count { it.taskStatus == TaskStatus.WAITING_APPROVAL },
            )
        }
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
                                onChatPreview = { previewingChat = it },
                                page = menu.page,
                                quickPageOpen = quickPageOpen,
                                onBack = onBack,
                            ) { motion, showRoot, entrance ->
                                item(key = "title") {
                                    val titleText = when {
                                        showRoot -> stringResource(if (liveTasks.isEmpty()) R.string.ui_drawer_title else R.string.ui_live_tasks)
                                        quickPageOpen -> stringResource(R.string.ui_drawer_quick)
                                        menu.page == WingMenuPage.Model -> stringResource(R.string.ui_drawer_section_models)
                                        else -> stringResource(R.string.ui_drawer_section_sessions)
                                    }
                                    ListHeader(
                                        modifier = Modifier.fillMaxWidth().then(
                                            if (showRoot && density.fontScale <= 1.15f) Modifier.height(Wear.Size.Touch)
                                            else if (showRoot) Modifier
                                            else Modifier.clip(CircleShape).clickable(
                                                onClickLabel = stringResource(R.string.ui_drawer_back),
                                                role = Role.Button,
                                                onClick = onBack,
                                            )
                                        ),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.Center,
                                        ) {
                                            if (!showRoot) DrawerIcon(R.drawable.ic_arrow_back_24)
                                            Text(
                                                text = titleText,
                                                style = MaterialTheme.typography.titleSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                textAlign = TextAlign.Center,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            if (!showRoot) Spacer(Modifier.width(24.dp))
                                        }
                                    }
                                }

                                when {
                                    !showRoot && quickPageOpen -> {
                                        val prefs = preferences
                                        if (prefs != null) {
                                            item(key = "quick_context") {
                                                val active = sessions.firstOrNull { it.id == activeSessionId }
                                                val window = modelConfigsById[currentModelName.lowercase()]?.contextWindowTokens
                                                    ?: prefs.contextWindowTokens
                                                ContextEstimate(active, window, projectionLimited)
                                            }
                                            item(key = "quick_actions") {
                                                val goalDraft = stringResource(R.string.ui_agent_goal_draft)
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                    FilledTonalButton(
                                                        onClick = { context.vibrateTick(); onClose(); onCompactNow() },
                                                        enabled = !historyReadOnly,
                                                        modifier = Modifier.weight(1f),
                                                        contentPadding = PaddingValues(horizontal = 4.dp),
                                                        label = {
                                                            DrawerTile(R.string.ui_drawer_compact_now, null) { DrawerIcon(R.drawable.ic_drawer_compress) }
                                                        },
                                                    )
                                                    if (onShortcutDraft != null) {
                                                        Button(
                                                            onClick = { onShortcutDraft(goalDraft) },
                                                            enabled = !historyReadOnly,
                                                            modifier = Modifier.weight(1f),
                                                            contentPadding = PaddingValues(horizontal = 4.dp),
                                                            label = {
                                                                DrawerTile(R.string.ui_agent_goal, null) { DrawerIcon(R.drawable.ic_edit_24) }
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                            if (onShortcutDraft != null) item(key = "quick_templates") {
                                                val planDraft = stringResource(R.string.ui_agent_plan_draft)
                                                val reviewDraft = stringResource(R.string.ui_agent_review_draft)
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                    OutlinedButton(
                                                        onClick = { onShortcutDraft(planDraft) },
                                                        enabled = !historyReadOnly,
                                                        modifier = Modifier.weight(1f),
                                                        contentPadding = PaddingValues(horizontal = 4.dp),
                                                    ) { DrawerActionLabel(R.string.ui_agent_plan) }
                                                    OutlinedButton(
                                                        onClick = { onShortcutDraft(reviewDraft) },
                                                        enabled = !historyReadOnly,
                                                        modifier = Modifier.weight(1f),
                                                        contentPadding = PaddingValues(horizontal = 4.dp),
                                                    ) { DrawerActionLabel(R.string.ui_agent_review) }
                                                }
                                            }
                                            quickSettingsOrder.forEachIndexed { index, row ->
                                                item(key = "quick_${row.name}_$index") {
                                                    SettingsRowFrame(
                                                        index = index + 1,
                                                        motion = motion,
                                                        playEnter = false,
                                                    ) {
                                                        when (row) {
                                                            DrawerQuickRow.Thinking -> SwitchButton(
                                                                checked = thinkingEnabled,
                                                                onCheckedChange = { next ->
                                                                    prefs.defaultThinkingEnabled = next
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                                modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                                                label = {
                                                                    Text(
                                                                        text = stringResource(R.string.settings_row_default_thinking),
                                                                        maxLines = 2,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                    )
                                                                },
                                                            )

                                                            DrawerQuickRow.ReasoningEffort -> FilledTonalButton(
                                                                onClick = {
                                                                    context.vibrateTick()
                                                                    prefs.reasoningEffort = DrawerQuickLabels
                                                                        .nextReasoningEffort(reasoningEffort).name
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                                modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                                                label = {
                                                                    Text(
                                                                        text = stringResource(R.string.settings_row_reasoning_effort),
                                                                        maxLines = 1,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                    )
                                                                },
                                                                secondaryLabel = {
                                                                    Text(
                                                                        text = stringResource(DrawerQuickLabels.reasoningEffortLabel(reasoningEffort)),
                                                                        maxLines = 1,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                    )
                                                                },
                                                            )

                                                            DrawerQuickRow.SubAgent -> SwitchButton(
                                                                checked = subAgentEnabled,
                                                                onCheckedChange = { next ->
                                                                    prefs.subAgentEnabled = next
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                                modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                                                label = {
                                                                    Text(
                                                                        text = stringResource(R.string.ui_drawer_subagent),
                                                                        maxLines = 2,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                    )
                                                                },
                                                            )

                                                            DrawerQuickRow.Mcp -> SwitchButton(
                                                                checked = mcpEnabled,
                                                                onCheckedChange = { next ->
                                                                    prefs.isMcpEnabled = next
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                                modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                                                label = {
                                                                    Text(
                                                                        text = stringResource(R.string.settings_row_mcp_enabled),
                                                                        maxLines = 2,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                    )
                                                                },
                                                            )

                                                            DrawerQuickRow.Sandbox -> FilledTonalButton(
                                                                onClick = {
                                                                    context.vibrateTick()
                                                                    prefs.sandboxLevel =
                                                                        DrawerQuickLabels.nextSandbox(sandboxLevel)
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                                modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                                                label = {
                                                                    Text(
                                                                        text = stringResource(R.string.ui_drawer_sandbox_level),
                                                                        maxLines = 1,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                    )
                                                                },
                                                                secondaryLabel = {
                                                                    Text(
                                                                        text = stringResource(DrawerQuickLabels.sandboxLabel(sandboxLevel)),
                                                                        maxLines = 1,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                    )
                                                                },
                                                            )

                                                            DrawerQuickRow.Approval -> FilledTonalButton(
                                                                onClick = {
                                                                    context.vibrateTick()
                                                                    prefs.toolApprovalPolicy =
                                                                        DrawerQuickLabels.nextApproval(approvalPolicy)
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                                modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                                                label = {
                                                                    Text(
                                                                        text = stringResource(R.string.ui_drawer_tool_approval),
                                                                        maxLines = 1,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                    )
                                                                },
                                                                secondaryLabel = {
                                                                    Text(
                                                                        text = stringResource(DrawerQuickLabels.approvalLabel(approvalPolicy)),
                                                                        maxLines = 1,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                    )
                                                                },
                                                            )

                                                            DrawerQuickRow.AutoSpeak -> SwitchButton(
                                                                checked = autoSpeak,
                                                                onCheckedChange = { next ->
                                                                    prefs.autoSpeakReplies = next
                                                                    SettingsChangeBus.bump()
                                                                    prefRevision++
                                                                },
                                                                modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                                                label = {
                                                                    Text(
                                                                        text = stringResource(R.string.settings_row_auto_speak),
                                                                        maxLines = 2,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                    )
                                                                },
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    !showRoot && menu.page == WingMenuPage.Model -> {
                                        if (!hasModels) item(key = "empty_models") {
                                            FilledTonalButton(
                                                modifier = Modifier.fillMaxWidth(),
                                                onClick = onOpenSettings,
                                                icon = { DrawerIcon(R.drawable.ic_drawer_settings) },
                                                label = { Text(stringResource(R.string.ui_drawer_settings)) },
                                                secondaryLabel = { Text(stringResource(R.string.ui_drawer_no_models)) },
                                            )
                                        }
                                        if (hasModels) {
                                            val scrollEffects = availableModels.size > 2
                                            val selectedIdx = selectedChoiceIndex(availableModels, currentModelName)
                                            items(
                                                count = availableModels.size,
                                                key = { idx -> "model_${availableModels[idx]}" },
                                            ) { index ->
                                                val modelId = availableModels[index]
                                                val isSelected = index == selectedIdx
                                                val meta = remember(modelId, modelConfigsById, baseUrl, isSelected) {
                                                    DrawerModelPresenter.projectModel(
                                                        modelId = modelId,
                                                        config = modelConfigsById[modelId.lowercase()],
                                                        baseUrl = baseUrl,
                                                        isActiveModel = isSelected,
                                                    )
                                                }
                                                ModelChoiceCard(
                                                    meta = meta,
                                                    isSelected = isSelected,
                                                    modifier = Modifier
                                                        .then(if (scrollEffects) Modifier.transformedHeight(this, listMotion) else Modifier)
                                                        .animateItem(
                                                            fadeInSpec = itemFadeInSpec,
                                                            placementSpec = itemPlacementSpec,
                                                            fadeOutSpec = itemFadeOutSpec,
                                                        )
                                                        .graphicsLayer {
                                                            val progress = WingMenuTransformMath.childProgress(
                                                                entrance.value, index, SilkyMotions.M3e.enterMaxIndex,
                                                            )
                                                            translationY = WingMenuTransformMath.ChildRiseDp.toPx() * (1f - progress)
                                                        },
                                                    transformation = if (scrollEffects) SurfaceTransformation(listMotion) else null,
                                                    onClick = { onSelectModel?.invoke(modelId) },
                                                )
                                            }
                                        }
                                    }

                                    !showRoot && menu.page == WingMenuPage.Session -> {
                                        if (history != null && onHistoryQuery != null) {
                                            item(key = "history_search") {
                                                SettingsRowFrame(index = 1, motion = motion, playEnter = false) {
                                                    HistorySearchBar(
                                                        query = history.query,
                                                        onQueryChange = onHistoryQuery,
                                                    )
                                                }
                                            }
                                        }
                                        if (page != null && (page.previousOffset != null || page.nextOffset != null)) {
                                            item(key = "history_navigation") {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.spacedBy(Wear.Space.Xs),
                                                ) {
                                                    page.previousOffset?.let { offset ->
                                                        OutlinedButton(
                                                            onClick = { onHistoryPage(offset) },
                                                            modifier = Modifier.weight(1f).heightIn(min = SettingsLayout.RowMinHeight),
                                                        ) {
                                                            Text(
                                                                text = stringResource(R.string.ui_history_previous),
                                                                textAlign = TextAlign.Center,
                                                                modifier = Modifier.fillMaxWidth(),
                                                            )
                                                        }
                                                    }
                                                    page.nextOffset?.let { offset ->
                                                        OutlinedButton(
                                                            onClick = { onHistoryPage(offset) },
                                                            modifier = Modifier.weight(1f).heightIn(min = SettingsLayout.RowMinHeight),
                                                        ) {
                                                            Text(
                                                                text = stringResource(R.string.ui_history_next),
                                                                textAlign = TextAlign.Center,
                                                                modifier = Modifier.fillMaxWidth(),
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        item(key = "session_actions") {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Button(
                                                    onClick = { context.vibrateTick(); onCreateSession() },
                                                    enabled = !historyReadOnly,
                                                    modifier = Modifier.weight(1f).heightIn(min = SettingsLayout.RowMinHeight),
                                                    contentPadding = PaddingValues(horizontal = 4.dp),
                                                    label = {
                                                        DrawerTile(R.string.ui_drawer_new_chat, null) { DrawerIcon(R.drawable.ic_drawer_add) }
                                                    },
                                                )
                                                FilledTonalButton(
                                                    onClick = { context.vibrateTick(); onCompactNow() },
                                                    enabled = !historyReadOnly,
                                                    modifier = Modifier.weight(1f).heightIn(min = SettingsLayout.RowMinHeight),
                                                    contentPadding = PaddingValues(horizontal = 4.dp),
                                                    label = {
                                                        DrawerTile(R.string.ui_drawer_compact_now, null) { DrawerIcon(R.drawable.ic_drawer_compress) }
                                                    },
                                                )
                                            }
                                        }
                                        if (history != null) {
                                            if (history.loading) item(key = "history_loading") {
                                                Card(
                                                    onClick = {},
                                                    enabled = false,
                                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                                                    contentPadding = SettingsLayout.RowContentPadding,
                                                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.ui_history_loading),
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                            if (history.pageFailed) item(key = "history_retry") {
                                                OutlinedButton(
                                                    onClick = { onHistoryPage(history.requestedOffset) },
                                                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                                    label = {
                                                        Text(
                                                            text = stringResource(R.string.ui_history_page_failed),
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    },
                                                    secondaryLabel = {
                                                        Text(stringResource(R.string.ui_history_retry))
                                                    },
                                                )
                                            }
                                            if (history.selectionFailed) item(key = "history_open_failed") {
                                                TitleCard(
                                                    title = { Text(stringResource(R.string.ui_history_open_failed)) },
                                                    subtitle = { Text(stringResource(R.string.ui_history_open_retry)) },
                                                    colors = CardDefaults.cardColors(containerColor = dangerContainerColor()),
                                                    contentPadding = SettingsLayout.RowContentPadding,
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                            }
                                            if (historyReadOnly) item(key = "history_read_only") {
                                                TitleCard(
                                                    title = { Text(stringResource(R.string.ui_history_read_only)) },
                                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                                                    contentPadding = SettingsLayout.RowContentPadding,
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                            } else if (page?.limited == true) item(key = "history_limited") {
                                                TitleCard(
                                                    title = { Text(stringResource(R.string.ui_history_limited)) },
                                                    subtitle = { Text(stringResource(R.string.ui_history_originals_kept)) },
                                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                                                    contentPadding = SettingsLayout.RowContentPadding,
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                            }
                                            if (page != null) {
                                                if (visibleSessions.isEmpty()) item(key = "history_empty") {
                                                    TitleCard(
                                                        title = { Text(stringResource(R.string.ui_history_empty)) },
                                                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                                                        contentPadding = SettingsLayout.RowContentPadding,
                                                        modifier = Modifier.fillMaxWidth(),
                                                    )
                                                } else item(key = "history_range") {
                                                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                                                        Text(
                                                            text = stringResource(
                                                                R.string.ui_history_range,
                                                                page.offset + 1,
                                                                page.offset + visibleSessions.size,
                                                            ),
                                                            textAlign = TextAlign.Center,
                                                            modifier = Modifier.fillMaxWidth(),
                                                        )
                                                    }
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
                                        item(key = "session_settings") {
                                            SettingsRowFrame(
                                                index = visibleSessions.size + 3,
                                                motion = motion,
                                                playEnter = false,
                                            ) {
                                                FilledTonalButton(
                                                    onClick = {
                                                        context.vibrateTick()
                                                        onOpenSettings()
                                                    },
                                                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                                    label = {
                                                        Text(
                                                            text = stringResource(R.string.ui_drawer_settings),
                                                            textAlign = TextAlign.Center,
                                                            maxLines = 1,
                                                            modifier = Modifier.fillMaxWidth(),
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                    }

                                    else -> {
                                        liveTasks.forEachIndexed { index, task ->
                                            item(key = "live_${task.id}") {
                                                SettingsRowFrame(index = index + 1, motion = motion, playEnter = false) {
                                                    val waiting = task.taskStatus == TaskStatus.WAITING_APPROVAL
                                                    Column(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                                    ) {
                                                        TitleCard(
                                                            onClick = {
                                                                context.vibrateTick()
                                                                onOpenTask(task.id)
                                                            },
                                                            title = {
                                                                Text(
                                                                    text = task.title,
                                                                    maxLines = 1,
                                                                    overflow = TextOverflow.Ellipsis,
                                                                )
                                                            },
                                                            subtitle = {
                                                                Text(
                                                                    text = stringResource(
                                                                        if (waiting) R.string.ui_live_waiting
                                                                        else taskPhases[task.id] ?: R.string.ui_live_running
                                                                    ),
                                                                    maxLines = 1,
                                                                )
                                                            },
                                                            colors = CardDefaults.cardColors(
                                                                containerColor = if (waiting) dangerContainerColor()
                                                                else MaterialTheme.colorScheme.secondaryContainer,
                                                            ),
                                                            contentPadding = SettingsLayout.RowContentPadding,
                                                            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight),
                                                        )
                                                        if (onStopTask != null) {
                                                            OutlinedButton(
                                                                onClick = { onStopTask(task.id) },
                                                                colors = dangerButtonColors(),
                                                                modifier = Modifier.fillMaxWidth().heightIn(min = Wear.Size.Touch),
                                                                label = {
                                                                    Text(
                                                                        text = stringResource(R.string.ui_bottom_stop),
                                                                        textAlign = TextAlign.Center,
                                                                        modifier = Modifier.fillMaxWidth(),
                                                                    )
                                                                },
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        item(key = "root_switchers") {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                val largeText = density.fontScale > 1.15f
                                                val tile = Modifier.weight(1f).heightIn(min = if (screenMetrics.isCompact) 72.dp else 76.dp)
                                                Button(
                                                    modifier = tile,
                                                    shape = RoundedCornerShape(28.dp, 12.dp, 12.dp, 28.dp),
                                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                                    onClick = {
                                                        context.vibrateTick()
                                                        menu = WingMenuHierarchy.enter(menu, WingMenuPage.Model)
                                                    },
                                                ) {
                                                    DrawerTile(
                                                        title = R.string.ui_drawer_section_models,
                                                        subtitle = activeModelLabel.takeUnless { largeText },
                                                    ) { BrandMarkBadge(activeMeta.badge, 24.dp, monochrome = true) }
                                                }
                                                FilledTonalButton(
                                                    modifier = tile,
                                                    shape = RoundedCornerShape(12.dp, 28.dp, 28.dp, 12.dp),
                                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                                    onClick = {
                                                        context.vibrateTick()
                                                        menu = WingMenuHierarchy.enter(menu, WingMenuPage.Session)
                                                        onShowHistory()
                                                    },
                                                ) {
                                                    DrawerTile(
                                                        title = R.string.ui_drawer_section_sessions,
                                                        subtitle = if (largeText) null else stringResource(
                                                            R.string.ui_drawer_sessions_count, heroStatus.sessionCount,
                                                        ),
                                                    ) { DrawerIcon(R.drawable.ic_drawer_chat_bubble_outline) }
                                                }
                                            }
                                        }
                                        if (preferences != null) item(key = "root_AgentQuick") {
                                            DrawerShortcut(
                                                R.string.ui_drawer_quick, R.drawable.ic_drawer_bolt, 2, motion,
                                            ) { quickPageOpen = true }
                                        }
                                        item(key = "owner_artifacts") {
                                            DrawerShortcut(
                                                R.string.settings_owner_artifacts, R.drawable.ic_drawer_folder_open, 3, motion,
                                            ) { artifactsOpen = true }
                                        }
                                        item(key = "root_Settings") {
                                            DrawerShortcut(
                                                R.string.ui_drawer_settings, R.drawable.ic_drawer_settings, 4, motion, onOpenSettings,
                                            )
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
    onChatPreview: (Boolean) -> Unit,
    page: WingMenuPage,
    quickPageOpen: Boolean,
    onBack: () -> Unit,
    content: TransformingLazyColumnScope.(SilkyMotion, Boolean, State<Float>) -> Unit,
) {
    val atRoot = page == WingMenuPage.Root && !quickPageOpen
    // 手势宿主不随层级重建。根页右滑时透出真实聊天，子页预览同一份根列表位置。
    SwipeToDismissBox(
        onDismissed = onBack,
        backgroundScrimColor = if (atRoot) Color.Transparent else MaterialTheme.colorScheme.background,
    ) { isBackground ->
        if (isBackground && atRoot) {
            DisposableEffect(Unit) {
                onChatPreview(true)
                onDispose { onChatPreview(false) }
            }
            return@SwipeToDismissBox
        }
        key(page, quickPageOpen) {
            val showRoot = atRoot || isBackground
            val compactRoot = showRoot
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
                    centerLastRowHeight = if (showRoot) Wear.Size.Touch else null,
                    showTimeText = false,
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
    var confirmDialogVisible by remember(session.id, onDelete != null, opening, unavailable) { mutableStateOf(false) }

    val subtitleText = when {
        opening -> stringResource(R.string.ui_history_opening)
        recoveryStatus == HistoryRecoveryStatus.TOO_LARGE -> stringResource(R.string.ui_history_too_large)
        recoveryStatus == HistoryRecoveryStatus.DAMAGED -> stringResource(R.string.ui_history_damaged)
        unavailable -> stringResource(R.string.ui_history_unavailable)
        recoveryStatus == HistoryRecoveryStatus.BACKUP -> stringResource(R.string.ui_history_backup)
        else -> null
    }
    val containerColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val contentColor = if (isSelected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    TitleCard(
        onClick = onClick,
        enabled = !unavailable && !opening,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Wear.Space.Sm),
            ) {
                Text(
                    text = session.title,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (onDelete != null && !opening) {
                    DeleteButton(onClick = { confirmDialogVisible = true })
                }
            }
        },
        time = if (!unavailable && !opening) ({ Text(timeStr) }) else null,
        subtitle = subtitleText?.let { text -> { Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
            titleColor = contentColor,
            subtitleColor = contentColor.copy(alpha = 0.8f),
            timeColor = contentColor.copy(alpha = 0.72f),
        ),
        contentPadding = SettingsLayout.RowContentPadding,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SettingsLayout.RowMinHeight)
            .semantics { this.selected = isSelected },
    )

    AlertDialog(
        visible = confirmDialogVisible,
        onDismissRequest = { confirmDialogVisible = false },
        title = {
            Text(
                text = stringResource(R.string.ui_drawer_delete_confirm),
                textAlign = TextAlign.Center,
            )
        },
        text = {
            Text(
                text = session.title,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(
                onClick = {
                    confirmDialogVisible = false
                    onDelete?.invoke()
                },
            )
        },
        dismissButton = {
            AlertDialogDefaults.DismissButton(onClick = { confirmDialogVisible = false })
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
private fun ContextEstimate(session: ChatSession?, window: Int, limited: Boolean) {
    val messages = session?.history.orEmpty()
    var estimate by remember(session?.id, messages) { mutableStateOf<Int?>(null) }
    LaunchedEffect(session?.id, messages) {
        if (messages.isNotEmpty()) {
            estimate = withContext(Dispatchers.Default) { ContextCompactor.estimateTokens(messages) }
        }
    }
    val used = estimate
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            when {
                limited -> stringResource(R.string.ui_agent_partial)
                used != null && window > 0 -> stringResource(
                    R.string.ui_agent_percent, (used.toLong() * 100 / window).toInt()
                )
                else -> stringResource(R.string.ui_agent_usage)
            },
            style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center,
        )
        Text(
            if (used == null) stringResource(R.string.ui_agent_window, window)
            else stringResource(R.string.ui_agent_tokens, used, window),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun DrawerTile(title: Int, subtitle: String?, icon: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        icon()
        DrawerActionLabel(title)
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun DrawerIcon(resource: Int) {
    Icon(painterResource(resource), contentDescription = null, modifier = Modifier.size(24.dp))
}

@Composable
private fun DrawerLabel(resource: Int) {
    Text(stringResource(resource), maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun DrawerActionLabel(resource: Int) {
    Text(
        stringResource(resource),
        style = MaterialTheme.typography.labelMedium,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun DrawerShortcut(
    title: Int,
    icon: Int,
    index: Int,
    motion: SilkyMotion,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    SettingsRowFrame(index = index, motion = motion, playEnter = false) {
        FilledTonalButton(
            onClick = { context.vibrateTick(); onClick() },
            modifier = Modifier.fillMaxWidth().heightIn(min = Wear.Size.Touch),
            icon = { DrawerIcon(icon) },
            label = { DrawerLabel(title) },
        )
    }
}

@Composable
private fun ModelChoiceCard(
    modifier: Modifier,
    transformation: SurfaceTransformation?,
    meta: DrawerModelMeta,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val secondary = buildList {
        if (meta.showSecondaryId) add(meta.modelId)
        meta.capabilities.forEach { add(it.label) }
        meta.contextLabel?.let { add(it) }
    }.joinToString(" · ")

    RadioButton(
        transformation = transformation,
        selected = isSelected,
        onSelect = {
            context.vibrateTick()
            onClick()
        },
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = SettingsLayout.RowMinHeight),
        icon = {
            BrandMarkBadge(badge = meta.badge, size = 24.dp)
        },
        label = {
            Text(
                text = meta.displayLabel,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        secondaryLabel = if (secondary.isNotEmpty()) {
            {
                Text(
                    text = secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else null,
    )
}

private val OfficialLightBacking = Color(0xFFEDF0F5)

@Composable
private fun BrandMarkBadge(badge: DrawerModelBadge, size: Dp, monochrome: Boolean = false) {
    when {
        !monochrome && badge.useBrandMark && badge.brand.officialRes != 0 -> {
            if (badge.brand.officialNeedsLightBacking) {
                Box(
                    modifier = Modifier
                        .size(size)
                        .clip(CircleShape)
                        .background(OfficialLightBacking)
                        .padding(4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painterResource(badge.brand.officialRes),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            } else {
                Image(
                    painter = painterResource(badge.brand.officialRes),
                    contentDescription = null,
                    modifier = Modifier.size(size),
                )
            }
        }
        badge.useBrandMark && badge.brand.markRes != 0 -> {
            Icon(
                painter = painterResource(badge.brand.markRes),
                contentDescription = null,
                tint = if (monochrome) LocalContentColor.current else badge.brand.accent,
                modifier = Modifier.size(size),
            )
        }
        else -> {
            Text(
                text = badge.initial,
                style = MaterialTheme.typography.labelLarge,
                color = if (monochrome) LocalContentColor.current else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun HistorySearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val hasInput = query.isNotEmpty()
    val clearDescription = stringResource(R.string.ui_history_search_clear)
    val shape = MaterialTheme.shapes.large
    // Wear Compose Material 3 1.7.1 has no TextField; wrap BasicTextField in official M3 surface tokens.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SettingsLayout.RowMinHeight)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(
                width = if (focused) 1.5.dp else 1.dp,
                color = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                shape = shape,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier
                .weight(1f)
                .onFocusChanged { focused = it.isFocused },
            singleLine = true,
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                color = MaterialTheme.colorScheme.onSurface,
            ),
            decorationBox = { field ->
                Box(
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsLayout.RowMinHeight)
                        .padding(start = Wear.Space.Md, end = if (hasInput) Wear.Space.Xs else Wear.Space.Md),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (query.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            DrawerIcon(R.drawable.ic_drawer_search)
                            Text(
                                text = stringResource(R.string.ui_history_search_title),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    field()
                }
            },
        )
        if (hasInput) {
            IconButton(
                onClick = { onQueryChange("") },
                modifier = Modifier
                    .size(Wear.Size.Touch)
                    .semantics {
                        role = Role.Button
                        contentDescription = clearDescription
                    },
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_close_24),
                    contentDescription = clearDescription,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun DeleteButton(onClick: () -> Unit) {
    val deleteDescription = stringResource(R.string.ui_drawer_delete_session)
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(Wear.Size.Touch)
            .semantics {
                role = Role.Button
                contentDescription = deleteDescription
            },
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_delete_24),
            contentDescription = deleteDescription,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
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

// Keep delegation and permission controls adjacent, ahead of integrations and audio.
private val quickSettingsOrder = listOf(
    DrawerQuickRow.Thinking, DrawerQuickRow.ReasoningEffort, DrawerQuickRow.SubAgent,
    DrawerQuickRow.Sandbox, DrawerQuickRow.Approval, DrawerQuickRow.Mcp, DrawerQuickRow.AutoSpeak,
)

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
internal enum class DrawerCapabilityTag(val label: String) {
    VISION("Vision"),
    THINKING("Think"),
    TOOLS("Tools"),
}

internal enum class DrawerTaskState { IDLE, RUNNING, WAITING_APPROVAL }

internal data class DrawerHeroStatus(
    val sessionCount: Int,
    val liveTaskCount: Int,
    val waitingApprovalCount: Int,
    val taskState: DrawerTaskState,
)

internal data class DrawerModelBadge(
    val brand: BrandId,
    val initial: String,
    val useBrandMark: Boolean,
)

internal data class DrawerModelMeta(
    val modelId: String,
    val displayLabel: String,
    val badge: DrawerModelBadge,
    val capabilities: List<DrawerCapabilityTag>,
    val contextLabel: String?,
) {
    val showSecondaryId: Boolean
        get() = modelId.isNotBlank() && displayLabel != modelId
}

/** Pure projection helpers for drawer hero status, brand badges, and explicit model capabilities. */
internal object DrawerModelPresenter {

    fun resolveBrand(
        modelId: String,
        config: ModelConfig? = null,
        baseUrl: String = "",
        isActiveModel: Boolean = false,
    ): BrandId {
        val byModel = BrandId.fromEndpoint("", modelId)
        if (byModel != BrandId.UNKNOWN) return byModel
        if (config != null) {
            when (config.protocol) {
                ApiProtocol.ANTHROPIC_MESSAGES -> return BrandId.ANTHROPIC
                ApiProtocol.GEMINI_NATIVE -> return BrandId.GEMINI
                ApiProtocol.OPENAI_RESPONSES, ApiProtocol.AZURE_OPENAI -> return BrandId.OPENAI
                ApiProtocol.OPENAI_CHAT -> Unit
            }
        }
        if (isActiveModel && baseUrl.isNotBlank()) {
            return BrandId.fromEndpoint(baseUrl, modelId)
        }
        return BrandId.UNKNOWN
    }

    fun fallbackInitial(modelId: String, displayLabel: String = ""): String {
        val source = displayLabel.ifBlank { modelId }.substringAfterLast('/').trim()
        val ch = source.firstOrNull { it.isLetterOrDigit() } ?: return "?"
        return ch.uppercaseChar().toString()
    }

    fun badgeOf(
        modelId: String,
        displayLabel: String = "",
        config: ModelConfig? = null,
        baseUrl: String = "",
        isActiveModel: Boolean = false,
    ): DrawerModelBadge {
        val brand = BrandId.fromModelFirst(modelId, "").takeIf { it != BrandId.UNKNOWN }
            ?: displayLabel.takeIf { it.isNotBlank() && it != modelId }
                ?.let { BrandId.fromModelFirst(it, "") }
                ?.takeIf { it != BrandId.UNKNOWN }
            ?: resolveBrand(
                modelId = modelId,
                config = config,
                baseUrl = baseUrl,
                isActiveModel = isActiveModel,
            ).takeIf { it != BrandId.UNKNOWN }
            ?: BrandId.fromModelFirst(modelId, baseUrl)
        return DrawerModelBadge(
            brand = brand,
            initial = fallbackInitial(modelId = modelId, displayLabel = displayLabel),
            useBrandMark = brand != BrandId.UNKNOWN && brand.preferredMarkRes != 0,
        )
    }

    /** Only projects explicit true flags from [ModelConfig]; never guesses capabilities when missing. */
    fun capabilityTags(config: ModelConfig?): List<DrawerCapabilityTag> {
        if (config == null) return emptyList()
        return buildList {
            if (config.supportsVision == true) add(DrawerCapabilityTag.VISION)
            if (config.supportsThinking == true) add(DrawerCapabilityTag.THINKING)
            if (config.supportsToolCall == true) add(DrawerCapabilityTag.TOOLS)
        }
    }

    fun formatContextWindow(tokens: Int?): String? {
        if (tokens == null || tokens <= 0) return null
        return when {
            tokens >= 1_000_000 -> formatCompact(tokens / 1_000_000.0, "M")
            tokens >= 1_000 -> formatCompact(tokens / 1_000.0, "K")
            else -> tokens.toString()
        }
    }

    private fun formatCompact(value: Double, suffix: String): String {
        val rounded = value.toLong()
        return if (value == rounded.toDouble()) {
            "$rounded$suffix"
        } else {
            String.format(Locale.US, "%.1f%s", value, suffix).replace(".0$suffix", suffix)
        }
    }

    fun projectModel(
        modelId: String,
        config: ModelConfig? = null,
        baseUrl: String = "",
        isActiveModel: Boolean = false,
    ): DrawerModelMeta {
        val displayLabel = if (config != null && config.displayName.isNotBlank() && config.displayName != config.id) {
            config.displayName
        } else {
            ModelLabels.label(modelId).ifBlank { modelId }
        }
        return DrawerModelMeta(
            modelId = modelId,
            displayLabel = displayLabel,
            badge = badgeOf(
                modelId = modelId,
                displayLabel = displayLabel,
                config = config,
                baseUrl = baseUrl,
                isActiveModel = isActiveModel,
            ),
            capabilities = capabilityTags(config),
            contextLabel = formatContextWindow(config?.contextWindowTokens),
        )
    }

    fun projectActiveModel(
        currentModelName: String,
        availableModels: List<String>,
        configsById: Map<String, ModelConfig>,
        baseUrl: String,
    ): DrawerModelMeta {
        val effectiveId = currentModelName.trim().ifEmpty {
            availableModels.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        }
        return projectModel(
            modelId = effectiveId,
            config = configsById[effectiveId.lowercase()],
            baseUrl = baseUrl,
            isActiveModel = true,
        )
    }

    fun heroStatusSummary(
        sessionCount: Int,
        liveTaskCount: Int,
        waitingApprovalCount: Int,
    ): DrawerHeroStatus {
        val safeSessions = sessionCount.coerceAtLeast(0)
        val safeLive = liveTaskCount.coerceAtLeast(0)
        val safeWaiting = waitingApprovalCount.coerceAtLeast(0)
        val state = when {
            safeWaiting > 0 -> DrawerTaskState.WAITING_APPROVAL
            safeLive > 0 -> DrawerTaskState.RUNNING
            else -> DrawerTaskState.IDLE
        }
        return DrawerHeroStatus(
            sessionCount = safeSessions,
            liveTaskCount = safeLive,
            waitingApprovalCount = safeWaiting,
            taskState = state,
        )
    }
}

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
