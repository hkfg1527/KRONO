package com.example.myapplication.agent.privilege

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import com.example.myapplication.agent.AuditLogStore
import com.example.myapplication.agent.AuditOperation
import com.example.myapplication.agent.AuditOutcome
import com.example.myapplication.agent.AuditRecord
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.RootChannel
import com.example.myapplication.agent.ShellDanger
import com.example.myapplication.agent.ShellPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File

internal const val ROOT_FINAL_AUDIT_FAILURE_MESSAGE = "Root 命令已结束，但最终审计回执写入失败"
private const val ROOT_ORIGINAL_EXIT_CODE_PREFIX = "original_exit_code="
private val ROOT_FINAL_AUDIT_FAILURE_PATTERN = Regex(
    Regex.escape(ROOT_FINAL_AUDIT_FAILURE_MESSAGE) + """\s+\(original_exit_code=(-?\d+)\)"""
)

internal fun parseRootAuditFailureExitCode(stderr: String): Int? =
    ROOT_FINAL_AUDIT_FAILURE_PATTERN.findAll(stderr).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()

/**
 * 特权执行门面：探测三种后端、按 ROOT > SHIZUKU > DIRECT 选定、转发命令、代办 Shizuku 授权。
 * 所有系统调用都收敛成状态，不让异常冒到 UI。
 */
