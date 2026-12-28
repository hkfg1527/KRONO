package com.example.myapplication.presentation.ui.settings

import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import com.example.myapplication.R
import com.example.myapplication.agent.ExtensionKind
import com.example.myapplication.agent.extensions.TrustedExtensionRelease
import com.example.myapplication.agent.terminal.EphemeralTerminalOutput
import com.example.myapplication.agent.terminal.LocalTerminalAction
import com.example.myapplication.agent.terminal.LocalTerminalEnd
import com.example.myapplication.agent.terminal.LocalTerminalInput
import com.example.myapplication.agent.terminal.parseLocalTerminalInput
import com.example.myapplication.presentation.ui.metrics.currentScreenOrientation
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal enum class OwnerToolEntry {
    EXTENSIONS,
    TERMINAL,
    MODELS,
}

private enum class OwnerPage(
    val text: Int,
    @DrawableRes val iconRes: Int,
    val kind: ExtensionKind? = null,
) {
    Python(R.string.settings_owner_import_python, R.drawable.ic_m3_code_24, ExtensionKind.PYTHON),
    Cli(R.string.settings_owner_import_cli, R.drawable.ic_m3_terminal_24, ExtensionKind.CLI),
    Terminal(R.string.settings_owner_pty, R.drawable.ic_drawer_bolt),
    Models(R.string.settings_owner_model_review, R.drawable.ic_m3_compare_24),
}

@Composable
internal fun OwnerToolsPage(
    onBack: () -> Unit,
    initialPage: OwnerToolEntry? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val operations = remember(context, scope) { AndroidOwnerOperations(context, scope) }
    OwnerToolsPage(operations, onBack, initialPage)
}

