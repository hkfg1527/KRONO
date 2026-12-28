package com.example.myapplication.agent.privilege

import com.example.myapplication.agent.ShellPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.random.Random

/**
 * su 后端：整个进程生命周期只申请一次授权，之后所有命令都走同一个常驻会话。
 *
 * 为什么不是 `su -c` 每命令一次：会弹提示的 Magisk 上那意味着每调用一次 root 工具就打扰用户一次，
 * 且每条命令多付几十到两百毫秒的进程启动。常驻会话把授权收敛成一次。
 *
 * 兜底：命令超时或流异常时杀掉会话并下次重新申请——否则后续命令会读到错位的输出。
 * 会话的 stdin 随本进程关闭而 EOF，su 子进程会自行退出，不需要显式回收。
 */
class RootShell(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val availableTimeoutMs: Long = AVAILABILITY_TIMEOUT_MS,
    private val opener: () -> Process = { ProcessBuilder("su").start() }
) : PrivilegedShell, AutoCloseable {

    private val lock = ReentrantLock()
    private val live = AtomicReference<Live?>(null)
    // An opener can be stuck in the OS. Never accumulate one blocked launch per retry.
    private val opening = AtomicBoolean(false)

    private class Live(val process: Process, val session: RootSession, val writer: BufferedWriter) {
        fun close() {
            ProcessExec.destroyQuietly(process)
            runCatching { writer.close() }
        }
    }

    override suspend fun run(command: String, timeoutMs: Long): ShellResult {
        if (timeoutMs <= 0) return timedOut(timeoutMs)
        val start = System.nanoTime()
        val budget = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun remaining() = budget - (System.nanoTime() - start)
        return runInterruptible(Dispatchers.IO) {
            val queuedBudget = remaining()
            // A queued timeout/cancellation never owns the stream and cannot close it.
            if (queuedBudget <= 0L || !lock.tryLock(queuedBudget, TimeUnit.NANOSECONDS)) {
                return@runInterruptible timedOut(timeoutMs)
            }
            try {
                if (remaining() <= 0L) timedOut(timeoutMs) else execute(command, timeoutMs, ::remaining)
            } finally {
                lock.unlock()
            }
        }
    }

    /**
     * 一参便捷形态：用构造期时限（探活与既有调用点）。
     * 工具层必须走两参重载，才能把模型/设置给的时限真的递到 [execute]。
     */
    override suspend fun run(command: String): ShellResult = run(command, timeoutMs)

    /** 探活失败返回 false，取消则直接退出，不再排队占用会话。 */
    suspend fun isAvailable(): Boolean = try {
        val result = run(ID_COMMAND, availableTimeoutMs)
        result.isSuccess && RootUidPattern.containsMatchIn(result.stdout)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (t: Throwable) {
        false
    }

    override fun close() {
        lock.withLock { live.getAndSet(null)?.close() }
    }

    /**
     * 每条命令一个**一次性**线程，不再共用单线程池。
     *
     * 旧实现用 `newSingleThreadExecutor` 常驻：命令超时后 `future.cancel(true)` 打断不了阻塞在
     * `readLine()` 上的任务（管道读不响应 interrupt），这个线程就永久卡住单线程池 ——
     * 之后每条命令都排在死任务后面、逐个超时，`isAvailable()` 恒 false，root 静默降级到 DIRECT。
     * 一次性线程 + 超时即杀进程（管道随之关闭、阻塞读立即返回）才是收敛的。
     */
    private fun timedOut(timeout: Long) = ShellResult.failure("timeout after ${timeout}ms")

    private fun execute(command: String, timeout: Long, remaining: () -> Long): ShellResult {
        val session = live.get() ?: try {
            openWithin(remaining)?.also { live.set(it) } ?: return ShellResult.failure(UNAVAILABLE)
        } catch (_: TimeoutException) {
            return timedOut(timeout)
        }

        val task = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "root-shell-cmd").apply { isDaemon = true }
        }
        return try {
            if (remaining() <= 0L) return timedOut(timeout)
            val future = task.submit<ShellResult> {
                if (remaining() <= 0L) timedOut(timeout) else session.session.run(command)
            }
            val result = future.get(remaining().coerceAtLeast(0L), TimeUnit.NANOSECONDS)
            // 会话自己读到 EOF（su 被撤权 / 被杀）：进程已死，别把它留在 live 里反复复用。
            // 旧实现不清缓存 —— 之后每条命令都返回同一句 "root shell closed"，root 永久失效。
            if (result.stderr.contains(SESSION_CLOSED_MARKER)) dispose(session)
            result
        } catch (e: TimeoutException) {
            dispose(session)
            timedOut(timeout)
        } catch (interrupted: InterruptedException) {
            dispose(session)
            throw interrupted
        } catch (t: Throwable) {
            dispose(session)
            ShellResult.failure(t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
        } finally {
            task.shutdownNow()
        }
    }

    /**
     * A su launch may stall before a Process exists. Spend the same command deadline
     * waiting for it. Only the current caller can adopt a completed session; a process
     * returned after abandonment is closed by the launch worker without sending input.
     */
    private fun openWithin(remaining: () -> Long): Live? {
        if (remaining() <= 0L) throw TimeoutException()
        if (!opening.compareAndSet(false, true)) return null
        val result = CompletableFuture<Live?>()
        val worker = Thread({
            try {
                val opened = open()
                if (!result.complete(opened)) opened?.close()
            } finally {
                opening.set(false)
            }
        }, "root-shell-open").apply { isDaemon = true }
        try {
            worker.start()
        } catch (failure: Throwable) {
            opening.set(false)
            throw failure
        }
        fun abandon() {
            if (result.cancel(false)) worker.interrupt()
            else result.getNow(null)?.close()
        }
        return try {
            val opened = result.get(remaining().coerceAtLeast(0L), TimeUnit.NANOSECONDS)
            if (remaining() <= 0L) throw TimeoutException()
            opened
        } catch (expired: TimeoutException) {
            abandon()
            throw expired
        } catch (cancelled: InterruptedException) {
            abandon()
            throw cancelled
        }
    }

    private fun open(): Live? {
        var process: Process? = null
        return try {
            process = opener()
            val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            val token = "dsh" + String.format("%016x", Random.nextLong())
            val session = RootSession(
                write = { line ->
                    writer.write(line)
                    writer.flush()
                },
                readLine = { reader.readLine() },
                token = token
            )
            Live(process, session, writer)
        } catch (_: Exception) {
            process?.let(ProcessExec::destroyQuietly)
            null
        }
    }

    private fun dispose(session: Live) {
        live.compareAndSet(session, null)
        session.close()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = ShellPolicy.DEFAULT_TIMEOUT_MS
        const val AVAILABILITY_TIMEOUT_MS = 2_000L
        private const val ID_COMMAND = "id"
        private const val UNAVAILABLE = "root 不可用：未取得 su 会话"

        /** RootSession 读到 EOF 时的失败文案：见到它就说明会话已死，必须丢弃。 */
        private const val SESSION_CLOSED_MARKER = "root shell closed"

        /** id 的输出形如 uid=0(root) gid=0(root) ...，只认 uid=0 这个标记。 */
        private val RootUidPattern = Regex("uid=0\\b")
    }
}
