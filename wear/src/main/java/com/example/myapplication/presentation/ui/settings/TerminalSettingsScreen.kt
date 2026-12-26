package com.example.myapplication.presentation.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.myapplication.BuildConfig
import com.example.myapplication.R
import com.example.myapplication.agent.ReasoningEffort
import com.example.myapplication.presentation.RotaryBus
import com.example.myapplication.presentation.ui.metrics.rememberScreenMetrics
import com.example.myapplication.presentation.ui.settings.stylekit.TerminalPalette
import com.example.myapplication.presentation.ui.settings.stylekit.TerminalText
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.floor

/** 终端页的表冠闸门持有者：退出必须释放（`RotaryBus` 按持有者计数，不是布尔量）。 */
private const val TerminalValveOwner = "settings-terminal"

/** 左右滑过多少 dp 算一格：太短会误触，太长在 192dp 屏上滑不出来。 */
private const val NudgeCellDp = 22f

/**
 * 终端外观的设置页。
 *
 * 与上一版最大的区别是**适配圆屏**：上一版把整块文本摆成一个矩形，宽度取全块最窄处的弦长，
 * 于是两侧永远浪费一大片，而首尾行的四个角仍然压在圆弧上。现在**逐行取宽** ——
 * 每行宽度 = 该行上下两边弦长的较小值（[TerminalGrid.rowWidthPx]），行宽从正中向两端收窄，
 * 整块文本内接于圆，越界恒为 0。
 *
 * 三条硬规矩来自 `docs/HANDOFF.md` §5.3：
 * 1. **行数按屏高推导**，不写死；视口高严格等于 `行数 × 行高`，所以不会露半个行。
 * 2. 首尾各留一行做顶栏与状态行，它们落在最窄的两行上，所以用 [TerminalGrid.ChromeFontSizeSp]。
 * 3. 只在终端上 `RotaryBus.acquire/release`，`DisposableEffect` 里成对。
 *
 * 交互口径：表冠 / 上下键逐行（长按由 Activity 层换算成一屏）；光标行反白显示；
 * 确认键或**点这一行**执行；数值行左右滑调值；文本行确认后进页内编辑。
 */
