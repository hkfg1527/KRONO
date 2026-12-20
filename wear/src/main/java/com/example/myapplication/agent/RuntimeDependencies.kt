package com.example.myapplication.agent

import android.app.Application
import android.content.Context
import android.util.Log
import com.example.myapplication.agent.contract.AgentMemory
import com.example.myapplication.agent.extensions.AndroidExtensions
import com.example.myapplication.agent.extensions.DirectorySync
import com.example.myapplication.agent.runtime.runtimeNotificationsAvailable
import com.example.myapplication.agent.runtime.ipc.RuntimeLocalHandoff
import com.example.myapplication.agent.runtime.ipc.RuntimeOwnedLocal
import com.example.myapplication.agent.runtime.ipc.RuntimeWorkerClient
import com.example.myapplication.agent.runtime.ipc.RuntimeSettingsProvider
import com.example.myapplication.agent.runtime.ipc.WorkerPreferences
import com.example.myapplication.agent.privilege.PrivilegeManager
import com.example.myapplication.agent.privilege.ShellJobManager
import com.example.myapplication.agent.remote.ConsoleService
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.runtime.RuntimeController
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.agent.workspace.TaskWorkspaceStore
import com.example.myapplication.presentation.ApprovalRememberPolicy
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** One application owner per process. A separate daemon must use IPC for live state. */
internal class RuntimeDependencies private constructor(private val app: Context) {
    private val worker = Application.getProcessName()?.endsWith(":runtime") == true
    val preferences by lazy {
        if (worker) AgentPreferences(WorkerPreferences(app, AgentPreferences.PreferencesName))
        else AgentPreferences(app)
    }
    val memory by lazy {
        val writerLock = File(app.filesDir, "memory-writer.lock")
        if (worker) AgentMemory(app, WorkerPreferences(app, RuntimeSettingsProvider.MEMORY), writerLock)
        else AgentMemory(app, transactionFile = writerLock)
    }
    val privilege by lazy {
        PrivilegeManager(app, auditLogStore = auditLogStore, rootChannelProvider = { preferences.rootChannel })
    }
    val sessions by lazy { SessionStore(File(app.filesDir, "sessions.txt")) }
    val ownerArtifacts by lazy {
        com.example.myapplication.agent.workspace.OwnerArtifactArchive(File(app.filesDir, "owner-artifacts"))
    }
    val auditLogStore by lazy { AuditLogStore(File(app.filesDir, "audit.jsonl")) }

    private val sharedShellRunner by lazy { PrivilegeShellRunner(privilege) }

    val shellJobManager: ShellJobManager by lazy {
        ShellJobManager(
            workspaceRoot = File(app.filesDir, AgentToolRegistry.WORKSPACE_DIRECTORY),
            rootAvailable = {
                preferences.rootChannel != RootChannel.OFF && sharedShellRunner.rootAvailable
            },
            rootExecutor = { command, timeoutMs ->
                sharedShellRunner.runRoot(command, timeoutMs)
            },
        )
    }

    /** Host registry used by UI callbacks (matrix density, power mode, intent launch bridge). */
    val uiToolRegistry: AgentToolRegistry by lazy {
        AgentToolRegistry(
            context = app,
            preferences = preferences,
            shellRunner = sharedShellRunner,
            sharedShellJobManager = shellJobManager
        )
    }

    internal fun createTaskRegistry(): AgentToolRegistry =
        AgentToolRegistry(
            context = app,
            preferences = preferences,
            shellRunner = sharedShellRunner,
            sharedShellJobManager = shellJobManager,
            uiHost = uiToolRegistry
        )

    fun createTaskGateway(): AgentGateway {
        val taskRegistry = createTaskRegistry()
        val dispatcher = AgentDispatcher(
            context = app,
            toolRegistry = taskRegistry,
            preferences = preferences,
            privilege = privilege
        )
        return AgentRepository(dispatcher, preferences)
    }

    @Volatile var detachedConnected: Boolean = false
        private set

    private val extensions by lazy { AndroidExtensions.from(app) }
    private val cliVerifiedAtStartup by lazy {
        extensions.status(ExtensionKind.CLI, enabled = true) == ExtensionState.VERIFIED
    }