@Composable
internal fun OwnerToolsPage(
    operations: OwnerOperations,
    onBack: () -> Unit,
    initialPage: OwnerToolEntry? = null,
) {
    val runner = remember(operations) { OwnerActionRunner(operations) }
    val fixedPage = when (initialPage) {
        OwnerToolEntry.TERMINAL -> OwnerPage.Terminal
        OwnerToolEntry.MODELS -> OwnerPage.Models
        OwnerToolEntry.EXTENSIONS, null -> null
    }
    var selected by remember(initialPage) { mutableStateOf<OwnerPage?>(fixedPage) }
    val current = selected
    val back: () -> Unit = {
        if (selected != null && fixedPage == null) {
            selected = null
        } else {
            onBack()
        }
    }
    BackHandler(onBack = back)
    if (current != null) {
        // A child page owns its I/O scope and picker selection. Leaving it revokes the PTY
        // lease and drops the URI. A confirmed conversation task remains in normal Chat.
        androidx.compose.runtime.key(current) {
            OwnerActionPage(current, operations, runner, back)
        }
        return
    }

    val menuPages = when (initialPage) {
        OwnerToolEntry.EXTENSIONS -> listOf(OwnerPage.Python, OwnerPage.Cli)
        else -> OwnerPage.entries
    }
    val menuTitle = if (initialPage == OwnerToolEntry.EXTENSIONS) {
        R.string.settings_row_extensions_open
    } else {
        R.string.settings_owner_tools
    }
    SettingsScreenScaffold(state = rememberTransformingLazyColumnState(), onBack = back) { motion ->
        item(key = "owner-title") {
            SettingsHeaderRow(stringResource(menuTitle), motion = motion, onBack = back)
        }
        menuPages.chunked(2).forEach { pair ->
            item(key = pair.first().name) {
                if (pair.size == 2 && androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.15f) {
                    BentoActionPair(
                        leftIconRes = pair[0].iconRes,
                        leftLabel = stringResource(pair[0].text),
                        rightIconRes = pair[1].iconRes,
                        rightLabel = stringResource(pair[1].text),
                        onLeft = { selected = pair[0] },
                        onRight = { selected = pair[1] },
                    )
                } else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    pair.forEach { page ->
                        OwnerTonalButton(
                            text = stringResource(page.text),
                            iconRes = page.iconRes,
                            onClick = { selected = page },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OwnerActionPage(
    page: OwnerPage,
    operations: OwnerOperations,
    runner: OwnerActionRunner,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val kind = page.kind
    var busy by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<OwnerOutcome?>(null) }
    var selectedArchive by remember { mutableStateOf<Uri?>(null) }
    var release by remember { mutableStateOf<TrustedExtensionRelease?>(null) }
    var trusted by remember { mutableStateOf<Boolean?>(null) }
    val pickArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        selectedArchive = uri
        outcome = null
    }
    var terminalLog by remember { mutableStateOf(EphemeralTerminalOutput()) }
    var terminalDraft by remember { mutableStateOf("") }
    var terminalInputError by remember { mutableStateOf<Int?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val orientation = currentScreenOrientation()
    var terminalForeground by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var terminalAvailable by remember { mutableStateOf(false) }
    var terminalCommands by remember { mutableStateOf<Channel<LocalTerminalInput>?>(null) }
    var terminalJob by remember { mutableStateOf<Job?>(null) }
    var terminalDiagnosticJob by remember { mutableStateOf<Job?>(null) }
    var terminalEnd by remember { mutableStateOf<LocalTerminalEnd?>(null) }
    var terminalBusy by remember { mutableStateOf(false) }
    var choices by remember { mutableStateOf<OwnerModelChoices?>(null) }
    var selectedProfiles by remember { mutableStateOf<List<OwnerProfile>>(emptyList()) }
    var prompt by remember { mutableStateOf("") }
    var rounds by remember { mutableStateOf(1) }
    var synthesize by remember { mutableStateOf(false) }
    LaunchedEffect(page) {
        try {
            if (kind != null) {
                trusted = operations.hasTrustedArchive(kind)
                release = operations.trustedRelease(kind)
            }
            if (page == OwnerPage.Models) choices = operations.modelChoices()
            if (page == OwnerPage.Terminal) terminalAvailable = operations.localTerminalAvailable()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            outcome = OwnerOutcome.Failure
        }
    }

    fun stopTerminal() {
        terminalEnd = LocalTerminalEnd.Closed
        terminalDraft = ""
        terminalInputError = null
        // Detach the display buffer before cancelling so an in-flight read can never repopulate it.
        terminalLog.close()
        terminalCommands?.cancel()
        terminalJob?.cancel()
    }

    fun submitTerminalInput(input: LocalTerminalInput?) {
        if (!terminalForeground || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !terminalBusy) return
        if (input == null) {
            terminalInputError = R.string.settings_owner_terminal_invalid_input
        } else if (input == LocalTerminalAction.Exit) {
            stopTerminal()
        } else if (terminalCommands?.trySend(input)?.isSuccess == true) {
            terminalInputError = null
            terminalDraft = ""
        } else {
            terminalInputError = R.string.settings_owner_terminal_queue_full
        }
    }

    if (page == OwnerPage.Terminal) {
        DisposableEffect(lifecycle, orientation) {
            terminalForeground = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> terminalForeground = true
                    Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                        terminalForeground = false
                        if (terminalBusy || terminalLog.state.value.isNotEmpty() || terminalDraft.isNotEmpty()) {
                            stopTerminal()
                        }
                        terminalDiagnosticJob?.cancel()
                    }
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                if (terminalBusy || terminalLog.state.value.isNotEmpty() || terminalDraft.isNotEmpty()) {
                    stopTerminal()
                }
                terminalDiagnosticJob?.cancel()
            }
        }
    }

    // Only the visible affirmative button calls this; no task is launched by composition,
    // restoration, a selection change, or an activity-result callback.
    fun approve(action: OwnerAction) {
        if (busy || outcome == OwnerOutcome.ModelAccepted) return
        if (action == OwnerAction.TerminalDiagnostic &&
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val permit = OwnerActionPermit.confirm(action)
        busy = true
        outcome = null
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                outcome = runner.run(permit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                outcome = OwnerOutcome.Failure
            } finally {
                busy = false
            }
        }
        if (action == OwnerAction.TerminalDiagnostic) terminalDiagnosticJob = job
    }

    SettingsScreenScaffold(
        state = rememberTransformingLazyColumnState(), onBack = onBack,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "title") {
            SettingsHeaderRow(stringResource(page.text), motion = motion, onBack = onBack)
        }
        when {
            kind != null -> {
                item(key = "policy") { OwnerInfoCard(stringResource(R.string.settings_owner_import_policy)) }
                if (trusted == false) {
                    item(key = "no-pins") {
                        OwnerInfoCard(stringResource(R.string.settings_owner_no_pins), isError = true)
                    }
                }
                release?.let { pinned ->
                    item(key = "release-meta") {
                        OwnerInfoCard(
                            text = stringResource(
                                R.string.settings_owner_download_from,
                                pinned.source.host,
                                pinned.version,
                                pinned.bytes,
                            ),
                        )
                    }
                    item(key = "confirm-download") {
                        OwnerPrimaryButton(
                            text = stringResource(R.string.settings_owner_confirm_download),
                            iconRes = R.drawable.ic_m3_download_24,
                            enabled = !busy,
                            onClick = { approve(OwnerAction.Download(pinned)) },
                        )
                    }
                }
                item(key = "pick") {
                    OwnerTonalButton(
                        text = stringResource(R.string.settings_owner_choose_zip),
                        iconRes = R.drawable.ic_drawer_folder_open,
                        secondaryText = if (selectedArchive != null) {
                            stringResource(R.string.settings_owner_selected)
                        } else {
                            null
                        },
                        enabled = !busy && trusted == true,
                        onClick = { pickArchive.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
                    )
                }
                item(key = "confirm-import") {
                    OwnerPrimaryButton(
                        text = stringResource(R.string.settings_owner_confirm_import),
                        iconRes = R.drawable.ic_m3_archive_24,
                        enabled = !busy && trusted == true && selectedArchive != null,
                        onClick = {
                            selectedArchive?.let { uri ->
                                selectedArchive = null
                                approve(OwnerAction.Import(kind, uri.toString()))
                            }
                        },
                    )
                }
            }
            page == OwnerPage.Terminal -> {
                item(key = "terminal-policy") { OwnerInfoCard(stringResource(R.string.settings_owner_pty_policy)) }
                item(key = "confirm-terminal") {
                    OwnerPrimaryButton(
                        text = stringResource(R.string.settings_owner_confirm_pty),
                        iconRes = R.drawable.ic_drawer_bolt,
                        enabled = !busy && !terminalBusy && terminalForeground,
                        onClick = { approve(OwnerAction.TerminalDiagnostic) },
                    )
                }
                item(key = "terminal-interactive-policy") {
                    OwnerInfoCard(stringResource(R.string.settings_owner_terminal_interactive_policy))
                }
                item(key = "terminal-interactive-start") {
                    OwnerPrimaryButton(
                        text = stringResource(R.string.settings_owner_terminal_start),
                        iconRes = R.drawable.ic_m3_play_24,
                        enabled = !busy && !terminalBusy && terminalAvailable && terminalForeground,
                        onClick = {
                            if (!terminalBusy && terminalAvailable &&
                                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                val channel = Channel<LocalTerminalInput>(4)
                                val permit = OwnerActionPermit.confirm(OwnerAction.InteractiveTerminal)
                                val log = EphemeralTerminalOutput()
                                terminalLog = log
                                terminalDraft = ""
                                terminalInputError = null
                                terminalBusy = true
                                terminalEnd = null
                                terminalCommands = channel
                                terminalJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    try {
                                        val end = operations.openLocalTerminal(permit, channel, log::push)
                                        if (terminalCommands === channel) terminalEnd = end
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        if (terminalCommands === channel) terminalEnd = LocalTerminalEnd.Unavailable
                                    } finally {
                                        log.close()
                                        channel.cancel()
                                        if (terminalCommands === channel) {
                                            terminalCommands = null
                                            terminalDraft = ""
                                            terminalBusy = false
                                        }
                                    }
                                }
                            }
                        },
                    )
                }
                if (terminalBusy) {
                    val operationsByLabel = listOf(
                        LocalTerminalAction.PrintDirectory to R.string.settings_owner_terminal_pwd,
                        LocalTerminalAction.ListDirectory to R.string.settings_owner_terminal_list,
                        LocalTerminalAction.Clock to R.string.settings_owner_terminal_clock,
                    )
                    operationsByLabel.forEach { (action, label) ->
                        item(key = "pty-${action.name}") {
                            OwnerTonalButton(
                                text = stringResource(label),
                                iconRes = R.drawable.ic_m3_terminal_24,
                                enabled = terminalForeground,
                                onClick = { submitTerminalInput(action) },
                            )
                        }
                    }
                    item(key = "terminal-command") {
                        // Wear Compose M3 1.7.1 AAR has no TextField; reuse M3ESettingsTextField
                        // (BasicTextField styled with surfaceContainerHigh + focus/error border).
                        M3ESettingsTextField(
                            value = terminalDraft,
                            onValueChange = { terminalDraft = it.take(160); terminalInputError = null },
                            placeholder = stringResource(R.string.settings_owner_terminal_input_hint),
                            hintLines = 3,
                            shape = MaterialTheme.shapes.medium,
                            textAlign = TextAlign.Start,
                            enabled = terminalForeground,
                            isError = terminalInputError != null,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = {
                                if (terminalForeground && terminalDraft.isNotBlank()) {
                                    submitTerminalInput(parseLocalTerminalInput(terminalDraft))
                                }
                            }),
                        )
                    }
                    item(key = "terminal-send") {
                        OwnerPrimaryButton(
                            text = stringResource(R.string.settings_owner_terminal_send),
                            iconRes = R.drawable.ic_m3_terminal_24,
                            enabled = terminalForeground && terminalDraft.isNotBlank(),
                            onClick = { submitTerminalInput(parseLocalTerminalInput(terminalDraft)) },
                        )
                    }
                    terminalInputError?.let { error ->
                        item(key = "terminal-input-error") {
                            OwnerInfoCard(stringResource(error), isError = true)
                        }
                    }
                    item(key = "terminal-stop") {
                        OwnerTonalButton(
                            text = stringResource(R.string.settings_owner_terminal_stop),
                            iconRes = R.drawable.ic_m3_stop_24,
                            onClick = { stopTerminal() },
                        )
                    }
                    item(key = "terminal-exit") {
                        OwnerTonalButton(
                            text = stringResource(R.string.settings_owner_terminal_exit),
                            iconRes = R.drawable.ic_close_24,
                            onClick = { stopTerminal(); onBack() },
                        )
                    }
                }
                item(key = "terminal-transcript") {
                    val transcript by terminalLog.state.collectAsState()
                    if (transcript.isNotEmpty()) {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ),
                            contentPadding = SettingsLayout.RowContentPadding,
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 100.dp)
                                    .verticalScroll(rememberScrollState()),
                            ) {
                                Text(
                                    text = transcript,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
                terminalEnd?.let { ended ->
                    item(key = "terminal-end") {
                        OwnerInfoCard(
                            text = stringResource(
                                when (ended) {
                                    LocalTerminalEnd.Closed -> R.string.settings_owner_terminal_closed
                                    LocalTerminalEnd.Expired -> R.string.settings_owner_terminal_expired
                                    LocalTerminalEnd.OutputLimit -> R.string.settings_owner_terminal_full
                                    LocalTerminalEnd.WriteFailed, LocalTerminalEnd.Unavailable -> R.string.settings_owner_terminal_fail
                                },
                            ),
                            isError = ended == LocalTerminalEnd.WriteFailed || ended == LocalTerminalEnd.Unavailable,
                        )
                    }
                }
            }
            page == OwnerPage.Models -> {
                item(key = "model-policy") { OwnerInfoCard(stringResource(R.string.settings_owner_model_policy)) }
                val current = choices
                if (current != null && current.session != null && current.available.size >= 2) {
                    item(key = "session") {
                        OwnerInfoCard(stringResource(R.string.settings_owner_session, current.title))
                    }
                    current.available.forEach { profile ->
                        item(key = "profile-${profile.id}") {
                            val isSelected = profile in selectedProfiles
                            val isEnabled = !busy && outcome != OwnerOutcome.ModelAccepted &&
                                (isSelected || selectedProfiles.size < 2)
                            val subtitle = if (isSelected) {
                                "${profile.host} · ${profile.model} · ${stringResource(R.string.settings_owner_selected)}"
                            } else {
                                "${profile.host} · ${profile.model}"
                            }
                            val onToggle: () -> Unit = {
                                selectedProfiles = if (isSelected) selectedProfiles - profile
                                    else selectedProfiles + profile
                            }
                            if (isSelected) {
                                OwnerPrimaryButton(
                                    text = profile.label,
                                    secondaryText = subtitle,
                                    enabled = isEnabled,
                                    onClick = onToggle,
                                )
                            } else {
                                OwnerTonalButton(
                                    text = profile.label,
                                    secondaryText = subtitle,
                                    enabled = isEnabled,
                                    onClick = onToggle,
                                )
                            }
                        }
                    }
                    item(key = "prompt") {
                        // Wear Compose M3 1.7.1 AAR has no TextField; reuse M3ESettingsTextField
                        // (BasicTextField styled with surfaceContainerHigh + focus/error border).
                        M3ESettingsTextField(
                            value = prompt,
                            onValueChange = { prompt = it.take(OwnerActionRunner.MODEL_PROMPT_MAX) },
                            placeholder = stringResource(R.string.settings_owner_model_prompt),
                            enabled = !busy && outcome != OwnerOutcome.ModelAccepted,
                            maxLines = 4,
                            textAlign = TextAlign.Start,
                            keyboardOptions = KeyboardOptions.Default,
                            shape = MaterialTheme.shapes.medium,
                        )
                    }
                    item(key = "rounds") {
                        OwnerTonalButton(
                            text = stringResource(R.string.settings_owner_review_rounds),
                            iconRes = R.drawable.ic_m3_repeat_24,
                            secondaryText = rounds.toString(),
                            enabled = !busy && outcome != OwnerOutcome.ModelAccepted,
                            onClick = { rounds = rounds % 3 + 1 },
                        )
                    }
                    current.main?.let { main ->
                        item(key = "synthesis") {
                            val subtitle = if (synthesize) {
                                "✓ · ${main.host} · ${main.model}"
                            } else {
                                "${main.host} · ${main.model}"
                            }
                            val isEnabled = !busy && outcome != OwnerOutcome.ModelAccepted
                            if (synthesize) {
                                OwnerPrimaryButton(
                                    text = stringResource(R.string.settings_owner_review_synthesis),
                                    iconRes = R.drawable.ic_m3_compare_24,
                                    secondaryText = subtitle,
                                    enabled = isEnabled,
                                    onClick = { synthesize = !synthesize },
                                )
                            } else {
                                OwnerTonalButton(
                                    text = stringResource(R.string.settings_owner_review_synthesis),
                                    iconRes = R.drawable.ic_m3_compare_24,
                                    secondaryText = subtitle,
                                    enabled = isEnabled,
                                    onClick = { synthesize = !synthesize },
                                )
                            }
                        }
                    }
                    val main = current.main.takeIf { synthesize }
                    val maxCalls = current.maximum(rounds, main != null)
                    val required = rounds * 2 + if (main == null) 0 else 1
                    item(key = "review-flow") {
                        OwnerInfoCard(stringResource(R.string.settings_owner_review_flow, maxCalls))
                    }
                    if (maxCalls < required) {
                        item(key = "budget") {
                            OwnerInfoCard(stringResource(R.string.settings_owner_review_short_budget), isError = true)
                        }
                    }
                    item(key = "confirm-models") {
                        OwnerPrimaryButton(
                            text = stringResource(R.string.settings_owner_confirm_models),
                            iconRes = R.drawable.ic_m3_compare_24,
                            enabled = !busy && outcome != OwnerOutcome.ModelAccepted &&
                                selectedProfiles.size == 2 && prompt.isNotBlank() && maxCalls >= required,
                            onClick = {
                                if (selectedProfiles.size == 2) approve(OwnerAction.Models(
                                    current.session, prompt.trim(), selectedProfiles[0], selectedProfiles[1],
                                    rounds, main, maxCalls, current.retries,
                                ))
                            },
                        )
                    }
                } else if (current != null) {
                    item(key = "no-models") { OwnerInfoCard(stringResource(R.string.settings_owner_model_unavailable)) }
                }
            }
        }
        if (busy) {
            item(key = "working") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.5.dp,
                        )
                        Text(
                            text = stringResource(R.string.settings_owner_working),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
        outcome?.let { result ->
            item(key = "result") {
                OwnerInfoCard(
                    text = stringResource(outcomeText(result)),
                    isError = isErrorOutcome(result),
                )
            }
        }
        if (page == OwnerPage.Models) {
            item(key = "model-review") {
                val reports by operations.modelReports.collectAsState()
                if (reports.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(SettingsLayout.DetailRowSpacing)) {
                        ListHeader { Text(stringResource(R.string.settings_owner_latest_review)) }
                        reports.forEach { report ->
                            if (report.supplier.isNotBlank()) {
                                if (report.text.isNotBlank()) {
                                    TitleCard(
                                        title = { Text(report.supplier) },
                                        content = {
                                            Text(
                                                text = report.text,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        },
                                        colors = CardDefaults.cardColors(
                                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                        ),
                                        contentPadding = SettingsLayout.RowContentPadding,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                } else {
                                    TitleCard(
                                        title = { Text(report.supplier) },
                                        colors = CardDefaults.cardColors(
                                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                        ),
                                        contentPadding = SettingsLayout.RowContentPadding,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            } else if (report.text.isNotBlank()) {
                                OwnerInfoCard(report.text)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun isErrorOutcome(status: OwnerOutcome): Boolean = when (status) {
    OwnerOutcome.Installed, OwnerOutcome.TerminalPassed, OwnerOutcome.ModelAccepted -> false
    OwnerOutcome.Refused,
    OwnerOutcome.Unavailable,
    OwnerOutcome.InstallCommitUncertain,
    OwnerOutcome.UntrustedArchive,
    OwnerOutcome.Downgrade,
    OwnerOutcome.Failure,
    OwnerOutcome.TerminalFailed,
    OwnerOutcome.Busy,
    -> true
}

private fun outcomeText(status: OwnerOutcome): Int = when (status) {
    OwnerOutcome.Refused -> R.string.settings_owner_refused
    OwnerOutcome.Unavailable -> R.string.settings_owner_unavailable
    OwnerOutcome.Installed -> R.string.settings_owner_installed
    OwnerOutcome.InstallCommitUncertain -> R.string.settings_owner_install_uncertain
    OwnerOutcome.UntrustedArchive -> R.string.settings_owner_archive_invalid
    OwnerOutcome.Downgrade -> R.string.settings_owner_downgrade
    OwnerOutcome.Failure -> R.string.settings_owner_failed
    OwnerOutcome.TerminalPassed -> R.string.settings_owner_terminal_pass
    OwnerOutcome.TerminalFailed -> R.string.settings_owner_terminal_fail
    OwnerOutcome.ModelAccepted -> R.string.settings_owner_models_accepted
    OwnerOutcome.Busy -> R.string.settings_owner_busy
}

@Composable
private fun OwnerInfoCard(
    text: String,
    isError: Boolean = false,
    @DrawableRes iconRes: Int? = if (isError) R.drawable.ic_m3_warning_24 else R.drawable.ic_m3_info_24,
) {
    val contentColor = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
    ) {
        if (iconRes != null) {
            CardHeaderRow(
                iconRes = iconRes,
                title = text,
                iconTint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                titleColor = contentColor,
                style = MaterialTheme.typography.bodySmall,
                iconSize = 16.dp,
                maxLines = Int.MAX_VALUE,
            )
        } else {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
            )
        }
    }
}

@Composable
private fun OwnerPrimaryButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    secondaryText: String? = null,
    @DrawableRes iconRes: Int? = null,
) {
    val labelContent: @Composable () -> Unit = {
        if (iconRes != null) {
            InlineIconLabel(iconRes = iconRes, label = text)
        } else {
            Text(
                text = text,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
            )
        }
    }
    if (secondaryText != null) {
        Button(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
            label = { labelContent() },
            secondaryLabel = {
                Text(
                    text = secondaryText,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
            },
        )
    } else {
        Button(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
            label = { labelContent() },
        )
    }
}

@Composable
private fun OwnerTonalButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    secondaryText: String? = null,
    @DrawableRes iconRes: Int? = null,
) {
    val labelContent: @Composable () -> Unit = {
        if (iconRes != null) {
            InlineIconLabel(iconRes = iconRes, label = text)
        } else {
            Text(
                text = text,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
            )
        }
    }
    if (secondaryText != null) {
        FilledTonalButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
            label = { labelContent() },
            secondaryLabel = {
                Text(
                    text = secondaryText,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
            },
        )
    } else {
        FilledTonalButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
            label = { labelContent() },
        )
    }
}