@Composable
fun TerminalSettingsScreen(
    store: SettingsStore,
    onBack: () -> Unit,
    migrationAvailable: Boolean = false,
    initialValues: SettingsValues? = null,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val densityScale = density.density

    val linePx = TerminalGrid.linePx(densityScale)
    val lineDp = TerminalGrid.LineHeightDp.dp
    val marginPx = TerminalGrid.marginPx(densityScale)

    val valuesState = remember(store) { mutableStateOf(initialValues ?: store.uiSnapshot()) }
    val cursorState = remember { mutableIntStateOf(0) }
    val remainderState = remember { mutableFloatStateOf(0f) }
    val editingState = remember { mutableStateOf<SettingsKey?>(null) }
    val overlayState = remember { mutableStateOf<SettingsKey?>(null) }
    val fetchingModelsState = remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val requestBackgroundTaskChange = rememberBackgroundTaskToggle(store) {
        valuesState.value = store.uiSnapshot()
    }

    val values = valuesState.value
    val rows = remember(values, migrationAvailable) { terminalRows(values, migrationAvailable) }

    DisposableEffect(Unit) {
        RotaryBus.acquire(TerminalValveOwner)
        onDispose { RotaryBus.release(TerminalValveOwner) }
    }
    // 进入只读详情时卸载列表，避免表冠同时驱动被覆盖的行。
    val overlay = overlayState.value
    LaunchedEffect(store, overlay) {
        if (overlay == null) {
            store.refreshActionLabels()
            valuesState.value = store.withActionLabels(valuesState.value)
        }
    }
    if (overlay == SettingsKey.LOCAL_TASK_DETAILS) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        LocalTaskDetailsPage(onBack = close)
        return
    }
    if (overlay == SettingsKey.REMINDERS_MANAGE) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        RemindersPage(onBack = close)
        return
    }
    if (overlay == SettingsKey.CURRENT_CAPABILITIES) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        CurrentCapabilitiesPage(onBack = close)
        return
    }
    if (overlay == SettingsKey.OWNER_ARTIFACTS) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        OwnerArtifactsPage(onBack = close)
        return
    }
    if (overlay == SettingsKey.LEGACY_HISTORY_MIGRATION) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        LegacyHistoryMaintenancePage(onBack = close)
        return
    }
    if (overlay == SettingsKey.MODEL_REVIEW_OPEN) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        OwnerToolsPage(onBack = close, initialPage = OwnerToolEntry.MODELS)
        return
    }
    if (overlay == SettingsKey.EXTENSIONS_OPEN) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        OwnerToolsPage(onBack = close, initialPage = OwnerToolEntry.EXTENSIONS)
        return
    }
    if (overlay == SettingsKey.LOCAL_PTY_OPEN) {
        val close = { overlayState.value = null }
        BackHandler(onBack = close)
        OwnerToolsPage(onBack = close, initialPage = OwnerToolEntry.TERMINAL)
        return
    }
    if (overlay == SettingsKey.ABOUT) {
        val close = {
            valuesState.value = store.uiSnapshot()
            overlayState.value = null
        }
        BackHandler(onBack = close)
        AboutPage(onBack = close)
        return
    }

    val bodyStyle = TextStyle(
        color = TerminalPalette.Foreground,
        fontFamily = FontFamily.Monospace,
        fontSize = TerminalGrid.FontSizeSp.sp,
        // 必须显式给 lineHeight：等宽字体默认行高约 22sp，会把 18dp 的行撑到 44px（真机实测过）。
        lineHeight = TerminalGrid.FontSizeSp.sp,
    )
    val chromeStyle = bodyStyle.copy(
        fontSize = TerminalGrid.ChromeFontSizeSp.sp,
        lineHeight = TerminalGrid.ChromeFontSizeSp.sp,
        color = TerminalPalette.ForegroundDim,
    )

    // 一格有多宽：等宽字体下"0"的推进宽度就是列宽。用它把像素宽换成格数，
    // 于是中文（两格宽）也能算准，不必在文案里数汉字。
    val measurer = rememberTextMeasurer()
    val bodyCharPx = remember(measurer, bodyStyle) {
        measurer.measure(AnnotatedString("0"), bodyStyle).size.width.toFloat().coerceAtLeast(1f)
    }
    val chromeCharPx = remember(measurer, chromeStyle) {
        measurer.measure(AnnotatedString("0"), chromeStyle).size.width.toFloat().coerceAtLeast(1f)
    }

    BackHandler(enabled = editingState.value == null && overlayState.value == null) { onBack() }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(TerminalPalette.Background),
    ) {
        // 终端整块按**屏幕**宽度分行：屏幕宽只从唯一真源来（以前用本容器的 maxWidth）
        val screenPx = with(density) { rememberScreenMetrics().widthDp.dp.toPx() }
        val lines = TerminalGrid.linesFor(
            screenSizePx = screenPx,
            linePx = linePx,
            marginPx = marginPx,
            minRowWidthPx = TerminalGrid.minRowWidthPx(densityScale),
        )
        // 首行顶栏 + 末行状态行，其余全是内容行
        val bodyLines = (lines - 2).coerceAtLeast(1)
        val maxOffset = (rows.size - bodyLines).coerceAtLeast(0)

        /**
         * 光标只能停在**可操作的设置行**上：分区头不是选项，落在它上面既不能拨也不能确认，
         * 屏幕上还会出现一整条绿色横条（实测第一印象就是"报错"）。
         * 规则与测试都在 [TerminalGrid.nearestItemRow]（纯函数，有红绿测试钉住）。
         */
        fun nearestItemRow(index: Int, direction: Int = 0): Int =
            TerminalGrid.nearestItemRow(rows.size, index, direction) { rows[it].item != null }

        // 光标是**独立状态**，视口跟着光标走：先把光标尽量放在中点，到两端时贴边。
        val cursor = nearestItemRow(cursorState.intValue)
        val offset = (cursor - bodyLines / 2).coerceIn(0, maxOffset)
        val currentSection = rows.getOrNull(cursor)?.let { stringResource(it.sectionTitleRes) }.orEmpty()

        /** 第 [row] 行（屏幕行号）的宽度。 */
        fun rowWidth(row: Int): Dp = with(density) {
            TerminalGrid.rowWidthPx(screenPx, lines, row, linePx, marginPx).toDp()
        }

        /** 第 [row] 行能放几格（按该行自己的字号算）。 */
        fun cells(row: Int, charPx: Float): Int =
            floor(TerminalGrid.rowWidthPx(screenPx, lines, row, linePx, marginPx) / charPx).toInt()

        fun scrollByPixels(delta: Float) {
            val step = TerminalGrid.rotaryLines(remainderState.floatValue, delta, linePx)
            remainderState.floatValue = step.remainder
            if (step.lines == 0) return
            val next = nearestItemRow(cursorState.intValue + step.lines, step.lines)
            if (next != cursorState.intValue) {
                cursorState.intValue = next
                context.vibrateTick()
            }
        }

        fun activate(index: Int) {
            val item = rows.getOrNull(index)?.item ?: return
            if (!item.enabled) {
                context.vibrateConfirm()
                return
            }
            when (val control = item.control) {
                is SettingControl.Toggle -> {
                    if (item.key == SettingsKey.BACKGROUND_TASKS) {
                        requestBackgroundTaskChange(!control.on)
                    } else {
                        store.applyToggle(item.key, !control.on)
                    }
                    context.vibrateConfirm()
                }
                is SettingControl.Choice -> {
                    // 终端没有子页：确认键在候选项里循环。少一层页面就少一次迷路。
                    store.applyChoice(item.key, store.nextChoice(item.key, control))
                    context.vibrateConfirm()
                }
                is SettingControl.Text -> {
                    editingState.value = item.key
                    context.vibrateConfirm()
                }
                is SettingControl.Number -> context.vibrateTick()
                is SettingControl.Info -> {
                    // 只读项没有子页：确认键 = 复制完整地址（含访问码）。复制不到就只给一声轻滴，
                    // 不假装成功 —— 用户会去浏览器里试一个空地址。
                    // label 用条目标题（本地化过）：Android 13 的剪贴板预览会把它显示给用户，
                    // 不能塞枚举名 `CONSOLE`。
                    val label = context.getString(item.titleRes)
                    if (context.copySettingText(label, control.copyText)) {
                        context.vibrateConfirm()
                    } else {
                        context.vibrateTick()
                    }
                }
                is SettingControl.ModelTuning -> {
                    overlayState.value = item.key
                    context.vibrateConfirm()
                }
                // 动作行按 actionId 分发（与 M3E 页同一份判据）：终端没有子页，确认键就地执行。
                is SettingControl.Action -> when {
                    control.actionId == ACTION_MODEL_REVIEW ||
                        control.actionId == ACTION_EXTENSIONS ||
                        control.actionId == ACTION_LOCAL_PTY ||
                        control.actionId == ACTION_ABOUT || control.actionId == ACTION_LEGACY_HISTORY_MIGRATION ||
                        control.actionId == ACTION_OWNER_ARTIFACTS || control.actionId == ACTION_CURRENT_CAPABILITIES ||
                        control.actionId == ACTION_LOCAL_TASK_DETAILS ||
                        control.actionId == ACTION_REMINDERS -> {
                        overlayState.value = item.key
                        context.vibrateConfirm()
                    }
                    // 诊断导出是同步的本地写盘（几十行文本）：不占协程，也不会卡住表冠
                    control.actionId == ACTION_DIAG_EXPORT -> {
                        val path = store.exportDiagnostics()
                        if (path.isEmpty()) context.vibrateTick() else context.vibrateConfirm()
                    }
                    // 重看引导也是就地命令：只改一个本地开关，不占协程
                    control.actionId == ACTION_REPLAY_ONBOARDING -> {
                        if (store.replayOnboarding()) context.vibrateConfirm() else context.vibrateTick()
                    }
                    control.actionId == ACTION_FETCH_MODELS && !fetchingModelsState.value -> {
                        fetchingModelsState.value = true
                        context.vibrateTick()
                        scope.launch {
                            val outcome = store.fetchRemoteModels()
                            fetchingModelsState.value = false
                            valuesState.value = store.uiSnapshot()
                            if (outcome is ModelFetchOutcome.Success) {
                                context.vibrateConfirm()
                            } else {
                                context.vibrateTick()
                            }
                        }
                    }
                    control.actionId == ACTION_NET_DIAG && !fetchingModelsState.value -> {
                        fetchingModelsState.value = true
                        context.vibrateTick()
                        scope.launch {
                            runCatching { store.runNetworkDiagnostics() }
                            fetchingModelsState.value = false
                            valuesState.value = store.uiSnapshot()
                            context.vibrateConfirm()
                        }
                    }
                    else -> context.vibrateTick()
                }
                is SettingControl.MemoryList -> {
                    overlayState.value = item.key
                    context.vibrateConfirm()
                }
            }
            valuesState.value = store.uiSnapshot()
        }

        fun nudge(index: Int, steps: Int) {
            val item = rows.getOrNull(index)?.item ?: return
            if (!item.enabled) return
            val control = item.control as? SettingControl.Number ?: return
            store.applyNumber(
                item.key,
                stepNumber(control.value, steps, control.min, control.max, control.step),
            )
            valuesState.value = store.uiSnapshot()
            context.vibrateTick()
        }

        // 点行与确认键走同一条路。包一层 rememberUpdatedState：pointerInput 的协程只在
        // index / row.item 变化时重启，直接闭包会把过期的 rows 抓进去，点到的就不是眼前这一行。
        val onRowTap = rememberUpdatedState { tapped: Int ->
            val target = nearestItemRow(tapped)
            cursorState.intValue = target
            activate(target)
        }

        // 表冠 / 确认键：只订阅，不依赖 Compose 焦点（真机上焦点经常被别处拿走）
        // 用 collectLatest 与 M3E 两页保持一致：这里虽然是同步函数、不会排队动画，
        // 但一旦将来有人把逐行位移改成动画，collect 就会变成"一格滚到底"。
        LaunchedEffect(values.rotaryGain, maxOffset, linePx) {
            RotaryBus.events.collectLatest { delta -> scrollByPixels(delta * values.rotaryGain) }
        }
        LaunchedEffect(rows, maxOffset, bodyLines) {
            RotaryBus.activations.collectLatest {
                activate(cursorState.intValue.coerceIn(0, (rows.size - 1).coerceAtLeast(0)))
            }
        }

        Column(
            modifier = Modifier.align(Alignment.Center).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 首行：产品名 + 页码。落在最窄的一行上，所以用 chrome 字号。
            ChromeRow(
                width = rowWidth(0),
                height = lineDp,
                style = chromeStyle,
                left = TerminalText.BANNER_NAME,
                right = TerminalText.pageLabel(offset / bodyLines + 1, (rows.size + bodyLines - 1) / bodyLines),
                maxCells = cells(0, chromeCharPx),
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(lineDp * bodyLines)
                    .clipToBounds()
                    .pointerInput(maxOffset) {
                        detectVerticalDragGestures { _, dragAmount -> scrollByPixels(-dragAmount) }
                    },
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // 只渲染"当前窗口"里的行，且每行的宽度按它在屏幕上的行号取。
                    val visibleRows = rows.drop(offset).take(bodyLines)
                    visibleRows.forEachIndexed { i, row ->
                        val index = offset + i
                        val screenRow = 1 + i
                        val selected = index == cursor
                        TerminalRowLine(
                            row = row,
                            selected = selected,
                            width = rowWidth(screenRow),
                            height = lineDp,
                            style = bodyStyle,
                            dimStyle = bodyStyle.copy(color = TerminalPalette.ForegroundDim),
                            cells = cells(screenRow, bodyCharPx),
                            modifier = Modifier
                                // 点行 = 光标移过去并执行（等同确认键）。不给涟漪：
                                // 终端外观没有 Material 反馈层，选中反白已经是反馈。
                                // 分区头（item == null）不可点：它不是可选行，点了会误触发最近的那一行。
                                .then(
                                    if (row.item != null) {
                                        Modifier.clickable(interactionSource = null, indication = null) {
                                            onRowTap.value(index)
                                        }
                                    } else {
                                        Modifier
                                    },
                                )
                                .then(
                                    if (row.item?.control is SettingControl.Number) {
                                        Modifier.pointerInput(index, row.item) {
                                            val cell = NudgeCellDp * densityScale
                                            var acc = 0f
                                            detectHorizontalDragGestures(onDragEnd = { acc = 0f }) { _, dx ->
                                                acc += dx
                                                while (acc >= cell) {
                                                    acc -= cell
                                                    nudge(index, 1)
                                                }
                                                while (acc <= -cell) {
                                                    acc += cell
                                                    nudge(index, -1)
                                                }
                                            }
                                        }
                                    } else {
                                        Modifier
                                    },
                                ),
                        )
                    }
                }
            }

            // 末行：当前分区 + 版本号。
            ChromeRow(
                width = rowWidth(lines - 1),
                height = lineDp,
                style = chromeStyle,
                left = currentSection,
                right = TerminalText.versionLabel(BuildConfig.VERSION_NAME),
                maxCells = cells(lines - 1, chromeCharPx),
            )
        }
    }

    val editKey = editingState.value
    if (editKey != null) {
        val editItem = rows.firstOrNull { it.item?.key == editKey }?.item
        if (editItem != null) {
            TerminalTextEditor(
                titleRes = editItem.titleRes,
                key = editKey,
                secret = (editItem.control as? SettingControl.Text)?.secret == true,
                store = store,
                onDone = {
                    valuesState.value = store.uiSnapshot()
                    editingState.value = null
                },
                onCancel = { editingState.value = null },
            )
        } else {
            editingState.value = null
        }
    }

    when (overlayState.value) {
        SettingsKey.MODEL_CONFIG -> {
            val tuning = (rows.firstOrNull { it.item?.key == SettingsKey.MODEL_CONFIG }?.item?.control
                as? SettingControl.ModelTuning)
            if (tuning != null) {
                TerminalModelTuningOverlay(
                    tuning = tuning,
                    values = values,
                    store = store,
                    onChanged = { valuesState.value = store.uiSnapshot() },
                    onClose = { overlayState.value = null },
                )
            } else {
                overlayState.value = null
            }
        }
        SettingsKey.MEMORY_MANAGE -> TerminalMemoryOverlay(
            store = store,
            onChanged = { valuesState.value = store.uiSnapshot() },
            onClose = { overlayState.value = null },
        )
        else -> Unit
    }
}

