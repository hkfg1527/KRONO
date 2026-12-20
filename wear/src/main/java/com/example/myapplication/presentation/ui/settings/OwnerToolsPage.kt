package com.example.myapplication.presentation.ui.settings

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import com.example.myapplication.presentation.ui.metrics.currentScreenOrientation
import androidx.compose.ui.text.input.ImeAction
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.ExtensionKind
import com.example.myapplication.agent.extensions.TrustedExtensionRelease
import com.example.myapplication.agent.terminal.LocalTerminalAction
import com.example.myapplication.agent.terminal.LocalTerminalEnd
import com.example.myapplication.agent.terminal.LocalTerminalInput
import com.example.myapplication.agent.terminal.EphemeralTerminalOutput
import com.example.myapplication.agent.terminal.parseLocalTerminalInput
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private enum class OwnerPage(val text: Int, val kind: ExtensionKind? = null) {
    Python(R.string.settings_owner_import_python, ExtensionKind.PYTHON),
    Cli(R.string.settings_owner_import_cli, ExtensionKind.CLI),
    Terminal(R.string.settings_owner_pty),
    Models(R.string.settings_owner_model_review),
}

@Composable
internal fun OwnerToolsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val operations = remember(context, scope) { AndroidOwnerOperations(context, scope) }
    OwnerToolsPage(operations, onBack)
}

