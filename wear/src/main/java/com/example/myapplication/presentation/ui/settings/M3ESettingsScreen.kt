package com.example.myapplication.presentation.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.presentation.RotaryBus
import com.example.myapplication.presentation.ui.scroll.SilkyMotions

/** M3E 页的表冠阀门持有者：与终端页互斥地各自持有，退出必须释放。 */
private const val M3EValveOwner = "settings-m3e"

/** 三层路由：分区列表 → 分区内的行 → 单项详情页。 */
internal sealed interface M3ERoute {
    data object Sections : M3ERoute
    data class Section(val id: SettingsSectionId) : M3ERoute
    data class Detail(val key: SettingsKey) : M3ERoute
    data class ModelNumber(val key: SettingsKey, val parentKey: SettingsKey) : M3ERoute
}

private class SectionScale {
    var scale = 1f
    var distance = 0f
}

internal fun initialRouteFor(initialSection: SettingsSectionId?): M3ERoute =
    if (initialSection == null) M3ERoute.Sections else M3ERoute.Section(initialSection)

private fun M3ERoute.depth(): Int = when (this) {
    M3ERoute.Sections -> SettingsRouteDepth.Sections
    is M3ERoute.Section -> SettingsRouteDepth.Section
    is M3ERoute.Detail -> SettingsRouteDepth.Detail
    is M3ERoute.ModelNumber -> SettingsRouteDepth.Detail + 1
}

/**
 * 官方 M3E 外观的设置页（莫奈动态色彩 + 60fps 单胶囊 GPU 变形 + 触摸/表冠双模曲线）。
 */
/** M3E 连接页收敛叠罗汉的 3 行模型入口为 1 枚统一模型中心，其余分区原样返回。 */
internal fun consolidatedM3eItems(section: SettingSection): List<SettingItem> =
    if (section.id == SettingsSectionId.CONNECTION) {
        section.items.filterNot {
            it.key == SettingsKey.FETCH_MODELS || it.key == SettingsKey.MODEL_CONFIG
        }
    } else {
        section.items
    }

