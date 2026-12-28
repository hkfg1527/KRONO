package com.example.myapplication.presentation.ui.settings

import android.content.Context
import android.net.Uri
import com.example.myapplication.agent.ExtensionKind
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ApiProtocol
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.ProviderProfile
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.broker.BrokerProfile
import com.example.myapplication.agent.broker.LocalModelReview
import com.example.myapplication.agent.broker.OWNER_REVIEW_PREFIX
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.broker.ProfileModelTransport
import com.example.myapplication.agent.broker.ReviewRoute
import com.example.myapplication.agent.broker.TaskModelOptIn
import com.example.myapplication.agent.extensions.AndroidExtensions
import com.example.myapplication.agent.extensions.InstallResult
import com.example.myapplication.agent.extensions.TrustedExtensionRelease
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.runtime.RuntimeAccessRevoked
import com.example.myapplication.agent.runtime.RuntimeNotSent
import com.example.myapplication.agent.runtime.RuntimeQueueBusy
import com.example.myapplication.agent.runtime.ipc.RuntimeLinkPhase
import com.example.myapplication.agent.terminal.PtyTerminal
import com.example.myapplication.agent.terminal.LocalTerminalInput
import com.example.myapplication.agent.terminal.LocalTerminalEnd
import com.example.myapplication.agent.terminal.runLocalTerminal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ReceiveChannel
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Constructed only by the local settings surface, never registered with a remote dispatcher. */
internal class AndroidOwnerOperations(context: Context, private val pageScope: CoroutineScope) : OwnerOperations {
    private val app = context.applicationContext ?: context
    private val extensions by lazy { AndroidExtensions.from(app) }
    private val runtime by lazy { RuntimeDependencies.from(app) }
    override val modelReports by lazy {
        val stateFlow = runtime.nativeRuntimeOwner()?.state
            ?: runtime.detachedWorkerClientOrNull()?.state
        stateFlow?.map { snapshot ->
            snapshot.activeSession.conversationBlocks.filterIsInstance<ConversationBlock.Text>()
                .lastOrNull { it.id.startsWith(OWNER_REVIEW_PREFIX) }
                ?.let { listOf(OwnerModelReport("", it.content)) }.orEmpty()
        }?.stateIn(pageScope, SharingStarted.WhileSubscribed(), emptyList())
            ?: MutableStateFlow<List<OwnerModelReport>>(emptyList())
    }

    override suspend fun hasTrustedArchive(kind: ExtensionKind): Boolean = withContext(Dispatchers.IO) {
        extensions.hasTrustedArchive(kind)
    }

    override suspend fun importArchive(action: OwnerAction.Import): OwnerOutcome = withContext(Dispatchers.IO) {
        // A transient permission from ACTION_OPEN_DOCUMENT, used once; no persisted URI permission.
        val uri = Uri.parse(action.source)
        if (uri.scheme != "content" || !extensions.hasTrustedArchive(action.kind)) return@withContext OwnerOutcome.Refused
        val selected = app.contentResolver.openInputStream(uri) ?: return@withContext OwnerOutcome.Failure
        outcome(selected.use { extensions.importArchive(action.kind, it) })
    }

    override suspend fun trustedRelease(kind: ExtensionKind): TrustedExtensionRelease? = withContext(Dispatchers.IO) {
        extensions.trustedRelease(kind)
    }

    override suspend fun downloadArchive(action: OwnerAction.Download): OwnerOutcome =
        outcome(extensions.download(action.release))

    private fun outcome(result: InstallResult): OwnerOutcome = when (result) {
        InstallResult.INSTALLED -> OwnerOutcome.Installed
        InstallResult.COMMIT_UNCERTAIN -> OwnerOutcome.InstallCommitUncertain
        InstallResult.UNAVAILABLE -> OwnerOutcome.Unavailable
        InstallResult.INVALID -> OwnerOutcome.UntrustedArchive
        InstallResult.DOWNGRADE -> OwnerOutcome.Downgrade
        InstallResult.IO_ERROR -> OwnerOutcome.Failure
    }

    override suspend fun localTerminalAvailable(): Boolean = withContext(Dispatchers.IO) {
        PtyTerminal.isAvailable()
    }

    override suspend fun openLocalTerminal(permit: OwnerActionPermit, input: ReceiveChannel<LocalTerminalInput>,
        output: (ByteArray) -> Unit): LocalTerminalEnd {
        if (permit.take() != OwnerAction.InteractiveTerminal) return LocalTerminalEnd.Unavailable
        return PtyTerminal.withConfirmedTerminal(app, confirmedByUser = true, rows = 16, cols = 34) { terminal ->
            runLocalTerminal(input, read = { terminal.readFrame(1_024, 100) },
                write = { terminal.writeFrame(it) }, output = output,
                elapsedClockMs = android.os.SystemClock::elapsedRealtime)
        } ?: LocalTerminalEnd.Unavailable
    }

    override suspend fun terminalDiagnostic(): OwnerOutcome = withContext(Dispatchers.IO) {
        if (!PtyTerminal.isAvailable()) return@withContext OwnerOutcome.Unavailable
        // No text input, commands from the model, external executable, or privileged channel.
        // Only this fixed printf/exit pair ever crosses the local PTY; transcript stays private.
        withTimeoutOrNull(3_000L) {
            PtyTerminal.withConfirmedTerminal(app, confirmedByUser = true, rows = 20, cols = 48) { lease ->
                if (!lease.resize(22, 48)) return@withConfirmedTerminal OwnerOutcome.TerminalFailed
                val line = "printf '\\nKRONO_PTY_OK\\n'; exit\n".toByteArray(Charsets.UTF_8)
                if (lease.writeFrame(line) != line.size) return@withConfirmedTerminal OwnerOutcome.TerminalFailed
                val output = StringBuilder()
                while (output.length < 8_192) {
                    val next = lease.readFrame(maxBytes = 512, waitMs = 100) ?: break
                    output.append(next.toString(Charsets.UTF_8))
                    if (Marker.containsMatchIn(output)) return@withConfirmedTerminal OwnerOutcome.TerminalPassed
                }
                OwnerOutcome.TerminalFailed
            }
        } ?: OwnerOutcome.TerminalFailed
    }