@Composable
internal fun OwnerToolsPage(operations: OwnerOperations, onBack: () -> Unit) {
    val runner = remember(operations) { OwnerActionRunner(operations) }
    var selected by remember { mutableStateOf<OwnerPage?>(null) }
    val current = selected
    val back: () -> Unit = { if (selected != null) selected = null else onBack() }
    BackHandler(onBack = back)
    if (current != null) {
        // A child page owns its I/O scope and picker selection. Leaving it revokes the PTY
        // lease and drops the URI. A confirmed conversation task remains in normal Chat.
        androidx.compose.runtime.key(current) {
            OwnerActionPage(current, operations, runner, back)
        }
        return
    }

    SettingsScreenScaffold(state = rememberTransformingLazyColumnState(), onBack = back) { motion ->
        item(key = "owner-title") {
            SettingsHeaderRow(stringResource(R.string.settings_owner_tools), motion = motion, onBack = back)
        }
        OwnerPage.entries.forEach { page ->
            item(key = page.name) {
                SettingsNavRow(title = stringResource(page.text), value = "", onClick = { selected = page })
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
                item(key = "policy") { OwnerNote(stringResource(R.string.settings_owner_import_policy)) }
                if (trusted == false) {
                    item(key = "no-pins") { OwnerNote(stringResource(R.string.settings_owner_no_pins)) }
                }
                release?.let { pinned ->
                    item(key = "confirm-download") {
                        SettingsNavRow(
                            title = stringResource(R.string.settings_owner_confirm_download),
                            subtitle = stringResource(R.string.settings_owner_download_from, pinned.source.host,
                                pinned.version, pinned.bytes),
                            value = "", enabled = !busy,
                            onClick = { approve(OwnerAction.Download(pinned)) },
                        )
                    }
                }
                item(key = "pick") {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_owner_choose_zip),
                        value = if (selectedArchive != null) stringResource(R.string.settings_owner_selected) else "",
                        enabled = !busy && trusted == true,
                        onClick = { pickArchive.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
                    )
                }
                item(key = "confirm-import") {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_owner_confirm_import), value = "",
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
                item(key = "terminal-policy") { OwnerNote(stringResource(R.string.settings_owner_pty_policy)) }
                item(key = "confirm-terminal") {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_owner_confirm_pty), value = "",
                        enabled = !busy && !terminalBusy && terminalForeground,
                        onClick = { approve(OwnerAction.TerminalDiagnostic) },
                    )
                }
                item(key = "terminal-interactive-policy") {
                    OwnerNote(stringResource(R.string.settings_owner_terminal_interactive_policy))
                }
                item(key = "terminal-interactive-start") {
                    SettingsNavRow(title = stringResource(R.string.settings_owner_terminal_start), value = "",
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
                        })
                }
                if (terminalBusy) {
                    val operationsByLabel = listOf(
                        LocalTerminalAction.PrintDirectory to R.string.settings_owner_terminal_pwd,
                        LocalTerminalAction.ListDirectory to R.string.settings_owner_terminal_list,
                        LocalTerminalAction.Clock to R.string.settings_owner_terminal_clock,
                    )
                    operationsByLabel.forEach { (action, label) ->
                        item(key = "pty-${action.name}") {
                            SettingsNavRow(title = stringResource(label), value = "",
                                onClick = { submitTerminalInput(action) })
                        }
                    }
                    item(key = "terminal-command") {
                        BasicTextField(
                            value = terminalDraft,
                            onValueChange = { terminalDraft = it.take(160); terminalInputError = null },
                            singleLine = true,
                            enabled = terminalForeground,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { submitTerminalInput(parseLocalTerminalInput(terminalDraft)) }),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                            decorationBox = { input ->
                                Box {
                                    if (terminalDraft.isEmpty()) {
                                        OwnerNote(stringResource(R.string.settings_owner_terminal_input_hint))
                                    }
                                    input()
                                }
                            },
                        )
                    }
                    item(key = "terminal-send") {
                        SettingsNavRow(title = stringResource(R.string.settings_owner_terminal_send), value = "",
                            enabled = terminalForeground && terminalDraft.isNotBlank(),
                            onClick = { submitTerminalInput(parseLocalTerminalInput(terminalDraft)) })
                    }
                    terminalInputError?.let { error ->
                        item(key = "terminal-input-error") { OwnerNote(stringResource(error)) }
                    }
                    item(key = "terminal-stop") {
                        SettingsNavRow(title = stringResource(R.string.settings_owner_terminal_stop), value = "",
                            onClick = { stopTerminal() })
                    }
                    item(key = "terminal-exit") {
                        SettingsNavRow(title = stringResource(R.string.settings_owner_terminal_exit), value = "",
                            onClick = { stopTerminal() })
                    }
                }
                item(key = "terminal-transcript") {
                    val transcript by terminalLog.state.collectAsState()
                    if (transcript.isNotEmpty()) {
                        Box(Modifier.fillMaxWidth().heightIn(max = 100.dp).verticalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 6.dp)) {
                            OwnerNote(transcript)
                        }
                    }
                }
                terminalEnd?.let { ended ->
                    item(key = "terminal-end") {
                        OwnerNote(stringResource(when (ended) {
                            LocalTerminalEnd.Closed -> R.string.settings_owner_terminal_closed
                            LocalTerminalEnd.Expired -> R.string.settings_owner_terminal_expired
                            LocalTerminalEnd.OutputLimit -> R.string.settings_owner_terminal_full
                            LocalTerminalEnd.WriteFailed, LocalTerminalEnd.Unavailable -> R.string.settings_owner_terminal_fail
                        }))
                    }
                }
            }
            page == OwnerPage.Models -> {
                item(key = "model-policy") { OwnerNote(stringResource(R.string.settings_owner_model_policy)) }
                val current = choices
                if (current != null && current.session != null && current.available.size >= 2) {
                    item(key = "session") { OwnerNote(stringResource(R.string.settings_owner_session, current.title)) }
                    current.available.forEach { profile ->
                        item(key = "profile-${profile.id}") {
                            val enabled = profile in selectedProfiles
                            SettingsNavRow(
                                title = profile.label,
                                subtitle = profile.host + " · " + profile.model,
                                value = if (enabled) stringResource(R.string.settings_owner_selected) else "",
                                enabled = !busy && outcome != OwnerOutcome.ModelAccepted &&
                                    (enabled || selectedProfiles.size < 2),
                                onClick = {
                                    selectedProfiles = if (enabled) selectedProfiles - profile
                                        else selectedProfiles + profile
                                },
                            )
                        }
                    }
                    item(key = "prompt") {
                        BasicTextField(
                            value = prompt,
                            onValueChange = { prompt = it.take(OwnerActionRunner.MODEL_PROMPT_MAX) },
                            enabled = !busy && outcome != OwnerOutcome.ModelAccepted,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            maxLines = 4,
                            decorationBox = { input ->
                                androidx.compose.foundation.layout.Box(
                                    Modifier.fillMaxWidth().heightIn(min = 42.dp)
                                        .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(16.dp))
                                        .padding(horizontal = 10.dp, vertical = 8.dp)
                                ) {
                                    if (prompt.isEmpty()) OwnerNote(stringResource(R.string.settings_owner_model_prompt))
                                    input()
                                }
                            },
                        )
                    }
                    item(key = "rounds") {
                        SettingsNavRow(title = stringResource(R.string.settings_owner_review_rounds),
                            value = rounds.toString(), enabled = !busy && outcome != OwnerOutcome.ModelAccepted,
                            onClick = { rounds = rounds % 3 + 1 })
                    }
                    current.main?.let { main ->
                        item(key = "synthesis") {
                            SettingsNavRow(title = stringResource(R.string.settings_owner_review_synthesis),
                                subtitle = main.host + " · " + main.model,
                                value = if (synthesize) "✓" else "",
                                enabled = !busy && outcome != OwnerOutcome.ModelAccepted,
                                onClick = { synthesize = !synthesize })
                        }
                    }
                    val main = current.main.takeIf { synthesize }
                    val maxCalls = current.maximum(rounds, main != null)
                    val required = rounds * 2 + if (main == null) 0 else 1
                    item(key = "review-flow") {
                        OwnerNote(stringResource(R.string.settings_owner_review_flow, maxCalls))
                    }
                    if (maxCalls < required) {
                        item(key = "budget") { OwnerNote(stringResource(R.string.settings_owner_review_short_budget)) }
                    }
                    item(key = "confirm-models") {
                        SettingsNavRow(
                            title = stringResource(R.string.settings_owner_confirm_models), value = "",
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
                    item(key = "no-models") { OwnerNote(stringResource(R.string.settings_owner_model_unavailable)) }
                }
            }
        }
        if (busy) item(key = "working") { OwnerNote(stringResource(R.string.settings_owner_working)) }
        outcome?.let { result ->
            item(key = "result") { OwnerNote(stringResource(outcomeText(result))) }
        }
        if (page == OwnerPage.Models) {
            item(key = "model-review") {
                val reports by operations.modelReports.collectAsState()
                if (reports.isNotEmpty()) OwnerNote(stringResource(R.string.settings_owner_latest_review))
                reports.forEach { report ->
                    OwnerNote(listOf(report.supplier, report.text).filter(String::isNotBlank).joinToString("\n"))
                }
            }
        }
    }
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
private fun OwnerNote(text: String) {
    Text(text = text, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp))
}