@Composable
fun M3ESettingsScreen(
    store: SettingsStore,
    onBack: () -> Unit,
    initialSection: SettingsSectionId? = null,
    migrationAvailable: Boolean = false,
    initialValues: SettingsValues? = null,
) {
    val context = LocalContext.current
    var values by remember(store) { mutableStateOf(initialValues ?: store.uiSnapshot()) }
    val sections = remember(values, migrationAvailable) { buildSettingsSections(values, migrationAvailable) }
    var route by remember(initialSection) { mutableStateOf(initialRouteFor(initialSection)) }
    val sectionsState = rememberTransformingLazyColumnState()
    val sectionScrollStates = remember { mutableMapOf<SettingsSectionId, TransformingLazyColumnState>() }
    val sectionCoordinates = remember { mutableMapOf<SettingsSectionId, LayoutCoordinates>() }
    val sectionOrigins = remember { mutableMapOf<SettingsSectionId, PillMorphOrigin>() }
    val sectionScaleMetrics = remember { mutableMapOf<SettingsSectionId, SectionScale>() }
    var hasVisitedSections by remember { mutableStateOf(false) }
    val pullProgress = remember { mutableFloatStateOf(0f) }
    var pillOrigin by remember { mutableStateOf<PillMorphOrigin?>(null) }
    val pillController = remember { PillMorphController() }

    pillController.liveOriginProvider = { sectionId ->
        val cached = sectionOrigins[sectionId] ?: pillOrigin?.takeIf { it.sectionId == sectionId }
        val coords = sectionCoordinates[sectionId]
        if (cached != null && coords != null && coords.isAttached && coords.size.width > 0) {
            // localToRoot 包含祖先图层的实际变换。保留完整布局尺寸，避免视口裁断和重复缩放。
            val width = coords.size.width.toFloat()
            val height = coords.size.height.toFloat()
            val center = coords.localToRoot(Offset(width / 2f, height / 2f))
            val scale = (coords.localToRoot(Offset(width, 0f)).x - coords.localToRoot(Offset.Zero).x) / width
            cached.copyBoundsAndMetrics(
                boundsInRoot = Rect(
                    center.x - width / 2f, center.y - height / 2f,
                    center.x + width / 2f, center.y + height / 2f,
                ),
                visualScale = scale,
                startEdgeAlpha = SilkyMotions.edgeAlpha(sectionScaleMetrics[sectionId]?.distance ?: 0f, SilkyMotions.M3e),
            )
        } else {
            pillOrigin?.takeIf { it.sectionId == sectionId } ?: cached
        }
    }

    fun refresh() {
        values = store.uiSnapshot()
    }
    val requestBackgroundTaskChange = rememberBackgroundTaskToggle(store) { refresh() }

    LaunchedEffect(store, route) {
        val current = route
        if (current != M3ERoute.Sections) hasVisitedSections = true
        // Local edits refresh at their write sites. Only these destinations need
        // fresh runtime observations or profile edits made outside SettingsStore.
        when (current) {
            is M3ERoute.Section -> {
                if (current.id == SettingsSectionId.RUNTIME ||
                    current.id == SettingsSectionId.CONNECTION ||
                    current.id == SettingsSectionId.CONSOLE
                ) refresh()
                if (current.id == SettingsSectionId.DIAGNOSTICS ||
                    current.id == SettingsSectionId.REMINDERS ||
                    current.id == SettingsSectionId.RUNTIME
                ) {
                    // Refresh moved action labels via full read until SettingsStore updates its section filter.
                    store.refreshActionLabels(null)
                    values = store.withActionLabels(values)
                }
            }
            is M3ERoute.Detail -> if (current.key == SettingsKey.EXECUTION_PROFILE ||
                current.key == SettingsKey.CONSOLE) refresh()
            else -> Unit
        }
    }

    DisposableEffect(Unit) {
        RotaryBus.acquire(M3EValveOwner)
        onDispose { RotaryBus.release(M3EValveOwner) }
    }

    val goBack: () -> Unit = {
        context.vibrateTick()
        route = when (val current = route) {
            M3ERoute.Sections -> {
                onBack()
                M3ERoute.Sections
            }
            is M3ERoute.Section -> M3ERoute.Sections
            is M3ERoute.Detail -> sections.sectionOfKey(current.key)?.let { M3ERoute.Section(it.id) }
                ?: M3ERoute.Sections
            is M3ERoute.ModelNumber -> M3ERoute.Detail(current.parentKey)
        }
    }
    BackHandler(onBack = goBack)

    SettingsRouteHost(
        target = route,
        modifier = Modifier
            .fillMaxSize()
            .settingsGestureBack(
                enabled = true,
                isAtTop = { route == M3ERoute.Sections && !sectionsState.canScrollBackward },
                onBack = goBack,
                pullProgress = pullProgress,
            ),
        motionOf = { from, to -> routeMotion(from.depth(), to.depth()) },
        pillOrigin = pillOrigin,
        sectionIdOf = { r -> (r as? M3ERoute.Section)?.id },
        isSectionsRoot = { r -> r is M3ERoute.Sections },
        pillController = pillController,
    ) { current ->
        when (current) {
            M3ERoute.Sections -> M3ESectionsPage(
                sections = sections,
                values = values,
                state = sectionsState,
                sectionCoordinates = sectionCoordinates,
                sectionOrigins = sectionOrigins,
                sectionScaleMetrics = sectionScaleMetrics,
                playEnter = !hasVisitedSections,
                pullProgress = pullProgress,
                pillController = pillController,
                onOpen = { sectionId, origin ->
                    context.vibrateTick()
                    // 主页打开是新的一次访问。详情返回沿用这次访问的列表位置。
                    sectionScrollStates[sectionId] = TransformingLazyColumnState()
                    pillOrigin = origin
                    route = M3ERoute.Section(sectionId)
                },
                onBack = {
                    context.vibrateTick()
                    onBack()
                },
            )

            is M3ERoute.Section -> {
                val section = sections.firstOrNull { it.id == current.id }
                if (section == null) {
                    route = M3ERoute.Sections
                } else {
                    val sectionListState = sectionScrollStates.getOrPut(section.id) {
                        TransformingLazyColumnState()
                    }
                    M3ESectionPage(
                        section = section,
                        values = values,
                        listState = sectionListState,
                        pillController = pillController,
                        onToggle = { key, on ->
                            if (key == SettingsKey.BACKGROUND_TASKS) {
                                requestBackgroundTaskChange(on)
                            } else {
                                store.applyToggle(key, on)
                                refresh()
                            }
                        },
                        onOpenDetail = {
                            // 「重看新手引导」没有可看的详情页：点下去是一条就地命令，
                            // 直接置回开关让主界面切屏，不铺一层只有一颗按钮的子页。
                            val actionId = (sections.itemOf(it)?.control as? SettingControl.Action)?.actionId
                            context.vibrateTick()
                            if (actionId == ACTION_REPLAY_ONBOARDING) {
                                store.replayOnboarding()
                                refresh()
                            } else {
                                route = M3ERoute.Detail(it)
                            }
                        },
                        onBack = {
                            context.vibrateTick()
                            route = M3ERoute.Sections
                        },
                    )
                }
            }

            is M3ERoute.Detail -> {
                val item = sections.itemOf(current.key)
                if (item == null) {
                    route = M3ERoute.Sections
                } else {
                    val back = {
                        context.vibrateTick()
                        route = sections.sectionOfKey(item.key)?.let { M3ERoute.Section(it.id) }
                            ?: M3ERoute.Sections
                    }
                    when (val control = item.control) {
                        is SettingControl.Number -> M3ENumberPage(
                            item = item,
                            control = control,
                            onValueChange = { next ->
                                store.applyNumber(item.key, next)
                                refresh()
                            },
                            onBack = back,
                        )

                        is SettingControl.Choice -> when (item.key) {
                            SettingsKey.PROVIDER_PROFILE -> M3EProviderProfilesPage(
                                item = item,
                                control = control,
                                onPick = { picked ->
                                    store.applyChoice(item.key, picked)
                                    refresh()
                                    back()
                                },
                                onCreateProvider = { name ->
                                    val created = store.createProviderProfileFromCurrent(name)
                                    refresh()
                                    created
                                },
                                onDeleteProvider = { id ->
                                    val removed = store.deleteProviderProfile(id)
                                    refresh()
                                    removed
                                },
                                onBack = back,
                            )

                            SettingsKey.MODEL -> {
                                val tuningControl = (sections.itemOf(SettingsKey.MODEL_CONFIG)?.control
                                    as? SettingControl.ModelTuning)
                                    ?: SettingControl.ModelTuning(
                                        modelId = values.modelName,
                                        supportsToolCall = true,
                                        supportsVision = false,
                                        supportsThinking = false,
                                        effort = ReasoningEffort.NONE,
                                        tempOverride = null,
                                        topPOverride = null,
                                    )
                                M3EModelHubPage(
                                    item = item,
                                    choiceControl = control,
                                    tuningControl = tuningControl,
                                    fetchStatus = values.fetchModelsStatus,
                                    onSelectModel = { modelId ->
                                        store.applyChoice(SettingsKey.MODEL, modelId)
                                        refresh()
                                    },
                                    onAddCustomModel = { modelId ->
                                        val added = store.addCustomModel(modelId)
                                        if (added) {
                                            store.applyChoice(SettingsKey.MODEL, modelId.trim())
                                            refresh()
                                        }
                                        added
                                    },
                                    onFetchModels = {
                                        val outcome = store.fetchRemoteModels()
                                        refresh()
                                        outcome
                                    },
                                    onSaveTuning = { next ->
                                        store.saveModelConfig(next)
                                        refresh()
                                    },
                                    onOpenNumber = { numberKey ->
                                        route = M3ERoute.Detail(numberKey)
                                    },
                                    onOpenModelNumber = { numberKey ->
                                        route = M3ERoute.ModelNumber(numberKey, SettingsKey.MODEL)
                                    },
                                    onRunNetDiag = {
                                        val out = store.runNetworkDiagnostics()
                                        refresh()
                                        out
                                    },
                                    onBack = back,
                                )
                            }

                            SettingsKey.EXECUTION_PROFILE -> ExecutionProfileChoicePage(
                                item = item,
                                control = control,
                                onPick = { picked ->
                                    store.applyChoice(item.key, picked)
                                    refresh()
                                    back()
                                },
                                onBack = back,
                            )

                            else -> M3EChoicePage(
                                item = item,
                                control = control,
                                onPick = { picked ->
                                    when (item.key) {
                                        SettingsKey.FONT_SCALE -> {
                                            FontScaleTier.entries.firstOrNull { it.name == picked }
                                                ?.let { applyFontScaleTier(context, it) }
                                            store.applyChoice(item.key, picked)
                                        }
                                        SettingsKey.ACCENT_PRESET -> {
                                            if (picked == "MONET") {
                                                applyMonetAccent(context)
                                            } else {
                                                AccentPreset.entries.firstOrNull { it.name == picked }
                                                    ?.let { applyAccentPreset(context, it) }
                                            }
                                            store.applyChoice(item.key, picked)
                                        }
                                        SettingsKey.PROVIDER_PROFILE -> {
                                            store.applyChoice(item.key, picked)
                                        }
                                        else -> store.applyChoice(item.key, picked)
                                    }
                                    refresh()
                                    back()
                                },
                                onBack = back,
                            )
                        }

                        is SettingControl.Text -> M3ETextPage(
                            item = item,
                            onSave = { text ->
                                store.applyText(item.key, text)
                                refresh()
                                back()
                            },
                            onBack = back,
                        )

                        is SettingControl.Toggle -> {
                            route = sections.sectionOfKey(item.key)?.let { M3ERoute.Section(it.id) }
                                ?: M3ERoute.Sections
                        }

                        is SettingControl.Info -> M3EInfoPage(
                            item = item,
                            control = control,
                            onBack = back,
                        )

                        is SettingControl.ModelTuning -> M3EModelTuningPage(
                            item = item,
                            control = control,
                            onSaveTuning = { next ->
                                store.saveModelConfig(next)
                                refresh()
                            },
                            onOpenNumber = { numberKey ->
                                route = M3ERoute.Detail(numberKey)
                            },
                            onOpenModelNumber = { numberKey ->
                                route = M3ERoute.ModelNumber(numberKey, SettingsKey.MODEL_CONFIG)
                            },
                            onBack = back,
                        )

                        // 动作行按 [SettingControl.Action.actionId] 分发：数据层（SettingsSpec）说明
                        // "这一行是什么动作"，外壳只决定"怎么跑"。加新动作是加一条分支，不是改行样式。
                        is SettingControl.Action -> when (control.actionId) {
                            ACTION_MODEL_REVIEW -> OwnerToolsPage(
                                onBack = back,
                                initialPage = OwnerToolEntry.MODELS,
                            )
                            ACTION_EXTENSIONS -> OwnerToolsPage(
                                onBack = back,
                                initialPage = OwnerToolEntry.EXTENSIONS,
                            )
                            ACTION_LOCAL_PTY -> OwnerToolsPage(
                                onBack = back,
                                initialPage = OwnerToolEntry.TERMINAL,
                            )
                            ACTION_ABOUT -> AboutPage(onBack = back)
                            ACTION_LEGACY_HISTORY_MIGRATION -> LegacyHistoryMaintenancePage(onBack = back)
                            ACTION_OWNER_ARTIFACTS -> OwnerArtifactsPage(onBack = back)
                            ACTION_CURRENT_CAPABILITIES -> CurrentCapabilitiesPage(onBack = back)
                            ACTION_LOCAL_TASK_DETAILS -> LocalTaskDetailsPage(onBack = back)
                            ACTION_REMINDERS -> RemindersPage(onBack = back)

                            ACTION_DIAG_EXPORT -> M3EDiagExportPage(
                                item = item,
                                onExport = {
                                    val path = store.exportDiagnostics()
                                    refresh()
                                    path
                                },
                                onBack = back,
                            )

                            ACTION_NET_DIAG -> M3ENetDiagPage(
                                item = item,
                                control = control,
                                onRunNetDiag = {
                                    val out = store.runNetworkDiagnostics()
                                    refresh()
                                    out
                                },
                                onBack = back,
                            )

                            else -> M3EActionPage(
                                item = item,
                                control = control,
                                onFetchModels = {
                                    val outcome = store.fetchRemoteModels()
                                    refresh()
                                    outcome
                                },
                                onSelectModel = { modelId ->
                                    store.applyChoice(SettingsKey.MODEL, modelId)
                                    refresh()
                                },
                                onBack = back,
                            )
                        }

                        is SettingControl.MemoryList -> M3EMemoryListPage(
                            item = item,
                            initialEntries = store.listMemoryEntries(),
                            onLoadEntries = { store.listMemoryEntries() },
                            onAddEntry = { text ->
                                val created = store.addMemoryEntry(text)
                                refresh()
                                created
                            },
                            onDeleteEntry = { id ->
                                val deleted = store.deleteMemoryEntry(id)
                                refresh()
                                deleted
                            },
                            onClearOnlyMemory = {
                                store.clearOnlyMemory()
                                refresh()
                            },
                            onBack = back,
                        )
                    }
                }
            }

            is M3ERoute.ModelNumber -> {
                val baseItem = sections.itemOf(current.key)
                val baseControl = baseItem?.control as? SettingControl.Number
                val tuning = sections.itemOf(SettingsKey.MODEL_CONFIG)?.control as? SettingControl.ModelTuning
                if (baseItem == null || baseControl == null || tuning == null) {
                    route = M3ERoute.Detail(current.parentKey)
                } else {
                    val overrideValue = when (current.key) {
                        SettingsKey.TEMPERATURE -> tuning.tempOverride
                        SettingsKey.TOP_P -> tuning.topPOverride
                        else -> null
                    }
                    val effectiveControl = baseControl.copy(value = overrideValue ?: baseControl.value)
                    val returnBack = {
                        context.vibrateTick()
                        route = M3ERoute.Detail(current.parentKey)
                    }
                    M3ENumberPage(
                        item = baseItem,
                        control = effectiveControl,
                        onValueChange = { next ->
                            store.saveModelNumberOverride(current.key, next, tuning.modelId)
                            refresh()
                        },
                        onBack = returnBack,
                        onResetToGlobal = {
                            store.saveModelNumberOverride(current.key, null, tuning.modelId)
                            refresh()
                            route = M3ERoute.Detail(current.parentKey)
                        },
                        globalDefaultLabel = String.format(
                            java.util.Locale.US,
                            "%.${baseControl.decimals}f",
                            baseControl.value,
                        ),
                    )
                }
            }
        }
    }
}