    private fun detachedRequested(): Boolean =
        preferences.runtimeMode == RuntimeMode.DETACHED && preferences.rootChannel != RootChannel.OFF &&
            preferences.cliExtensionEnabled

    fun detachedWorkerAllowed(): Boolean = detachedRequested() && cliVerifiedAtStartup

    @Volatile private var immediateLocalOwner: RuntimeOwnedLocal? = null

    private fun openStandard(): RuntimeOwnedLocal? = RuntimeOwnedLocal.open(app.filesDir,
        { newRuntime(hostForeground = true) }, { (it as AgentRuntime).shutdown() })

    // This accessor is local-only; DETACHED and unavailable owners still cannot
    // grant native model/terminal admission.
    internal fun nativeRuntimeOwner(): AgentRuntime? = when (val current = runtime) {
        is AgentRuntime -> current
        is RuntimeLocalHandoff -> current.ownedController as? AgentRuntime
        else -> null
    }

    val runtime: RuntimeController by lazy {
        check(!worker) { "Use the service-owned runtime in the worker process" }
        if (detachedRequested()) {
            RuntimeWorkerClient(app, ::displayPreferences,
                preferences, {
                    val model = preferences.modelName
                    val config = ModelConfigCodec.decode(preferences.modelConfigsJson).findById(model)
                    uiToolRegistry.currentModelDefinitions(ModelCapabilityResolver.resolve(model, config).supportsToolCall)
                }, memory::clearLongTermMemory,
                { memory.facts().size }, { detachedConnected = it }, ::hostForegroundTask).also { client ->
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    SettingsChangeBus.revision.first { !detachedRequested() }
                    client.revoke()
                }
            }
        } else {
            // Never silently start another writer if an old detached owner is still draining.
            immediateLocalOwner = runCatching { openStandard() }.getOrNull()
            immediateLocalOwner?.controller ?: RuntimeLocalHandoff(CoroutineScope(SupervisorJob() + Dispatchers.IO),
                open = { if (detachedRequested()) null else openStandard() })
        }
    }

    private fun displayPreferences() = AgentDisplayPreferences(
                    compactMode = preferences.compactMode,
                    autoSpeakReplies = preferences.autoSpeakReplies,
                    asrLiveTranscript = preferences.asrLiveTranscript,
                    streamEmitIntervalMs = preferences.streamEmitIntervalMs,
                    streamEmitChars = preferences.streamEmitChars,
                    ttsSpeechRate = preferences.ttsSpeechRate,
                    ttsVolume = preferences.ttsVolume,
                    ttsQueueMode = preferences.ttsQueueMode,
                    visionEnabled = preferences.visionEnabled,
                    showThoughtChain = preferences.showThoughtChain,
                    autoExpandThought = preferences.autoExpandThought,
                    foldThought = preferences.foldThought,
                    sessionRetentionDays = preferences.sessionRetentionDays,
                    ttsInterruptMode = preferences.ttsInterruptMode,
                )

    private fun hostForegroundTask() {
        if (preferences.backgroundTasksEnabled && runtimeNotificationsAvailable(app)) {
            runCatching { ConsoleService.hostTasks(app) }.onFailure {
                Log.w("KRONO", "系统未允许启动任务前台服务", it)
            }
        }
    }

    internal fun newRuntime(hostForeground: Boolean): AgentRuntime = AgentRuntime(
        sessionStore = sessions,
        gatewayFactory = ::createTaskGateway,
        maxConcurrentTasks = { preferences.maxConcurrentTasks },
        displayPreferences = ::displayPreferences,
        updatePreferences = { update -> update(preferences) },
        rememberKeyProvider = ApprovalRememberPolicy::keyOf,
        onTaskAccepted = { if (hostForeground) hostForegroundTask() },
        taskWorkspaces = TaskWorkspaceStore(app.filesDir, directorySync = DirectorySync.android),
        approvalClockMs = android.os.SystemClock::elapsedRealtime,
    )

    companion object {
        @Volatile private var instance: RuntimeDependencies? = null

        fun from(context: Context): RuntimeDependencies {
            val app = context.applicationContext ?: context
            instance?.takeIf { it.app === app }?.let { return it }
            return synchronized(this) {
                instance?.takeIf { it.app === app }
                    ?: RuntimeDependencies(app).also { instance = it }
            }
        }
    }
}
