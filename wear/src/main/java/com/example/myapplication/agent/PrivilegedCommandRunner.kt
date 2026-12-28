package com.example.myapplication.agent

import com.example.myapplication.agent.privilege.PrivilegeManager
import com.example.myapplication.agent.privilege.PrivilegeBackend
import com.example.myapplication.agent.privilege.PrivilegedShell
import com.example.myapplication.agent.privilege.ROOT_FINAL_AUDIT_FAILURE_MESSAGE
import com.example.myapplication.agent.privilege.ShellResult
import com.example.myapplication.agent.privilege.parseRootAuditFailureExitCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** 一次特权命令的完整回执：除了退出码与输出，还报出真实后端（ROOT / SHIZUKU / DIRECT）。 */
data class ShellRun(
    val command: String,
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val backend: String,
    val timedOut: Boolean = false,
    val auditFailed: Boolean = false,
    val originalExitCode: Int? = null,
) {
    val isSuccess: Boolean get() = exitCode == 0 && !auditFailed
}

/**
 * 工具层可替换的特权执行入口：单测注入假实现，真机接 [PrivilegeManager]。
 * 真正的权限判定与三种后端选择全部留在特权层，这里只做超时与结果收敛。
 */
fun interface PrivilegedCommandRunner {
    suspend fun run(command: String, timeoutMs: Long): ShellRun

    /** Explicit root-only route. Implementations must fail closed instead of delegating to [run]. */
    suspend fun runRoot(command: String, timeoutMs: Long): ShellRun = ShellRun(
        command = command,
        exitCode = -1,
        stdout = "",
        stderr = ToolAccessPolicy.rootAccessRejection(rootAvailable = false)?.message.orEmpty(),
        backend = "UNAVAILABLE"
    )
}

/**
 * [PrivilegeShellRunner] 的兜底宽限：后端的阻塞读（`readLine`、`future.get`、binder）不响应协程取消，
 * 真时限必须由后端自己执行；这里的 `timeoutMs + 1s` 只防"后端彻底卡死不返回"，不是命令的时限本身。
 */
private const val TIMEOUT_GRACE_MS = 1_000L

/**
 * 把一次特权命令的时限原样交给 [shell]，并收敛结果。
 *
 * [timeoutMs] 必须由调用方给定并一路下沉到真正 exec 的地方；这里只补一层兜底超时，
 * 不再像旧实现那样"用 timeoutMs 包一个不可取消的阻塞调用"——那样只能等到块返回才抛。
 */
internal suspend fun runPrivilegedCommand(
    shell: PrivilegedShell,
    command: String,
    timeoutMs: Long
): ShellResult = try {
    withTimeoutOrNull(timeoutMs + TIMEOUT_GRACE_MS) { shell.run(command, timeoutMs) }
        ?: ShellResult.failure("timeout after " + timeoutMs + "ms")
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (t: Throwable) {
    ShellResult.failure(t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
}

/**
 * [PrivilegeManager] 适配器：执行前重新探测后端（ROOT > SHIZUKU > DIRECT），
 * 超时按工具层给的 [PrivilegedCommandRunner.run] 时限硬切，绝不把异常抛给模型。
 */
class PrivilegeShellRunner(private val privilege: PrivilegeManager) : PrivilegedCommandRunner {
    internal val rootAvailable: Boolean get() = privilege.status.value.rootAvailable

    @Volatile
    private var started = false

    override suspend fun run(command: String, timeoutMs: Long): ShellRun {
        ensureStarted()
        val status = try {
            privilege.refresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            privilege.status.value
        }
        val shell = privilege.shellFor(status.activeBackend)
        val result = runPrivilegedCommand(shell, command, timeoutMs)
        return result.toShellRun(command, status.activeBackend)
    }

    override suspend fun runRoot(command: String, timeoutMs: Long): ShellRun {
        ensureStarted()
        val status = try {
            privilege.refresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            privilege.status.value
        }
        val rejection = ToolAccessPolicy.rootAccessRejection(status.rootAvailable)
        if (rejection != null) {
            return ShellRun(
                command = command,
                exitCode = -1,
                stdout = "",
                stderr = rejection.message,
                backend = "UNAVAILABLE"
            )
        }

        val result = runPrivilegedCommand(privilege.shellFor(PrivilegeBackend.ROOT), command, timeoutMs)
        return result.toShellRun(command, PrivilegeBackend.ROOT)
    }

    private fun ShellResult.toShellRun(command: String, backend: PrivilegeBackend): ShellRun {
        val auditFailed = backend == PrivilegeBackend.ROOT &&
            stderr.contains(ROOT_FINAL_AUDIT_FAILURE_MESSAGE)
        val originalExitCode = if (auditFailed) {
            parseRootAuditFailureExitCode(stderr) ?: exitCode.takeIf { it != -1 }
        } else {
            null
        }
        return ShellRun(
            command = command,
            exitCode = if (auditFailed) -1 else exitCode,
            stdout = stdout,
            stderr = stderr,
            backend = backend.name,
            timedOut = stderr.startsWith("timeout after "),
            auditFailed = auditFailed,
            originalExitCode = originalExitCode,
        )
    }

    private fun ensureStarted() {
        if (started) return
        started = true
        // 只注册一次 Shizuku 监听并触发首次探测；之后每次执行前再同步确认一次后端
        privilege.start()
    }
}