/** 第一层：莫奈富视觉分区列表。 */
@Composable
private fun M3ESectionsPage(
    sections: List<SettingSection>,
    values: SettingsValues,
    state: TransformingLazyColumnState,
    sectionCoordinates: MutableMap<SettingsSectionId, LayoutCoordinates>,
    sectionOrigins: MutableMap<SettingsSectionId, PillMorphOrigin>,
    sectionScaleMetrics: MutableMap<SettingsSectionId, SectionScale>,
    playEnter: Boolean,
    pullProgress: MutableFloatState,
    pillController: PillMorphController,
    onOpen: (SettingsSectionId, PillMorphOrigin) -> Unit,
    onBack: () -> Unit,
) {
    val density = LocalDensity.current
    val type = rememberSettingsType()
    // 1:1 同形接管的内衬链：卡片内边距 14 + 徽章 34 + 行内间距 10 = 58dp
    val titleStartOffsetPx = with(density) {
        PillTakeoverGeometry.titleStartOffsetDp(
            horizontalPaddingDp = 14f,
            badgeDiameterDp = SectionBadgeSizeDp,
            gapDp = 10f,
        ).dp.toPx()
    }
    // 0 = 圆角跟随卡片半高：Wear M3 的 Card 是整圆头（半径 = 半高），
    // 接管帧 0 必须与屏幕上这张卡逐像素同形，所以把"实际圆角"交给 overlay 按高度算。
    val cardCornerRadiusPx = 0f
    val cardTitleStyle = MaterialTheme.typography.bodyMedium.copy(
        fontSize = type.title,
        lineHeight = type.titleLineHeight,
    )

    Box(modifier = Modifier.fillMaxSize()) {
        SettingsScreenScaffold(state = state, onBack = onBack, centerFirstItem = true) { motion ->
            item(key = "header") {
                SettingsRowFrame(index = 0, motion = motion, playEnter = playEnter) {
                    SettingsGroupLabel(stringResource(R.string.settings_title), alignment = Alignment.Center)
                }
            }
            itemsIndexed(sections, key = { _, section -> section.id.name }) { index, section ->
                val visual = sectionVisualSpec(section.id)
                val (badgeBg, badgeTint, accentRing) = resolveMonetColors(visual.tonalRole)
                val titleText = stringResource(section.titleRes)
                val subtitleText = sectionSubtitle(section.id, values)
                val showCount = !type.stackedValue && density.fontScale < 1.15f
                val countText = remember(section) { consolidatedM3eItems(section).size.toString() }
                val countBadge: @Composable () -> Unit = {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(percent = 50))
                            .background(badgeBg.copy(alpha = 0.72f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = countText,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = type.secondary),
                            color = badgeTint,
                            maxLines = 1,
                        )
                    }
                }
                val surfaceColor = MaterialTheme.colorScheme.surfaceContainer
                val isSuppressed = pillController.isMorphing && pillController.activeSectionId == section.id

                val metrics = remember(section.id) { sectionScaleMetrics.getOrPut(section.id) { SectionScale() } }
                // 恢复 CircleFit + CrownFlare 双模曲线，同时实时记录该行的可见缩放与边缘透明度以保 1:1 变形衔接
                SettingsRowFrame(
                    index = index + 1,
                    motion = motion,
                    fit = true,
                    playEnter = playEnter,
                    onScaleSampled = { scale, normDist ->
                        metrics.scale = scale
                        metrics.distance = normDist
                    },
                ) {
                    val snapshotOrigin = PillMorphOrigin(
                        sectionId = section.id,
                        title = titleText,
                        boundsInRoot = Rect.Zero,
                        accentColor = accentRing,
                        containerColor = surfaceColor,
                        startStyle = cardTitleStyle,
                        icon = visual.icon,
                        badgeBg = badgeBg,
                        badgeTint = badgeTint,
                        subtitle = subtitleText,
                        countText = if (showCount) countText else "",
                        titleStartOffsetPx = titleStartOffsetPx,
                        cardCornerRadiusPx = cardCornerRadiusPx,
                        visualScale = metrics.scale,
                        startEdgeAlpha = SilkyMotions.edgeAlpha(
                            metrics.distance,
                            motion,
                        ),
                    )
                    sectionOrigins[section.id] = snapshotOrigin
                    SettingsNavRow(
                        title = titleText,
                        value = "",
                        subtitle = subtitleText,
                        titleMaxLines = maxOf(2, type.titleMaxLines),
                        titleStyle = cardTitleStyle,
                        containerColor = surfaceColor,
                        leading = {
                            SectionTonalBadge(
                                icon = visual.icon,
                                containerColor = badgeBg,
                                tint = badgeTint,
                            )
                        },
                        trailing = if (showCount) countBadge else null,
                        onClick = {
                            val origin = pillController.liveOriginProvider?.invoke(section.id) ?: snapshotOrigin
                            onOpen(section.id, origin)
                        },
                        modifier = Modifier
                            .graphicsLayer { alpha = if (isSuppressed) 0f else 1f }
                            .onGloballyPositioned { coords ->
                                if (coords.size.width > 0 && coords.size.height > 0) {
                                    sectionCoordinates[section.id] = coords
                                }
                            },
                    )
                }
            }
        }
        SettingsPullExitHint(pullProgress)
    }
}

