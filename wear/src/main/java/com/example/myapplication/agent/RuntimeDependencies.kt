package com.example.myapplication.agent

import android.app.Application
import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.example.myapplication.agent.contract.AgentMemory
import com.example.myapplication.agent.extensions.AndroidExtensions
import com.example.myapplication.agent.extensions.DirectorySync
import com.example.myapplication.agent.runtime.runtimeNotificationsAvailable
import com.example.myapplication.agent.runtime.ipc.RuntimeLinkPhase
import com.example.myapplication.agent.runtime.ipc.RuntimeLocalHandoff
import com.example.myapplication.agent.runtime.ipc.RuntimeOwnedLocal
import com.example.myapplication.agent.runtime.ipc.RuntimeWorkerClient
import com.example.myapplication.agent.runtime.ipc.RuntimeSettingsProvider
import com.example.myapplication.agent.runtime.ipc.WorkerPreferences
import com.example.myapplication.agent.privilege.PrivilegeManager
import com.example.myapplication.agent.privilege.ShellJobManager
import com.example.myapplication.agent.remote.ConsoleService
import com.example.myapplication.agent.toolbox.WatchResourceObservation
import com.example.myapplication.agent.toolbox.WatchTools
import com.example.myapplication.agent.toolbox.withResourceObservation
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.runtime.DurableHarnessEventRecorder
import com.example.myapplication.agent.runtime.HarnessEventStore
import com.example.myapplication.agent.runtime.PersistentHarnessEventStore
import com.example.myapplication.agent.runtime.TaskCheckpointStore
import com.example.myapplication.agent.runtime.UnresolvedInvocationManifestStore
import com.example.myapplication.agent.runtime.RuntimeController
import com.example.myapplication.agent.runtime.ipc.PersistentIpcOwnerGenerationStore
import com.example.myapplication.agent.runtime.ipc.receipt.PersistentIpcReceiptJournal
import com.example.myapplication.agent.profile.ProfilePolicyStore
import com.example.myapplication.agent.profile.SharedPreferencesProfileSelectionStore
import com.example.myapplication.agent.profile.DeviceResourceSnapshot
import com.example.myapplication.agent.profile.ProfileSnapshot
import com.example.myapplication.agent.profile.ProfileWorkKind
import com.example.myapplication.agent.profile.mapAndroidThermalStatus
import com.example.myapplication.agent.profile.UserRunLimits
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.agent.workspace.TaskWorkspaceStore
import com.example.myapplication.presentation.ApprovalRememberPolicy
import java.io.File
import org.json.JSONObject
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
    internal val taskCheckpoints by lazy { TaskCheckpointStore(File(app.filesDir, "task-checkpoints.tsv")) }
    /** Bounded metadata-only bodies for multi-invocation UNKNOWN recovery pointers. */
    internal val unresolvedInvocationManifestStore by lazy {
        UnresolvedInvocationManifestStore(File(app.filesDir, "unresolved-invocation-manifests.tsv"))
    }
    /**
     * Durable, metadata-only Harness sink owned by the same process owner as checkpoints and
     * audit. Dispatcher wiring is intentionally a later A06 seam; this accessor keeps the file
     * location and lifecycle single-sourced for that handoff instead of creating per-dispatcher
     * stores.
     */
    internal val harnessEventStore: HarnessEventStore by lazy {
        PersistentHarnessEventStore(File(app.filesDir, "harness-events.log"))
    }

    /** Create an owner-scoped recorder once the caller has restored its source sequence. */
    internal fun createHarnessEventRecorder(initialSourceSequence: Long = 0L): DurableHarnessEventRecorder =
        DurableHarnessEventRecorder(harnessEventStore, initialSourceSequence)

    /**
     * Durable IPC receipt owner state is created only after the runtime worker
     * has acquired RuntimeOwnerLock. Each owner epoch gets its own bounded
     * journal, so a pending request from a dead owner can never be replayed by
     * a replacement process.
     */
    private val ipcOwnerGenerationStore by lazy {
        PersistentIpcOwnerGenerationStore(File(app.filesDir, "ipc-owner-generation"))
    }
    internal var ipcReceiptJournal: PersistentIpcReceiptJournal? = null
        private set

    internal fun openIpcReceiptJournalForOwner(): PersistentIpcReceiptJournal = synchronized(this) {
        ipcReceiptJournal ?: run {
            val generation = ipcOwnerGenerationStore.advance()
            PersistentIpcReceiptJournal(
                File(app.filesDir, "ipc-receipts-$generation"),
                generation,
            ).also { ipcReceiptJournal = it }
        }
    }

    /**
     * Releases the process-local cache after the service owner has shut down and
     * dropped the exclusive owner lock. A new Service instance in this same app process
     * must advance the durable generation instead of reusing the previous journal.
     */
    internal fun releaseIpcReceiptJournalForOwner(journal: PersistentIpcReceiptJournal) = synchronized(this) {
        if (ipcReceiptJournal === journal) ipcReceiptJournal = null
    }
    val ownerArtifacts by lazy {
        com.example.myapplication.agent.workspace.OwnerArtifactArchive(File(app.filesDir, "owner-artifacts"))
    }
    val auditLogStore by lazy { AuditLogStore(File(app.filesDir, "audit.jsonl")) }

    /**
     * One shared manual profile selector for both UI and runtime owners. The selector only
     * stores the user's choice; each task must capture its own immutable snapshot before work.
     */
    internal val profilePolicyStore by lazy {
        ProfilePolicyStore(
            SharedPreferencesProfileSelectionStore(
                app.getSharedPreferences(AgentPreferences.PreferencesName, Context.MODE_PRIVATE)
            )
        )
    }

    /** Capture the same normalized resource fields as WatchTools.monitor for this run. */
    internal fun profileSnapshotForRun(): ProfileSnapshot =
        profileSnapshotForRun(currentResourceMonitorResult())

    /** Adapter seam for the normalized `resource_sample` emitted by WatchTools.monitor. */
    internal fun profileSnapshotForRun(
        monitorResult: JSONObject,
        thermalStatus: Int? = runCatching {
            app.getSystemService(PowerManager::class.java)?.currentThermalStatus
        }.getOrNull(),
    ): ProfileSnapshot {
        val observation = WatchResourceObservation.fromMonitorJson(
            monitorResult.optJSONObject("resource_sample") ?: monitorResult,
        )
        val memoryBytes = when {
            observation.lowMemory == true -> 0L
            else -> observation.ramAvailableBytes?.takeIf { it > 0L } ?: UNKNOWN_MEMORY_FLOOR_BYTES
        }
        val storageBytes = observation.storageFreeBytes ?: 0L

        return profilePolicyStore.snapshotForRun(
            userLimits = UserRunLimits(
                modelAttempts = preferences.modelCallBudget,
                toolAttempts = preferences.maxAgentSteps,
                maxParallelTools = if (preferences.parallelToolCalls) ProfileSnapshot.MAX_TOOL_CONCURRENCY else 1,
            ),
            resources = DeviceResourceSnapshot(
                availableMemoryBytes = memoryBytes,
                availableStorageBytes = storageBytes,
                // Unknown charging is not evidence that background research is safe. This run
                // is foreground work, and the selected profile remains unchanged.
                charging = observation.charging == true,
                // Read Android thermal status (API 29+); unreadable or unknown ROM values
                // fall back to UNKNOWN so experimental profiles serialize conservatively.
                thermalPressure = mapAndroidThermalStatus(thermalStatus),
            ),
            workKind = ProfileWorkKind.FOREGROUND_TASK,
        )
    }

    /** Build the monitor-compatible sample without the monitor tool's 200 ms CPU interval. */
    internal fun currentResourceMonitorResult(): JSONObject {
        val memoryInfo = runCatching {
            (app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.let { manager ->
                ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
            }
        }.getOrNull()
        val deviceStatus = runCatching { WatchTools.status(app) }.getOrElse { JSONObject() }
        val storageTotalBytes = runCatching { app.filesDir.totalSpace }.getOrNull() ?: JSONObject.NULL
        val storageFreeBytes = runCatching { app.filesDir.usableSpace }.getOrNull() ?: JSONObject.NULL
        val result = JSONObject().put("status", "success")
            .put("storage_total_bytes", storageTotalBytes)
            .put("storage_free_bytes", storageFreeBytes)
            .put("battery_level_percent", deviceStatus.opt("battery_level_percent") ?: JSONObject.NULL)
            .put("battery_temperature_celsius", deviceStatus.opt("battery_temperature_celsius") ?: JSONObject.NULL)
            .put("is_charging", deviceStatus.opt("is_charging") ?: JSONObject.NULL)
            .put("system_power_save", deviceStatus.opt("system_power_save") ?: JSONObject.NULL)
        if (memoryInfo != null) {
            result.put("ram_total_bytes", memoryInfo.totalMem)
                .put("ram_available_bytes", memoryInfo.availMem)
                .put("low_memory", memoryInfo.lowMemory)
        } else {
            result.put("ram_total_bytes", JSONObject.NULL)
                .put("ram_available_bytes", JSONObject.NULL)
                .put("low_memory", JSONObject.NULL)
        }
        return result.withResourceObservation()
    }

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

    internal fun detachedWorkerClientOrNull(): RuntimeWorkerClient? =
        if (worker || !detachedWorkerAllowed()) null
        else (runtime as? RuntimeWorkerClient)?.takeIf {
            it.linkPhase.value != RuntimeLinkPhase.REVOKED
        }

    internal fun isDetachedModeActive(): Boolean = detachedRequested()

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
        if (runtimeNotificationsAvailable(app)) {
            runCatching { ConsoleService.hostTasks(app) }.onFailure {
                Log.w("KRONO", "系统未允许启动任务前台服务", it)
            }
        }
    }

    /** Re-evaluate the foreground host after a runtime setting changes while work is active. */
    internal fun reconcileTaskHost() {
        if (!worker && runtime.state.value.hasActiveTasks) hostForegroundTask()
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
        checkpointStore = taskCheckpoints,
        unresolvedInvocationManifestStore = unresolvedInvocationManifestStore,
        unconfirmedToolMessage = app.getString(com.example.myapplication.R.string.ui_receipt_check),
        toolInvocationJournal = auditLogStore,
        profileSnapshotProvider = { profileSnapshotForRun() },
    )

    companion object {
        // Same conservative unknown-sample floor used by the existing ResourceGovernor host gate.
        private const val UNKNOWN_MEMORY_FLOOR_BYTES = 32L * 1024L * 1024L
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