/**
 * 顶栏 / 状态行：左右两端各一段字，整体宽度等于该行的可用宽度。
 *
 * 这两行落在最窄的屏幕上（首行与末行），所以宽度由行号决定，不能 `fillMaxWidth`
 * —— 满宽会把字推到圆弧外面去。
 */
@Composable
private fun ChromeRow(
    width: Dp,
    height: Dp,
    style: TextStyle,
    left: String,
    right: String,
    maxCells: Int,
) {
    Row(
        modifier = Modifier.width(width).height(height),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        BasicText(
            text = left.take(maxCells.coerceAtLeast(1)),
            style = style,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
        )
        BasicText(
            text = right.take(maxCells.coerceAtLeast(1)),
            style = style,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
        )
    }
}

/** 终端的一行：分区头（[item] == null）或普通设置行。 */
private data class TerminalRow(
    /** 该行所属分区的标题资源（给状态行）。 */
    val sectionTitleRes: Int,
    /** null = 分区头。 */
    val item: SettingItem? = null,
)

/** 快照 -> 终端行。分区头自成一行，不额外占行（`# 标题 ─────`）。 */
private fun terminalRows(values: SettingsValues, migrationAvailable: Boolean): List<TerminalRow> = buildList {
    buildSettingsSections(values, migrationAvailable).forEach { section ->
        add(TerminalRow(sectionTitleRes = section.titleRes))
        section.items.forEach { item ->
            add(TerminalRow(sectionTitleRes = section.titleRes, item = item))
        }
    }
}