/** 分区徽章直径（与 [SectionTonalBadge] 的内部尺寸一致，供接管内衬链计算标题起点）。 */
private const val SectionBadgeSizeDp = 34f

/** 第二层：分区内设置项。顶部为紧贴标题文本的莫奈边框胶囊，点击返回；保留滚轮位置记忆。 */
@Composable
private fun M3ESectionPage(
    section: SettingSection,
    values: SettingsValues,
    listState: TransformingLazyColumnState,
    pillController: PillMorphController,
    onToggle: (SettingsKey, Boolean) -> Unit,
    onOpenDetail: (SettingsKey) -> Unit,
    onBack: () -> Unit,
) {
    val visual = sectionVisualSpec(section.id)
    val (badge, ink, accentRing) = resolveMonetColors(visual.tonalRole)
    val isSuppressed = pillController.isMorphing && pillController.activeSectionId == section.id
    val type = rememberSettingsType()
    val subtitle = sectionSubtitle(section.id, values)
    val displayItems = remember(section) { consolidatedM3eItems(section) }

    SettingsScreenScaffold(state = listState, onBack = onBack) { motion ->
        item(key = "header") {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                SettingsHeaderRow(
                    title = stringResource(section.titleRes),
                    motion = motion,
                    onBack = onBack,
                    pillWrapped = true,
                    pillBorderColor = accentRing,
                    pillContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    alphaOverride = if (isSuppressed) 0f else 1f,
                    onPillPositioned = { center, pillSize ->
                        pillController.targetPillCenter = center
                        pillController.targetPillSize = pillSize
                    },
                )
                // 分区页保留一级卡片上的那句状态摘要：进到第二层后不丢上下文（内容更真实，不是空页）
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = type.secondary,
                            lineHeight = type.secondaryLineHeight,
                        ),
                        color = accentRing,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
        }
        itemsIndexed(displayItems, key = { _, item -> item.key.name }) { index, item ->
            val separate = item.control is SettingControl.Action || item.control is SettingControl.Toggle
            val adjacentAbove = !separate && displayItems.getOrNull(index - 1)?.let {
                it.control !is SettingControl.Toggle && it.control !is SettingControl.Action
            } == true
            val adjacentBelow = !separate && displayItems.getOrNull(index + 1)?.let {
                it.control !is SettingControl.Toggle && it.control !is SettingControl.Action
            } == true
            SettingsRowFrame(index = index + 1, motion = motion, connected = adjacentAbove || adjacentBelow) {
                when (val control = item.control) {
                    is SettingControl.Toggle -> SettingsToggleRow(
                        title = stringResource(item.titleRes),
                        checked = control.on,
                        enabled = item.enabled,
                        onCheckedChange = { onToggle(item.key, it) },
                    )

                    else -> {
                        val valueStr = settingValueText(item)
                        val top = if (adjacentAbove) 8.dp else 26.dp
                        val bottom = if (adjacentBelow) 8.dp else 26.dp
                        SettingsNavRow(
                            title = stringResource(item.titleRes),
                            value = valueStr,
                            enabled = item.enabled,
                            shape = RoundedCornerShape(top, top, bottom, bottom),
                            stackValue = true,
                            leading = {
                                SettingGlyph(item, badge, ink, accentRing)
                            },
                            valueColor = if (item.enabled) accentRing else null,
                            containerColor = if (separate) MaterialTheme.colorScheme.surfaceContainerHigh else null,
                            onClick = { onOpenDetail(item.key) },
                        )
                    }
                }
            }
        }
    }
}