    override suspend fun modelChoices(): OwnerModelChoices = withContext(Dispatchers.IO) {
        val state = runtime.nativeRuntimeOwner()?.state?.value
            ?: runtime.detachedWorkerClientOrNull()?.let { client ->
                if (!client.acceptsCalls) {
                    client.refreshSnapshotOnly()
                    val phase = withTimeoutOrNull(900L) {
                        client.linkPhase.first {
                            it == RuntimeLinkPhase.READY || it == RuntimeLinkPhase.REVOKED
                        }
                    }
                    if (phase != RuntimeLinkPhase.READY || !client.acceptsCalls) {
                        return@withContext OwnerModelChoices(null, "", emptyList())
                    }
                }
                client.state.value
            }
            ?: return@withContext OwnerModelChoices(null, "", emptyList())
        val session = state.activeSession
        val preferences = runtime.preferences
        val book = preferences.providerProfiles()
        val active = book.active()
        pinnedOwnerReviewChoices(session.id, session.title, book.profiles.mapNotNull(::eligible),
            active?.id, active?.let { currentReviewRoute(preferences, it) },
            preferences.modelCallBudget, preferences.requestRetries)
    }

    override suspend fun startConfirmedModelTask(permit: ConfirmedOwnerModelTask): OwnerOutcome = withContext(Dispatchers.IO) {
        val action = permit.take() ?: return@withContext OwnerOutcome.Refused
        if (action.prompt.isBlank() || action.prompt.length > OwnerActionRunner.MODEL_PROMPT_MAX) {
            return@withContext OwnerOutcome.Refused
        }
        val owner = runtime.nativeRuntimeOwner()
        if (owner != null) {
            val choices = modelChoices()
            if (!choices.accepts(action)) return@withContext OwnerOutcome.Refused
            val profiles = (listOf(action.first, action.second) + listOfNotNull(action.synthesizer)).distinctBy { it.id }
            val routes = profiles.associate { it.id to (it.route ?: return@withContext OwnerOutcome.Refused) }
            val review = LocalModelReview(routes, listOf(action.first.id, action.second.id), action.synthesizer?.id,
                profiles.associate { it.id to it.label }, action.rounds, action.maxCalls, action.retries,
                chinese = app.resources.configuration.locales[0].language == "zh")
            val optIn = TaskModelOptIn(routes.keys, loopback = false, localReview = review, requireWorkspace = true)
            return@withContext if (owner.startTaskWithModels(action.session, action.prompt, optIn)) OwnerOutcome.ModelAccepted
            else OwnerOutcome.Busy
        }
        val client = runtime.detachedWorkerClientOrNull() ?: return@withContext OwnerOutcome.Unavailable
        val choices = modelChoices()
        if (!choices.accepts(action)) return@withContext OwnerOutcome.Refused
        val accepted = try {
            client.startModelReview(
                sessionId = action.session,
                prompt = action.prompt,
                firstProfileId = action.first.id,
                secondProfileId = action.second.id,
                synthesizerProfileId = action.synthesizer?.id,
                rounds = action.rounds,
                maxCalls = action.maxCalls,
                retries = action.retries,
                chinese = app.resources.configuration.locales[0].language == "zh",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeNotSent) {
            return@withContext OwnerOutcome.Unavailable
        } catch (_: RuntimeAccessRevoked) {
            return@withContext OwnerOutcome.Unavailable
        } catch (_: RuntimeQueueBusy) {
            return@withContext OwnerOutcome.Busy
        }
        if (accepted) OwnerOutcome.ModelAccepted else OwnerOutcome.Busy
    }

    /**
     * Switching/editing main settings must not turn a previously approved synthesis into a
     * different route. Read only the stored active profile; never invent a substitute.
     */
    private fun currentReviewRoute(preferences: AgentPreferences, active: ProviderProfile): ReviewRoute? =
        runCatching {
            val key = preferences.apiKey.trim()
            require(key.isNotEmpty() && key in profileKeys(active))
            val model = preferences.modelName
            val protocol = ModelConfigCodec.decode(preferences.modelConfigsJson).findById(model)?.protocol
                ?: ApiProtocol.OPENAI_CHAT
            ProfileModelTransport.reviewRoute(BrokerProfile(active.id, model, preferences.baseUrl, listOf(key),
                protocol.name.lowercase(Locale.ROOT)))
        }.getOrNull()

    private fun profileKeys(profile: ProviderProfile): List<String> =
        (listOf(profile.apiKey) + profile.apiKeys).map(String::trim).filter(String::isNotBlank).distinct()

    private fun eligible(profile: ProviderProfile): OwnerProfile? = runCatching {
        val base = URI(profile.baseUrl.trim())
        val host = checkNotNull(base.host)
        val candidate = BrokerProfile(profile.id, profile.modelName, profile.baseUrl,
            profileKeys(profile),
            profile.apiProtocol.trim().lowercase(Locale.ROOT))
        val route = ProfileModelTransport.reviewRoute(candidate)
        OwnerProfile(profile.id, profile.name.ifBlank { profile.id },
            if (base.port == -1) host else "$host:${base.port}", profile.modelName, route)
    }.getOrNull()

    companion object {
        private val Marker = Regex("(?:^|[\\r\\n])KRONO_PTY_OK(?:[\\r\\n]|$)")
    }
}