class PrivilegeManager(
    private val context: Context,
    /** 外部传入的 scope；不传就自建一个，[release] 时只 cancel 自建的那个。 */
    externalScope: CoroutineScope? = null,
    private val directShell: PrivilegedShell = DirectShell(),
    private val rootShell: RootShell = RootShell(),
    private val shizukuShell: ShizukuShell = ShizukuShell(context),
    private val rootChannelProvider: () -> RootChannel = { AgentPreferences(context).rootChannel },
    private val auditLogStore: AuditLogStore = AuditLogStore(File(context.filesDir, "audit.jsonl")),
) {
    private val ownsScope: Boolean = externalScope == null
    private val scope: CoroutineScope = externalScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rootPolicyMutex = Mutex()

    private val _status = MutableStateFlow(PrivilegeStatus())
    val status: StateFlow<PrivilegeStatus> = _status.asStateFlow()

    /** Cached ROOT handles remain revocable when the user turns the Root channel off. */
    private val guardedRootShell = object : PrivilegedShell {
        override suspend fun run(command: String, timeoutMs: Long): ShellResult =
            if (isRootChannelEnabled()) {
                executeAuditedRootCommand(command, timeoutMs)
            } else {
                ShellResult.failure("Root 通道已关闭")
            }
    }

    @Volatile
    private var pendingRequestCode: Int = NO_REQUEST_CODE

    @Volatile
    private var listenersRegistered: Boolean = false

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { code, _ ->
        if (code == pendingRequestCode) {
            pendingRequestCode = NO_REQUEST_CODE
            refreshAsync()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { refreshAsync() }

    private val binderDeadListener = Shizuku.OnBinderDeadListener { refreshAsync() }

    /** 启动时探测一次，并把 Shizuku binder 的到达/死亡接到状态刷新上。 */
    fun start() {
        registerShizukuListeners()
        refreshAsync()
    }

    fun refreshAsync() {
        scope.launch { refresh() }
    }

    /** 重新探测三种后端；root 探测自带 2 秒超时，Shizuku 未安装时直接跳过。 */
    suspend fun refresh(): PrivilegeStatus {
        val rootAvailable = probeRootAvailability()
        val installed = isShizukuInstalled()
        val ready = installed && shizukuShell.isReady()
        val next = PrivilegeSelection
            .status(rootAvailable, installed, ready)
            .copy(lastProbeOutput = _status.value.lastProbeOutput)
        _status.value = next
        return next
    }

    /** 用当前后端跑一次 id，返回输出；失败时返回原因文本，不抛。 */
    suspend fun probe(): String {
        val backend = _status.value.activeBackend
        val result = try {
            shellFor(backend).run(PROBE_COMMAND)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            ShellResult.failure(t.describe())
        }
        val output = result.stdout.ifBlank { result.stderr }.ifBlank { "exit=${result.exitCode}" }
        _status.update { it.copy(lastProbeOutput = output) }
        return output
    }

    fun shellFor(backend: PrivilegeBackend): PrivilegedShell = when (backend) {
        PrivilegeBackend.ROOT -> guardedRootShell
        PrivilegeBackend.SHIZUKU -> shizukuShell
        PrivilegeBackend.DIRECT -> directShell
    }

    fun activeShell(): PrivilegedShell = shellFor(_status.value.activeBackend)

    /**
     * Shizuku 授权时序：注册 OnRequestPermissionResultListener → requestPermission(code) →
     * 回调命中 requestCode → 重新探测并刷新状态。调用落在 activity 主线程上，
     * Shizuku 弹窗与监听回调都按主线程交付。
     */
    fun requestShizukuPermission(activity: Activity, requestCode: Int) {
        activity.runOnUiThread {
            try {
                registerShizukuListeners()
                pendingRequestCode = requestCode
                when {
                    !Shizuku.pingBinder() -> refreshAsync()
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> refreshAsync()
                    else -> Shizuku.requestPermission(requestCode)
                }
            } catch (t: Throwable) {
                pendingRequestCode = NO_REQUEST_CODE
                refreshAsync()
            }
        }
    }

    /**
     * 解绑全部监听并**回收后端会话**。
     *
     * 以前只解 Shizuku 的监听：`RootShell` 里那个常驻 `su` 进程与它的读线程
     * 一次都不会关（`RootShell.close()` 全仓没有调用点），自建的 `scope` 也从不 cancel ——
     * `SettingsScreen` / `ConsoleBridge` / `AgentDispatcher` 每次 new 一个 Manager
     * 就留下一个常驻 su 进程 + 一条线程，反复进出设置页会累积授权弹窗。
     */
    fun release() {
        try {
            if (listenersRegistered) {
                Shizuku.removeRequestPermissionResultListener(permissionListener)
                Shizuku.removeBinderReceivedListener(binderReceivedListener)
                Shizuku.removeBinderDeadListener(binderDeadListener)
            }
        } catch (_: Throwable) {
        } finally {
            listenersRegistered = false
        }
        runCatching { shizukuShell.release() }
        runCatching { rootShell.close() }
        // 只 cancel 自己建的那个 scope：调用方传进来的归调用方管
        if (ownsScope) runCatching { scope.cancel() }
    }

    private fun registerShizukuListeners() {
        if (listenersRegistered) return
        try {
            Shizuku.addRequestPermissionResultListener(permissionListener)
            Shizuku.addBinderReceivedListener(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            listenersRegistered = true
        } catch (_: Throwable) {
        }
    }

    private fun isShizukuInstalled(): Boolean = try {
        context.packageManager.getPackageInfo(PrivilegeSelection.SHIZUKU_PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: Throwable) {
        false
    }

    private fun isRootChannelEnabled(): Boolean = try {
        rootChannelProvider() != RootChannel.OFF
    } catch (_: Throwable) {
        false
    }

    private fun rootChannelRejection(risk: ShellDanger): String? {
        val rootChannel = runCatching { rootChannelProvider() }.getOrNull()
        return when {
            rootChannel == null -> "Root 通道状态不可用，已拒绝执行"
            rootChannel == RootChannel.OFF -> "Root 通道已关闭"
            rootChannel == RootChannel.STRICT && risk != ShellDanger.SAFE ->
                "Root 严格通道仅允许只读命令"
            else -> null
        }
    }

    private suspend fun executeAuditedRootCommand(command: String, timeoutMs: Long): ShellResult =
        withContext(Dispatchers.IO) {
            val risk = ShellPolicy.dangerOf(command)
            rootPolicyMutex.withLock {
                val started = auditLogStore.append(
                    AuditRecord(
                        operation = AuditOperation.SHELL_COMMAND,
                        backend = PrivilegeBackend.ROOT,
                        risk = risk,
                        outcome = AuditOutcome.STARTED,
                    )
                )
                if (started.isFailure) {
                    return@withLock ShellResult.failure("Root 执行已拒绝：审计账本不可写")
                }
                // Re-read the live channel state right before execution so a concurrent
                // MAXIMUM -> STRICT (or OFF) tightening during audit I/O cannot slip through.
                val rejection = rootChannelRejection(risk)
                if (rejection != null) {
                    auditLogStore.append(
                        AuditRecord(
                            operation = AuditOperation.SHELL_COMMAND,
                            backend = PrivilegeBackend.ROOT,
                            risk = risk,
                            outcome = AuditOutcome.DENIED,
                            exitCode = -1,
                        )
                    )
                    return@withLock ShellResult.failure(rejection)
                }

                val result = recordCancellation(risk) { rootShell.run(command, timeoutMs) }
                val recorded = auditLogStore.append(
                    AuditRecord(
                        operation = AuditOperation.SHELL_COMMAND,
                        backend = PrivilegeBackend.ROOT,
                        risk = risk,
                        outcome = if (result.isSuccess) AuditOutcome.SUCCEEDED else AuditOutcome.FAILED,
                        exitCode = result.exitCode,
                    )
                )
                if (recorded.isFailure) {
                    val auditNote = "$ROOT_FINAL_AUDIT_FAILURE_MESSAGE ($ROOT_ORIGINAL_EXIT_CODE_PREFIX${result.exitCode})"
                    result.copy(
                        exitCode = -1,
                        stderr = listOf(result.stderr, auditNote)
                            .filter(String::isNotBlank)
                            .joinToString("\n"),
                    )
                } else {
                    result
                }
            }
        }

    /** Root capability probes run a fixed read-only `id` command and leave metadata-only audit records. */
    private suspend fun probeRootAvailability(): Boolean {
        if (!isRootChannelEnabled()) return false
        return withContext(Dispatchers.IO) {
            rootPolicyMutex.withLock {
                val started = auditLogStore.append(
                    AuditRecord(
                        operation = AuditOperation.SHELL_COMMAND,
                        backend = PrivilegeBackend.ROOT,
                        risk = ShellDanger.SAFE,
                        outcome = AuditOutcome.STARTED,
                    )
                )
                if (started.isFailure) return@withLock false
                if (!isRootChannelEnabled()) {
                    auditLogStore.append(
                        AuditRecord(
                            operation = AuditOperation.SHELL_COMMAND,
                            backend = PrivilegeBackend.ROOT,
                            risk = ShellDanger.SAFE,
                            outcome = AuditOutcome.DENIED,
                            exitCode = -1,
                        )
                    )
                    return@withLock false
                }

                val available = recordCancellation(ShellDanger.SAFE) {
                    rootShell.isAvailable()
                }
                val recorded = auditLogStore.append(
                    AuditRecord(
                        operation = AuditOperation.SHELL_COMMAND,
                        backend = PrivilegeBackend.ROOT,
                        risk = ShellDanger.SAFE,
                        outcome = if (available) AuditOutcome.SUCCEEDED else AuditOutcome.FAILED,
                        exitCode = if (available) 0 else -1,
                    )
                )
                available && recorded.isSuccess
            }
        }
    }

    /** Pair each STARTED record with a metadata-only terminal outcome, including cancellation. */
    private suspend fun <T> recordCancellation(
        risk: ShellDanger,
        execute: suspend () -> T
    ): T = try {
        execute()
    } catch (cancelled: CancellationException) {
        auditLogStore.append(
            AuditRecord(
                operation = AuditOperation.SHELL_COMMAND,
                backend = PrivilegeBackend.ROOT,
                risk = risk,
                outcome = AuditOutcome.FAILED,
                exitCode = -1,
            )
        ).onFailure { cancelled.addSuppressed(it) }
        throw cancelled
    }

    private companion object {
        const val NO_REQUEST_CODE = -1
        const val PROBE_COMMAND = "id"
    }
}