/** Monet 色调角色（分区卡片语义色映射）。 */
internal enum class MonetTonalRole {
    DEFAULT,
    PRIMARY,
    SECONDARY,
    TERTIARY,
}

/** 分区图标标识（对应 M3E 分区卡片向量图标）。 */
internal enum class SectionIcon {
    DEFAULT,
    CONNECTION,
    MODELS_AGENT,
    CONSOLE,
    TOOLS,
    REMINDERS,
    MCP,
    CONTEXT,
    RUNTIME,
    VOICE,
    APPEARANCE,
    DIAGNOSTICS,
    ABOUT,
}

/** 分区卡片的视觉规格：图标 + Monet 色调角色。 */
internal data class SectionVisualSpec(
    val icon: SectionIcon = SectionIcon.DEFAULT,
    val tonalRole: MonetTonalRole = MonetTonalRole.DEFAULT,
)

/** 12 个设置分区各自的独立图标与莫奈色阶映射。 */
internal fun sectionVisualSpec(id: SettingsSectionId): SectionVisualSpec = when (id) {
    SettingsSectionId.CONNECTION -> SectionVisualSpec(SectionIcon.CONNECTION, MonetTonalRole.PRIMARY)
    SettingsSectionId.MODELS_AGENT -> SectionVisualSpec(SectionIcon.MODELS_AGENT, MonetTonalRole.SECONDARY)
    SettingsSectionId.CONSOLE -> SectionVisualSpec(SectionIcon.CONSOLE, MonetTonalRole.TERTIARY)
    SettingsSectionId.TOOLS -> SectionVisualSpec(SectionIcon.TOOLS, MonetTonalRole.PRIMARY)
    SettingsSectionId.REMINDERS -> SectionVisualSpec(SectionIcon.REMINDERS, MonetTonalRole.SECONDARY)
    SettingsSectionId.MCP -> SectionVisualSpec(SectionIcon.MCP, MonetTonalRole.TERTIARY)
    SettingsSectionId.CONTEXT -> SectionVisualSpec(SectionIcon.CONTEXT, MonetTonalRole.PRIMARY)
    SettingsSectionId.RUNTIME -> SectionVisualSpec(SectionIcon.RUNTIME, MonetTonalRole.SECONDARY)
    SettingsSectionId.VOICE -> SectionVisualSpec(SectionIcon.VOICE, MonetTonalRole.TERTIARY)
    SettingsSectionId.APPEARANCE -> SectionVisualSpec(SectionIcon.APPEARANCE, MonetTonalRole.PRIMARY)
    SettingsSectionId.DIAGNOSTICS -> SectionVisualSpec(SectionIcon.DIAGNOSTICS, MonetTonalRole.SECONDARY)
    SettingsSectionId.ABOUT -> SectionVisualSpec(SectionIcon.ABOUT, MonetTonalRole.TERTIARY)
}