/**
 * 一行终端文本。
 *
 * 选中行反白（绿底黑字）；分区头画 `# 标题 ─────` 并把横线补满本行；
 * 数值行在选中时用字符条替代表述，让"这一行能左右调"这件事在选中态自己说出来。
 */
@Composable
private fun TerminalRowLine(
    row: TerminalRow,
    selected: Boolean,
    width: Dp,
    height: Dp,
    style: TextStyle,
    dimStyle: TextStyle,
    cells: Int,
    modifier: Modifier = Modifier,
) {
    val fill = if (selected) TerminalPalette.Selected else null
    val foreground = if (selected) TerminalPalette.OnSelected else TerminalPalette.Foreground
    val background = if (fill != null) Modifier.background(fill) else Modifier

    Box(
        modifier = modifier.width(width).height(height).then(background),
        contentAlignment = Alignment.CenterStart,
    ) {
        val item = row.item
        if (item == null) {
            BasicText(
                text = TerminalText.sectionHeader(stringResource(row.sectionTitleRes), cells),
                style = dimStyle.copy(color = if (selected) foreground else TerminalPalette.ForegroundDim),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 标题与取值各占一半：取值长时**两侧都省略**，而不是把标题挤成空
                BasicText(
                    text = TerminalText.decorate(stringResource(item.titleRes), active = selected),
                    style = style.copy(color = if (item.enabled) foreground else dimStyle.color),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                BasicText(
                    text = terminalValueText(item, selected),
                    style = style.copy(
                        color = if (item.enabled) foreground else dimStyle.color,
                        textAlign = TextAlign.End,
                    ),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** 右列取值：开关是 `[ ON  ]`、选项是标签、数值是数字（选中时加字符条）、文本是掩码或内容。 */
@Composable
private fun terminalValueText(item: SettingItem, selected: Boolean): String = when (val control = item.control) {
    is SettingControl.Toggle -> TerminalText.toggleValue(control.on)
    is SettingControl.Choice -> {
        val matched = control.options.firstOrNull { it.value == control.current }
            ?: ChoiceOption(control.current)
        val label = matched.labelRes?.let { stringResource(it) }
            ?: matched.label
            ?: matched.value.ifBlank { stringResource(R.string.settings_value_empty) }
        if (selected) "$label ▸" else label
    }
    is SettingControl.Number -> {
        val unit = numberValueText(control)
        if (selected) TerminalText.valueBar(control.value, control.min, control.max) + " " + unit else unit
    }
    is SettingControl.Text -> when {
        !control.secret -> control.display.ifBlank { stringResource(R.string.settings_value_empty) }
        control.display == MASKED_SECRET -> stringResource(R.string.settings_value_secret_set)
        else -> stringResource(R.string.settings_value_secret_unset)
    }
    // 终端一行放不下 `ip:port`（半列约十格），右列给访问码；地址在 M3E 的详情页里，
    // 而确认键在两种外观下都复制完整地址。
    // 先判地址：服务没在跑时访问码照样存在（它是持久化的），先判码就永远说不出"未运行"。
    is SettingControl.Info -> when {
        control.address.isBlank() -> stringResource(R.string.settings_console_not_running)
        control.code.isNotBlank() -> control.code
        else -> stringResource(R.string.settings_console_code_missing)
    }
    is SettingControl.ModelTuning -> {
        val flags = buildString {
            append(if (control.supportsToolCall) "T" else "-")
            append(if (control.supportsVision) "V" else "-")
            append(if (control.supportsThinking) "R" else "-")
        }
        val summary = "$flags ${control.effort.name.take(3)}"
        if (selected) "$summary ▸" else summary
    }
    is SettingControl.Action -> {
        val label = actionValueText(control)
        if (selected) "$label ▸" else label
    }
    is SettingControl.MemoryList -> {
        val label = stringResource(R.string.settings_section_items, control.count)
        if (selected) "$label ▸" else label
    }
}

/**
 * 编辑页的起始文本。
 *
 * 非密钥行用现值起步：改一个字符不必整串重打，直接按保存也不会把已有地址/提示词清空
 * （`MCP_ENDPOINT` 与系统提示词都允许空值，空值等于清空）。
 * **密钥原文永不回填** —— 它根本不在快照里。
 */
private fun currentTextFor(key: SettingsKey, store: SettingsStore): String {
    val values = store.uiSnapshot()
    return when (key) {
        SettingsKey.BASE_URL -> values.baseUrl
        SettingsKey.MODEL_ALIAS -> values.modelAliases[values.modelName.lowercase()].orEmpty()
        SettingsKey.MODEL_EFFORT_VALUE -> values.modelEffortValue
        SettingsKey.PROXY_URL -> values.proxyUrl
        SettingsKey.MCP_ENDPOINT -> values.mcpEndpoint
        SettingsKey.MCP_DISABLED_TOOLS -> values.mcpDisabledToolsDisplay
        SettingsKey.SUMMARY_MODEL -> values.summaryModel
        SettingsKey.SYSTEM_PROMPT -> values.systemPrompt
        else -> ""
    }
}

/**
 * 终端页内文本编辑（全屏浮层）。
 *
 * **输入框永远从空开始**：密钥类的原文不参与任何回填，所以"掩码被写回"这条路不存在。
 * 校验失败不写盘、只把原因打在下面一行 —— 终端里报错就该是"一行字 + 光标还在"。
 */
@Composable
private fun TerminalTextEditor(
    @androidx.annotation.StringRes titleRes: Int,
    key: SettingsKey,
    secret: Boolean,
    store: SettingsStore,
    onDone: () -> Unit,
    onCancel: () -> Unit,
) {
    var draft by remember(key) { mutableStateOf(currentTextFor(key, store)) }
    var problem by remember { mutableStateOf<EndpointProblem?>(null) }
    // 密钥空草稿的二次确认：第一次回车只把原因打出来，第二次才真的清空
    var armed by remember(key) { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val style = TextStyle(
        color = TerminalPalette.Foreground,
        fontFamily = FontFamily.Monospace,
        fontSize = TerminalGrid.FontSizeSp.sp,
        lineHeight = TerminalGrid.FontSizeSp.sp,
    )
    val dimStyle = style.copy(color = TerminalPalette.ForegroundDim)

    BackHandler { onCancel() }
    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    fun save() {
        val error = validateSettingText(key, draft)
        if (error != null) {
            if (error == EndpointProblem.CLEAR_CONFIRM && armed) {
                store.applyText(key, draft)
                onDone()
                return
            }
            problem = error
            armed = error == EndpointProblem.CLEAR_CONFIRM
            return
        }
        store.applyText(key, draft)
        onDone()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TerminalPalette.Background),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 40.dp),
        ) {
            BasicText(
                text = TerminalText.sectionHeader(stringResource(titleRes), TerminalText.RULE_CELLS),
                style = dimStyle,
            )
            // 输入行：`> ` + 输入框（空时显示暗色占位）
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(text = TerminalText.ROW_PREFIX, style = style)
                Box(modifier = Modifier.weight(1f)) {
                    if (draft.isEmpty()) {
                        BasicText(text = TerminalText.CURSOR_BLOCK, style = dimStyle)
                    }
                    BasicTextField(
                        value = draft,
                        onValueChange = {
                            draft = it
                            problem = null
                            armed = false
                        },
                        textStyle = style,
                        cursorBrush = SolidColor(TerminalPalette.Foreground),
                        singleLine = true,
                        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(
                            imeAction = ImeAction.Done,
                            keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
                        ),
                        keyboardActions = KeyboardActions(onDone = { save() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester),
                    )
                }
            }
            // 校验失败：只写原因，不写盘
            val error = problem
            if (error != null) {
                BasicText(
                    text = TerminalText.ROW_PREFIX + stringResource(error.messageRes()),
                    style = style,
                )
            }
            BasicText(
                text = TerminalText.sectionHeader(
                    stringResource(R.string.settings_terminal_hint_save),
                    TerminalText.RULE_CELLS,
                ),
                style = dimStyle,
            )
        }
    }
}

/** 终端模式单模型调校与自定义模型追加浮层。 */
@Composable
private fun TerminalModelTuningOverlay(
    tuning: SettingControl.ModelTuning,
    values: SettingsValues,
    store: SettingsStore,
    onChanged: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var customModelDraft by remember { mutableStateOf("") }
    val style = TextStyle(
        color = TerminalPalette.Foreground,
        fontFamily = FontFamily.Monospace,
        fontSize = TerminalGrid.FontSizeSp.sp,
        lineHeight = TerminalGrid.FontSizeSp.sp,
    )
    val dimStyle = style.copy(color = TerminalPalette.ForegroundDim)
    val efforts = ReasoningEffort.entries

    BackHandler { onClose() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TerminalPalette.Background),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BasicText(
                text = TerminalText.sectionHeader(tuning.modelId, TerminalText.RULE_CELLS),
                style = dimStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TerminalOverlayActionRow(
                title = stringResource(R.string.settings_model_cap_tools),
                value = TerminalText.toggleValue(tuning.supportsToolCall),
                style = style,
                onClick = {
                    store.saveModelConfig(tuning.copy(supportsToolCall = !tuning.supportsToolCall))
                    context.vibrateConfirm()
                    onChanged()
                },
            )
            TerminalOverlayActionRow(
                title = stringResource(R.string.settings_row_vision_enabled),
                value = TerminalText.toggleValue(tuning.supportsVision),
                style = style,
                onClick = {
                    store.saveModelConfig(tuning.copy(supportsVision = !tuning.supportsVision))
                    context.vibrateConfirm()
                    onChanged()
                },
            )
            TerminalOverlayActionRow(
                title = stringResource(R.string.settings_row_default_thinking),
                value = TerminalText.toggleValue(tuning.supportsThinking),
                style = style,
                onClick = {
                    store.saveModelConfig(tuning.copy(supportsThinking = !tuning.supportsThinking))
                    context.vibrateConfirm()
                    onChanged()
                },
            )
            TerminalOverlayActionRow(
                title = stringResource(R.string.settings_row_reasoning_effort),
                value = "${tuning.effort.name} ▸",
                style = style,
                onClick = {
                    val next = efforts[(efforts.indexOf(tuning.effort) + 1) % efforts.size]
                    store.saveModelConfig(tuning.copy(effort = next))
                    context.vibrateConfirm()
                    onChanged()
                },
            )
            TerminalOverlayActionRow(
                title = stringResource(R.string.settings_row_temperature),
                value = tuning.tempOverride?.let { formatNumber(it, 1) } ?: formatNumber(values.temperature, 1),
                style = style,
                onClick = {
                    val base = tuning.tempOverride ?: values.temperature
                    val next = if (base >= TEMPERATURE_MAX) null else stepNumber(
                        base,
                        1,
                        TEMPERATURE_MIN,
                        TEMPERATURE_MAX,
                        TEMPERATURE_STEP,
                    )
                    store.saveModelConfig(tuning.copy(tempOverride = next))
                    context.vibrateTick()
                    onChanged()
                },
            )
            TerminalOverlayActionRow(
                title = stringResource(R.string.settings_row_top_p),
                value = tuning.topPOverride?.let { formatNumber(it, 2) } ?: formatNumber(values.samplingTopP, 2),
                style = style,
                onClick = {
                    val base = tuning.topPOverride ?: values.samplingTopP
                    val next = if (base >= TOP_P_MAX) TOP_P_MIN else stepNumber(
                        base,
                        1,
                        TOP_P_MIN,
                        TOP_P_MAX,
                        TOP_P_STEP,
                    )
                    store.saveModelConfig(tuning.copy(topPOverride = next))
                    context.vibrateTick()
                    onChanged()
                },
            )
            BasicText(
                text = TerminalText.sectionHeader(
                    stringResource(R.string.settings_model_custom_add),
                    TerminalText.RULE_CELLS,
                ),
                style = dimStyle,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(text = TerminalText.ROW_PREFIX, style = style)
                Box(modifier = Modifier.weight(1f)) {
                    if (customModelDraft.isEmpty()) {
                        BasicText(text = stringResource(R.string.settings_text_placeholder), style = dimStyle)
                    }
                    BasicTextField(
                        value = customModelDraft,
                        onValueChange = { customModelDraft = it },
                        textStyle = style,
                        cursorBrush = SolidColor(TerminalPalette.Foreground),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                BasicText(
                    text = "[${stringResource(R.string.settings_action_save)}]",
                    style = style,
                    modifier = Modifier.clickable(interactionSource = null, indication = null) {
                        val trimmed = customModelDraft.trim()
                        if (store.addCustomModel(trimmed)) {
                            store.applyChoice(SettingsKey.MODEL, trimmed)
                            customModelDraft = ""
                            context.vibrateConfirm()
                            onChanged()
                        } else {
                            context.vibrateTick()
                        }
                    },
                )
            }
            TerminalOverlayActionRow(
                title = stringResource(R.string.settings_detail_back),
                value = "<",
                style = dimStyle,
                onClick = onClose,
            )
        }
    }
}

/** 终端模式长期记忆条目查看、增删与独立清空浮层。 */
@Composable
private fun TerminalMemoryOverlay(
    store: SettingsStore,
    onChanged: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var entries by remember { mutableStateOf(store.listMemoryEntries()) }
    var draft by remember { mutableStateOf("") }
    var clearArmed by remember { mutableStateOf(false) }
    val style = TextStyle(
        color = TerminalPalette.Foreground,
        fontFamily = FontFamily.Monospace,
        fontSize = TerminalGrid.FontSizeSp.sp,
        lineHeight = TerminalGrid.FontSizeSp.sp,
    )
    val dimStyle = style.copy(color = TerminalPalette.ForegroundDim)

    BackHandler { onClose() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TerminalPalette.Background),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BasicText(
                text = TerminalText.sectionHeader(
                    stringResource(R.string.settings_row_memory_manage),
                    TerminalText.RULE_CELLS,
                ),
                style = dimStyle,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(text = TerminalText.ROW_PREFIX, style = style)
                Box(modifier = Modifier.weight(1f)) {
                    if (draft.isEmpty()) {
                        BasicText(text = stringResource(R.string.settings_memory_add), style = dimStyle)
                    }
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        textStyle = style,
                        cursorBrush = SolidColor(TerminalPalette.Foreground),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                BasicText(
                    text = "[+]",
                    style = style,
                    modifier = Modifier.clickable(interactionSource = null, indication = null) {
                        if (store.addMemoryEntry(draft) != null) {
                            draft = ""
                            clearArmed = false
                            entries = store.listMemoryEntries()
                            context.vibrateConfirm()
                            onChanged()
                        } else {
                            context.vibrateTick()
                        }
                    },
                )
            }
            if (entries.isEmpty()) {
                BasicText(
                    text = stringResource(R.string.settings_value_empty),
                    style = dimStyle,
                )
            } else {
                entries.forEach { entry ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(
                            text = TerminalText.ROW_PREFIX + entry.content,
                            style = style,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        BasicText(
                            text = "[${stringResource(R.string.settings_memory_delete)}]",
                            style = dimStyle,
                            modifier = Modifier.clickable(interactionSource = null, indication = null) {
                                if (store.deleteMemoryEntry(entry.id)) {
                                    entries = store.listMemoryEntries()
                                    clearArmed = false
                                    context.vibrateConfirm()
                                    onChanged()
                                }
                            },
                        )
                    }
                }
            }
            TerminalOverlayActionRow(
                title = stringResource(
                    if (clearArmed) R.string.settings_memory_clear_confirm else R.string.settings_memory_clear,
                ),
                value = "!",
                style = style,
                onClick = {
                    if (clearArmed) {
                        store.clearOnlyMemory()
                        entries = store.listMemoryEntries()
                        clearArmed = false
                        context.vibrateConfirm()
                        onChanged()
                    } else {
                        clearArmed = true
                        context.vibrateTick()
                    }
                },
            )
            TerminalOverlayActionRow(
                title = stringResource(R.string.settings_detail_back),
                value = "<",
                style = dimStyle,
                onClick = onClose,
            )
        }
    }
}

@Composable
private fun TerminalOverlayActionRow(
    title: String,
    value: String,
    style: TextStyle,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(interactionSource = null, indication = null, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        BasicText(
            text = title,
            style = style,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        BasicText(
            text = value,
            style = style,
            maxLines = 1,
        )
    }
}
