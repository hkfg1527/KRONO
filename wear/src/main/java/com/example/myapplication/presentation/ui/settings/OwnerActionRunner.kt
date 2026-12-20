package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.ExtensionKind
import com.example.myapplication.agent.broker.ReviewRoute
import com.example.myapplication.agent.terminal.LocalTerminalInput
import com.example.myapplication.agent.terminal.LocalTerminalEnd
import kotlinx.coroutines.channels.ReceiveChannel
import com.example.myapplication.agent.extensions.TrustedExtensionRelease
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.StateFlow

/** Narrow, local settings commands. Not decoded from a URL, model response, Binder or LAN. */
internal sealed interface OwnerAction {
    data class Import(val kind: ExtensionKind, val source: String) : OwnerAction
    data class Download(val release: TrustedExtensionRelease) : OwnerAction
    data object TerminalDiagnostic : OwnerAction
    data object InteractiveTerminal : OwnerAction
    data class Models(val session: String, val prompt: String, val first: OwnerProfile, val second: OwnerProfile,
        val rounds: Int = 1, val synthesizer: OwnerProfile? = null, val maxCalls: Int = 8, val retries: Int = 3,
    ) : OwnerAction
}

internal data class OwnerProfile(val id: String, val label: String, val host: String, val model: String,
    val route: ReviewRoute? = null)
internal data class OwnerModelChoices(val session: String?, val title: String, val available: List<OwnerProfile>,
    val main: OwnerProfile? = null, val callBudget: Int = 8, val retries: Int = 3,
) {
    fun maximum(rounds: Int, synthesize: Boolean): Int {
        val calls = rounds * 2 + if (synthesize) 1 else 0
        return minOf(callBudget, calls * (retries + 1))
    }

    fun accepts(action: OwnerAction.Models): Boolean =
        action.session == session && action.first != action.second && action.first.id != action.second.id &&
            action.first in available && action.second in available &&
            (action.synthesizer == null || action.synthesizer == main) &&
            action.rounds in 1..3 && action.retries == retries &&
            callBudget >= action.rounds * 2 + (if (action.synthesizer == null) 0 else 1) &&
            action.maxCalls == maximum(action.rounds, action.synthesizer != null)
}
/** One current-owner snapshot; a persisted active ID alone is not the live primary route. */
internal fun pinnedOwnerReviewChoices(
    session: String, title: String, profiles: List<OwnerProfile>, activeProfileId: String?,
    activeRoute: ReviewRoute?, callBudget: Int, retries: Int
): OwnerModelChoices {
    val eligible = profiles.filter { it.route != null }.toList()
    val main = activeRoute?.let { route ->
        eligible.singleOrNull { it.id == activeProfileId && it.route == route }
    }
    return OwnerModelChoices(session, title, eligible, main, callBudget, retries)
}

internal data class OwnerModelReport(val supplier: String, val text: String)

internal enum class OwnerOutcome {
    Refused, Unavailable, Installed, InstallCommitUncertain, UntrustedArchive, Downgrade, Failure, TerminalPassed, TerminalFailed, ModelAccepted, Busy,
}

/** An affirmative touch captures a specific immutable payload; it cannot be approved again. */
internal class OwnerActionPermit private constructor(action: OwnerAction) {
    private val action = AtomicReference<OwnerAction?>(action)
    internal fun take(): OwnerAction? = action.getAndSet(null)

    internal fun takeModels(): OwnerAction.Models? {
        val next = action.get() as? OwnerAction.Models ?: return null
        return next.takeIf { action.compareAndSet(it, null) }
    }

    companion object {
        fun confirm(action: OwnerAction) = OwnerActionPermit(action)
    }
}

/** A review effect can only be reached with a claimed local confirmation, and consumes it once. */
internal class ConfirmedOwnerModelTask private constructor(val action: OwnerAction.Models) {
    private val pending = AtomicReference<OwnerAction.Models?>(action)
    internal fun take(): OwnerAction.Models? = pending.getAndSet(null)

    companion object {
        fun claim(permit: OwnerActionPermit?): ConfirmedOwnerModelTask? =
            permit?.takeModels()?.let(::ConfirmedOwnerModelTask)
    }
}

internal interface OwnerOperations {
    val modelReports: StateFlow<List<OwnerModelReport>>
    suspend fun hasTrustedArchive(kind: ExtensionKind): Boolean
    suspend fun importArchive(action: OwnerAction.Import): OwnerOutcome
    suspend fun trustedRelease(kind: ExtensionKind): TrustedExtensionRelease? = null
    suspend fun downloadArchive(action: OwnerAction.Download): OwnerOutcome = OwnerOutcome.Unavailable
    suspend fun localTerminalAvailable(): Boolean = false
    suspend fun openLocalTerminal(permit: OwnerActionPermit, input: ReceiveChannel<LocalTerminalInput>,
        output: (ByteArray) -> Unit): LocalTerminalEnd = LocalTerminalEnd.Unavailable
    suspend fun terminalDiagnostic(): OwnerOutcome
    suspend fun modelChoices(): OwnerModelChoices
    /** Compatibility for existing non-production ports; Android refuses this unconfirmed overload. */
    suspend fun startModelTask(action: OwnerAction.Models): OwnerOutcome = OwnerOutcome.Refused
    suspend fun startConfirmedModelTask(permit: ConfirmedOwnerModelTask): OwnerOutcome =
        permit.take()?.let { startModelTask(it) } ?: OwnerOutcome.Refused
}

internal class OwnerActionRunner(private val operations: OwnerOperations) {
    suspend fun run(permit: OwnerActionPermit?): OwnerOutcome {
        ConfirmedOwnerModelTask.claim(permit)?.let { grant ->
            val action = grant.action
            if (action.first.id == action.second.id || action.prompt.isBlank() ||
                action.prompt.length > MODEL_PROMPT_MAX) return OwnerOutcome.Refused
            if (!operations.modelChoices().accepts(action)) return OwnerOutcome.Refused
            return operations.startConfirmedModelTask(grant)
        }
        return when (val action = permit?.take() ?: return OwnerOutcome.Refused) {
            is OwnerAction.Import -> when {
                !isPickerContentUri(action.source) -> OwnerOutcome.Refused
                !operations.hasTrustedArchive(action.kind) -> OwnerOutcome.Unavailable
                else -> operations.importArchive(action)
            }
            is OwnerAction.Download -> if (operations.trustedRelease(action.release.kind) == action.release)
                operations.downloadArchive(action) else OwnerOutcome.Unavailable
            OwnerAction.TerminalDiagnostic -> operations.terminalDiagnostic()
            OwnerAction.InteractiveTerminal -> OwnerOutcome.Refused // only the foreground terminal panel owns this permit
            is OwnerAction.Models -> OwnerOutcome.Refused
        }
    }

    companion object {
        const val MODEL_PROMPT_MAX = 2_000

        private fun isPickerContentUri(source: String): Boolean {
            if (source.length > 4_096) return false
            val value = runCatching { URI(source) }.getOrNull() ?: return false
            return value.scheme == "content" && !value.authority.isNullOrBlank() &&
                value.userInfo == null && value.fragment == null
        }
    }
}