@Composable
private fun resolveMonetColors(role: MonetTonalRole): Triple<Color, Color, Color> = when (role) {
    MonetTonalRole.PRIMARY, MonetTonalRole.DEFAULT -> Triple(
        MaterialTheme.colorScheme.primaryContainer,
        MaterialTheme.colorScheme.onPrimaryContainer,
        MaterialTheme.colorScheme.primary,
    )
    MonetTonalRole.SECONDARY -> Triple(
        MaterialTheme.colorScheme.secondaryContainer,
        MaterialTheme.colorScheme.onSecondaryContainer,
        MaterialTheme.colorScheme.secondary,
    )
    MonetTonalRole.TERTIARY -> Triple(
        MaterialTheme.colorScheme.tertiaryDim,
        MaterialTheme.colorScheme.onTertiaryContainer,
        MaterialTheme.colorScheme.tertiary,
    )
}

@Composable
private fun sectionSubtitle(id: SettingsSectionId, values: SettingsValues): String = when (id) {
    SettingsSectionId.CONNECTION -> values.modelAliases[values.modelName.lowercase()]
        ?: values.modelName.ifBlank { stringResource(R.string.settings_value_empty) }
    SettingsSectionId.MODELS_AGENT -> "T=${formatNumber(values.temperature, 1)} · ${values.reasoningEffort.name}"
    SettingsSectionId.CONSOLE -> values.consoleAddress.ifBlank { stringResource(R.string.settings_console_not_running) }
    // 分母由真实开关行数决定（toolsToggleSummary），不许在这里手写 4 个字段 + 字面量：
    // 0.0.0.323 加第 5 个开关时，手写版本会继续显示 "x/4"，静默说错话。
    SettingsSectionId.TOOLS -> toolsToggleSummary(buildSettingsSections(values), stringResource(R.string.settings_active_label))
    SettingsSectionId.REMINDERS -> values.remindersStatus.toIntOrNull()
        ?.let { stringResource(R.string.settings_section_items, it) }
        .orEmpty()
    SettingsSectionId.MCP -> stringResource(if (values.mcpEnabled) R.string.settings_status_on else R.string.settings_status_off)
    SettingsSectionId.CONTEXT -> "${stringResource(R.string.settings_turn_count, values.maxContextTurns)} · ${stringResource(R.string.settings_section_items, values.memoryEntryCount)}"
    SettingsSectionId.RUNTIME -> stringResource(
        if (values.runtime.effectiveMode == com.example.myapplication.agent.RuntimeMode.DETACHED) {
            R.string.settings_runtime_detached
        } else {
            R.string.settings_runtime_standard
        },
    )
    SettingsSectionId.VOICE -> when {
        values.asr && values.autoSpeak -> stringResource(R.string.settings_voice_both)
        values.asr -> stringResource(R.string.settings_row_asr)
        values.autoSpeak -> stringResource(R.string.settings_row_auto_speak)
        else -> stringResource(R.string.settings_status_off)
    }
    SettingsSectionId.APPEARANCE -> "${values.fontScaleTier.percent} · ${values.accentPreset}"
    SettingsSectionId.DIAGNOSTICS -> values.netDiagStatus
    SettingsSectionId.ABOUT -> com.example.myapplication.BuildConfig.VERSION_NAME
}

@Composable
internal fun SectionTonalBadge(
    icon: SectionIcon,
    containerColor: Color,
    tint: Color,
) {
    val vector = remember(icon) { sectionIconVector(icon) }
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = rememberVectorPainter(vector),
            contentDescription = null,
            colorFilter = ColorFilter.tint(tint),
            modifier = Modifier.size(18.dp),
        )
    }
}

internal fun sectionIconVector(icon: SectionIcon): ImageVector = ImageVector.Builder(
    name = icon.name,
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    val stroke = SolidColor(Color.White)
    when (icon) {
        SectionIcon.CONNECTION, SectionIcon.DEFAULT -> {
            // Link / network node glyph
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(10f, 13f)
                arcTo(5f, 5f, 0f, false, false, 17.54f, 13.54f)
                lineTo(20.54f, 10.54f)
                arcTo(5f, 5f, 0f, false, false, 13.46f, 3.46f)
                lineTo(11.75f, 5.17f)
                moveTo(14f, 11f)
                arcTo(5f, 5f, 0f, false, false, 6.46f, 10.46f)
                lineTo(3.46f, 13.46f)
                arcTo(5f, 5f, 0f, false, false, 10.54f, 20.54f)
                lineTo(12.24f, 18.84f)
            }
        }
        SectionIcon.MCP -> {
            // Hub / extension plug glyph
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 3f)
                lineTo(12f, 8f)
                moveTo(12f, 16f)
                lineTo(12f, 21f)
                moveTo(3f, 12f)
                lineTo(8f, 12f)
                moveTo(16f, 12f)
                lineTo(21f, 12f)
                moveTo(15f, 12f)
                arcTo(3f, 3f, 0f, true, true, 9f, 12f)
                arcTo(3f, 3f, 0f, true, true, 15f, 12f)
            }
        }
        SectionIcon.MODELS_AGENT -> {
            // Spark / multi-model agent star glyph
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 2.5f)
                lineTo(14.4f, 9.6f)
                lineTo(21.5f, 12f)
                lineTo(14.4f, 14.4f)
                lineTo(12f, 21.5f)
                lineTo(9.6f, 14.4f)
                lineTo(2.5f, 12f)
                lineTo(9.6f, 9.6f)
                close()
            }
        }
        SectionIcon.CONSOLE -> {
            // Browser / LAN console window glyph
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 6f)
                lineTo(20f, 6f)
                lineTo(20f, 18f)
                lineTo(4f, 18f)
                close()
                moveTo(4f, 10f)
                lineTo(20f, 10f)
                moveTo(8f, 14f)
                lineTo(12f, 14f)
            }
        }
        SectionIcon.REMINDERS -> {
            // Bell / reminder glyph
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(18f, 16f)
                lineTo(6f, 16f)
                lineTo(7.5f, 13.5f)
                lineTo(7.5f, 10f)
                arcTo(4.5f, 4.5f, 0f, true, true, 16.5f, 10f)
                lineTo(16.5f, 13.5f)
                close()
                moveTo(10f, 19f)
                arcTo(2f, 2f, 0f, false, false, 14f, 19f)
            }
        }
        SectionIcon.CONTEXT -> {
            // Layered stack glyph
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 3f)
                lineTo(3f, 8f)
                lineTo(12f, 13f)
                lineTo(21f, 8f)
                close()
                moveTo(3f, 12.5f)
                lineTo(12f, 17.5f)
                lineTo(21f, 12.5f)
                moveTo(3f, 17f)
                lineTo(12f, 22f)
                lineTo(21f, 17f)
            }
        }
        SectionIcon.TOOLS -> {
            // Tune sliders glyph
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 6f)
                lineTo(20f, 6f)
                moveTo(4f, 12f)
                lineTo(20f, 12f)
                moveTo(4f, 18f)
                lineTo(20f, 18f)
                moveTo(9f, 4f)
                lineTo(9f, 8f)
                moveTo(15f, 10f)
                lineTo(15f, 14f)
                moveTo(10f, 16f)
                lineTo(10f, 20f)
            }
        }
        SectionIcon.VOICE -> {
            // Microphone glyph
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(12f, 3f)
                arcTo(3f, 3f, 0f, false, false, 9f, 6f)
                lineTo(9f, 11f)
                arcTo(3f, 3f, 0f, false, false, 15f, 11f)
                lineTo(15f, 6f)
                arcTo(3f, 3f, 0f, false, false, 12f, 3f)
                moveTo(5f, 11f)
                arcTo(7f, 7f, 0f, false, false, 19f, 11f)
                moveTo(12f, 18f)
                lineTo(12f, 21f)
                moveTo(9f, 21f)
                lineTo(15f, 21f)
            }
        }
        SectionIcon.APPEARANCE -> {
            // Contrast / palette circle glyph
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(21f, 12f)
                arcTo(9f, 9f, 0f, true, true, 3f, 12f)
                arcTo(9f, 9f, 0f, true, true, 21f, 12f)
                moveTo(12f, 3f)
                lineTo(12f, 21f)
                moveTo(12f, 8f)
                lineTo(17f, 8f)
                moveTo(12f, 12f)
                lineTo(19f, 12f)
                moveTo(12f, 16f)
                lineTo(17f, 16f)
            }
        }
        SectionIcon.RUNTIME -> {
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(20f, 12f)
                arcTo(8f, 8f, 0f, true, true, 4f, 12f)
                arcTo(8f, 8f, 0f, true, true, 20f, 12f)
                moveTo(10f, 8.5f)
                lineTo(15.5f, 12f)
                lineTo(10f, 15.5f)
                close()
            }
        }
        SectionIcon.DIAGNOSTICS -> {
            // Terminal prompt glyph (>_)
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 6f)
                lineTo(20f, 6f)
                lineTo(20f, 18f)
                lineTo(4f, 18f)
                close()
                moveTo(7.5f, 10f)
                lineTo(10.5f, 12.5f)
                lineTo(7.5f, 15f)
                moveTo(12.5f, 15f)
                lineTo(16.5f, 15f)
            }
        }
        SectionIcon.ABOUT -> {
            // Info circle glyph
            path(stroke = stroke, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(21f, 12f)
                arcTo(9f, 9f, 0f, true, true, 3f, 12f)
                arcTo(9f, 9f, 0f, true, true, 21f, 12f)
                moveTo(12f, 11f)
                lineTo(12f, 16f)
                moveTo(12f, 7.5f)
                lineTo(12f, 8f)
            }
        }
    }
}.build()
