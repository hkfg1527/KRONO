package com.example.myapplication.agent.privilege

import com.example.myapplication.agent.ShellRun
import com.example.myapplication.agent.ToolAccessPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class ShellJobState(val wire: String) {
    RUNNING("running"),
    COMPLETED("completed"),
    FAILED("failed"),
    STOPPED("stopped"),
    TIMED_OUT("timed_out");

    val isTerminal: Boolean get() = this != RUNNING
}

data class ShellJobSnapshot(
    val id: String,
    val state: ShellJobState,
    val backend: String,
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val nextStdoutOffset: Int,
    val nextStderrOffset: Int,
    val stdoutTruncated: Boolean,
    val stderrTruncated: Boolean,
    val startedAtMs: Long,
    val finishedAtMs: Long?,
    val error: String? = null
) {
    fun toPollJson(): JSONObject = JSONObject().apply {
        put("status", state.wire)
        put("job_id", id)
        put("backend", backend)
        if (exitCode != null) put("exit_code", exitCode) else put("exit_code", JSONObject.NULL)
        put("stdout", stdout)
        put("stderr", stderr)
        put("next_stdout_offset", nextStdoutOffset)
        put("next_stderr_offset", nextStderrOffset)
        put("stdout_truncated", stdoutTruncated)
        put("stderr_truncated", stderrTruncated)
        put("started_at_ms", startedAtMs)
        if (finishedAtMs != null) put("finished_at_ms", finishedAtMs)
        if (!error.isNullOrBlank()) put("message", error)
    }
}

sealed interface ShellJobStartResult {
    data class Started(val snapshot: ShellJobSnapshot) : ShellJobStartResult
    data class Rejected(val errorType: String, val message: String) : ShellJobStartResult
}

/**
 * In-memory bounded shell job lifecycle manager.
 *
 * - Job IDs live only in process memory, so app restarts automatically invalidate old IDs.
 * - Direct jobs own independent Process handles: stop/timeout destroys only the target job.
 * - Environment variables are filtered against an allowlist and stripped of secret-like names.
 * - Relative cwd is confined strictly inside [workspaceRoot] via [ToolAccessPolicy].
 */
class ShellJobManager(
    private val workspaceRoot: File,
    private val rootAvailable: () -> Boolean = { false },
    private val rootExecutor: suspend (command: String, timeoutMs: Long) -> ShellRun = { cmd, _ ->
        ShellRun(
            command = cmd,
            exitCode = -1,
            stdout = "",
            stderr = ToolAccessPolicy.rootAccessRejection(rootAvailable = false)?.message.orEmpty(),
            backend = "UNAVAILABLE"
        )
    },
    private val onStopRoot: () -> Unit = {},
    private val processStarter: (argv: List<String>, cwd: File, env: Map<String, String>) -> Process = { argv, cwd, env ->
        ProcessBuilder(argv).apply {
            directory(cwd)
            environment().clear()
            environment().putAll(env)
        }.start()
    },
    private val baseEnvProvider: () -> Map<String, String> = { System.getenv() },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val maxConcurrentJobs: Int = MAX_CONCURRENT_JOBS,
    private val maxRetainedJobs: Int = MAX_RETAINED_JOBS,
    private val maxOutputChars: Int = MAX_OUTPUT_CHARS
) {
    private val lock = Any()
    private val jobs = LinkedHashMap<String, ManagedJob>()

    private val defaultSession = openSession()
    private var rootStopping = false

    /** Opaque ownership for one conversation. Limits and the Root lease remain process-wide. */
    fun openSession(): Session = Session()

    inner class Session internal constructor() : AutoCloseable {
        internal var closed = false
            private set

        fun start(
            command: String,
            cwd: String? = null,
            timeoutMs: Long = DEFAULT_TIMEOUT_MS,
            requireRoot: Boolean = false
        ): ShellJobStartResult = startOwned(this, command, cwd, timeoutMs, requireRoot)

        suspend fun runToCompletion(
            command: String,
            cwd: String? = null,
            timeoutMs: Long = DEFAULT_TIMEOUT_MS,
            requireRoot: Boolean = false
        ): ShellJobStartResult {
            currentCoroutineContext().ensureActive()
            val started = start(command, cwd, timeoutMs, requireRoot)
            if (started !is ShellJobStartResult.Started) return started
            val id = started.snapshot.id
            val job = synchronized(lock) { jobs[id]?.takeIf { it.owner === this } }
                ?: return ShellJobStartResult.Rejected("job_not_found", "任务已回收")
            try {
                job.finished.await()
                currentCoroutineContext().ensureActive()
                return synchronized(lock) {
                    if (closed) sessionClosed() else ShellJobStartResult.Started(snapshotOf(job, 0, 0))
                }
            } catch (cancelled: CancellationException) {
                stop(id)
                throw cancelled
            }
        }

        fun poll(jobId: String, stdoutOffset: Int = 0, stderrOffset: Int = 0): ShellJobSnapshot? =
            synchronized(lock) {
                val job = jobs[jobId] ?: return null
                if (closed || job.owner !== this) null else snapshotOf(job, stdoutOffset, stderrOffset)
            }

        fun list(): JSONObject = listOwned(this)
        fun stop(jobId: String): JSONObject = stopOwned(this, jobId)

        fun stopAll() {
            val ids = synchronized(lock) {
                jobs.values.filter { it.owner === this && !it.state.isTerminal }.map { it.id }
            }
            ids.forEach { stop(it) }
        }

        override fun close() {
            synchronized(lock) {
                if (closed) return
                closed = true
            }
            stopAll()
            synchronized(lock) {
                jobs.values.removeAll { it.owner === this }
            }
        }
    }

    // Standalone callers get a private session too, never a view of other conversations.
    fun start(
        command: String,
        cwd: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        requireRoot: Boolean = false
    ) = defaultSession.start(command, cwd, timeoutMs, requireRoot)

    suspend fun runToCompletion(
        command: String,
        cwd: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        requireRoot: Boolean = false
    ) = defaultSession.runToCompletion(command, cwd, timeoutMs, requireRoot)

    fun poll(jobId: String, stdoutOffset: Int = 0, stderrOffset: Int = 0) =
        defaultSession.poll(jobId, stdoutOffset, stderrOffset)

    fun stop(jobId: String) = defaultSession.stop(jobId)
    fun list() = defaultSession.list()

    private fun sessionClosed() = ShellJobStartResult.Rejected("session_closed", "会话已关闭")

    private class ManagedJob(
        val owner: Session,
        val id: String,
        val backend: String,
        val startedAtMs: Long,
        val maxOutputChars: Int
    ) {
        val finished = CompletableDeferred<Unit>()
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        var stdoutTruncated = false
        var stderrTruncated = false
        var state = ShellJobState.RUNNING
        var exitCode: Int? = null
        var finishedAtMs: Long? = null
        var error: String? = null
        @Volatile var process: Process? = null
        @Volatile var coroutineJob: Job? = null
        @Volatile var stopRequested = false
        @Volatile var timedOut = false
        @Volatile var waiterThread: Thread? = null
    }

    private fun startOwned(
        owner: Session,
        command: String,
        cwd: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        requireRoot: Boolean = false
    ): ShellJobStartResult {
        synchronized(lock) { if (owner.closed) return sessionClosed() }
        if (requireRoot && !rootAvailable()) {
            val rejection = ToolAccessPolicy.rootAccessRejection(rootAvailable = false)
            return ShellJobStartResult.Rejected(
                rejection?.errorType ?: "root_unavailable",
                rejection?.message ?: "requireRoot=true 时只接受 Root 后端执行"
            )
        }
        val resolvedDir = resolveCwd(cwd)
            ?: return ShellJobStartResult.Rejected(
                "invalid_cwd",
                "cwd 必须位于应用私有 workspace 内且为已存在目录"
            )
        val clampedTimeout = timeoutMs.coerceIn(100L, MAX_TIMEOUT_MS)
        val safeEnv = scrubbedEnv(baseEnvProvider())

        val job = synchronized(lock) {
            if (owner.closed) return sessionClosed()
            if (requireRoot && (rootStopping || jobs.values.any { it.state == ShellJobState.RUNNING && it.backend == "ROOT" })) {
                return ShellJobStartResult.Rejected(
                    "root_job_busy",
                    "同一时间只允许运行一个 Root 后台命令（共享 su 会话不支持隔离停止）"
                )
            }
            val activeCount = jobs.values.count { it.state == ShellJobState.RUNNING }
            if (activeCount >= maxConcurrentJobs) {
                return ShellJobStartResult.Rejected(
                    "job_limit_reached",
                    "同时运行的后台命令已达上限 ($maxConcurrentJobs)"
                )
            }
            val id = UUID.randomUUID().toString()
            val managed = ManagedJob(
                owner = owner,
                id = id,
                backend = if (requireRoot) "ROOT" else "DIRECT",
                startedAtMs = clock(),
                maxOutputChars = maxOutputChars
            )
            jobs[id] = managed
            evictLocked()
            managed
        }

        if (requireRoot) {
            launchRootJob(job, command, resolvedDir, clampedTimeout)
        } else {
            launchDirectJob(job, command, resolvedDir, safeEnv, clampedTimeout)
        }
        return ShellJobStartResult.Started(snapshotOf(job, 0, 0))
    }

    private fun stopOwned(owner: Session, jobId: String): JSONObject {
        val target = synchronized(lock) { jobs[jobId]?.takeIf { it.owner === owner } }
            ?: return JSONObject().apply {
                put("status", "error")
                put("error_type", "job_not_found")
                put("message", "找不到该命令任务（可能已随应用重启失效）")
            }
        var wasRunning = false
        var proc: Process? = null
        var rootJob: Job? = null
        var isRoot = false
        synchronized(lock) {
            if (target.state == ShellJobState.RUNNING) {
                wasRunning = true
                target.stopRequested = true
                target.state = ShellJobState.STOPPED
                target.finishedAtMs = clock()
                proc = target.process
                rootJob = target.coroutineJob
                isRoot = target.backend == "ROOT"
                if (isRoot) rootStopping = true
            }
        }
        if (wasRunning) {
            proc?.let { destroyProcessTree(it) }
            target.waiterThread?.interrupt()
            rootJob?.cancel()
            if (isRoot) {
                runCatching { onStopRoot() }
                synchronized(lock) { rootStopping = false }
            }
            target.finished.complete(Unit)
        }
        return JSONObject().apply {
            put("status", if (wasRunning) "stopped" else "already_finished")
            put("job_id", jobId)
            put("state", synchronized(lock) { target.state.wire })
        }
    }

    private fun listOwned(owner: Session): JSONObject {
        val arr = JSONArray()
        synchronized(lock) {
            jobs.values.forEach { job ->
                if (job.owner !== owner || owner.closed) return@forEach
                arr.put(JSONObject().apply {
                    put("job_id", job.id)
                    put("state", job.state.wire)
                    put("backend", job.backend)
                    if (job.exitCode != null) put("exit_code", job.exitCode) else put("exit_code", JSONObject.NULL)
                    put("started_at_ms", job.startedAtMs)
                    if (job.finishedAtMs != null) put("finished_at_ms", job.finishedAtMs)
                    put("stdout_len", job.stdout.length)
                    put("stderr_len", job.stderr.length)
                })
            }
        }
        return JSONObject().apply {
            put("status", "success")
            put("jobs", arr)
            put("count", arr.length())
        }
    }

    fun resolveCwd(rawCwd: String?): File? {
        if (!workspaceRoot.exists()) workspaceRoot.mkdirs()
        if (rawCwd.isNullOrBlank()) return workspaceRoot.canonicalFile
        val check = ToolAccessPolicy.resolveWorkspacePath(workspaceRoot, rawCwd.trim())
        val dir = check.resolvedFile ?: return null
        if (!check.isAllowed || !dir.exists() || !dir.isDirectory) return null
        return dir
    }

    private fun launchDirectJob(
        job: ManagedJob,
        command: String,
        cwd: File,
        safeEnv: Map<String, String>,
        timeoutMs: Long
    ) {
        val process = try {
            processStarter(listOf("sh", "-c", command), cwd, safeEnv)
        } catch (t: Throwable) {
            synchronized(lock) {
                if (job.state.isTerminal) return
                job.state = ShellJobState.FAILED
                job.exitCode = -1
                job.error = t.message ?: t.javaClass.simpleName
                job.finishedAtMs = clock()
            }
            job.finished.complete(Unit)
            return
        }
        synchronized(lock) {
            job.process = process
            if (job.stopRequested) {
                destroyProcessTree(process)
                return
            }
        }
        val outThread = drainAsync(process.inputStream, job, isStderr = false)
        val errThread = drainAsync(process.errorStream, job, isStderr = true)
        Thread {
            val exited = try {
                process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                false
            } catch (t: Throwable) {
                synchronized(lock) {
                    if (job.state == ShellJobState.RUNNING) {
                        job.state = ShellJobState.FAILED
                        job.exitCode = -1
                        job.error = t.message ?: t.javaClass.simpleName
                        job.finishedAtMs = clock()
                    }
                }
                destroyProcessTree(process)
                job.finished.complete(Unit)
                return@Thread
            }
            if (!exited) {
                val stoppedByUser = synchronized(lock) { job.stopRequested }
                if (!stoppedByUser) {
                    synchronized(lock) {
                        job.timedOut = true
                    }
                }
                destroyProcessTree(process)
            }
            runCatching { outThread.join(DRAIN_JOIN_MS) }
            runCatching { errThread.join(DRAIN_JOIN_MS) }
            val code = if (exited) runCatching { process.exitValue() }.getOrDefault(-1) else -1
            synchronized(lock) {
                if (job.state == ShellJobState.RUNNING) {
                    job.exitCode = code
                    job.finishedAtMs = clock()
                    job.state = when {
                        job.stopRequested -> ShellJobState.STOPPED
                        job.timedOut -> {
                            job.error = "timeout after ${timeoutMs}ms"
                            ShellJobState.TIMED_OUT
                        }
                        code == 0 -> ShellJobState.COMPLETED
                        else -> ShellJobState.FAILED
                    }
                }
                job.process = null
                job.waiterThread = null
            }
            job.finished.complete(Unit)
        }.apply {
            isDaemon = true
            name = "shell-job-${job.id.take(8)}"
            job.waiterThread = this
            start()
        }
    }

    private fun launchRootJob(job: ManagedJob, command: String, cwd: File, timeoutMs: Long) {
        val cdPrefix = "cd '${cwd.absolutePath.replace("'", "'\\''")}' && "
        val fullCommand = cdPrefix + command
        val cJob = scope.launch(start = CoroutineStart.LAZY) {
            currentCoroutineContext().ensureActive()
            val run = try {
                rootExecutor(fullCommand, timeoutMs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                ShellRun(fullCommand, -1, "", t.message ?: t.javaClass.simpleName, "ROOT")
            }
            synchronized(lock) {
                if (job.state.isTerminal) return@launch
                appendCapped(job, run.stdout, isStderr = false)
                appendCapped(job, run.stderr, isStderr = true)
                if (job.state == ShellJobState.RUNNING) {
                    job.exitCode = run.exitCode
                    job.finishedAtMs = clock()
                    job.state = when {
                        job.stopRequested -> ShellJobState.STOPPED
                        run.timedOut -> {
                            job.error = "timeout after ${timeoutMs}ms"
                            ShellJobState.TIMED_OUT
                        }
                        run.backend != "ROOT" -> {
                            job.error = run.stderr.ifBlank { "root_unavailable" }
                            ShellJobState.FAILED
                        }
                        run.isSuccess -> ShellJobState.COMPLETED
                        else -> ShellJobState.FAILED
                    }
                }
            }
        }
        synchronized(lock) { job.coroutineJob = cJob }
        cJob.invokeOnCompletion {
            synchronized(lock) {
                job.coroutineJob = null
                if (!job.state.isTerminal) {
                    job.state = ShellJobState.STOPPED
                    job.finishedAtMs = clock()
                }
            }
            job.finished.complete(Unit)
        }
        if (job.stopRequested) cJob.cancel() else cJob.start()
    }

    private fun drainAsync(stream: InputStream, job: ManagedJob, isStderr: Boolean): Thread = Thread {
        try {
            stream.bufferedReader().use { reader ->
                val buf = CharArray(4096)
                while (true) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    synchronized(lock) {
                        appendCapped(job, String(buf, 0, n), isStderr)
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }.apply {
        isDaemon = true
        name = "shell-drain-${if (isStderr) "err" else "out"}-${job.id.take(8)}"
        start()
    }

    private fun appendCapped(job: ManagedJob, text: String, isStderr: Boolean) {
        if (job.state.isTerminal || text.isEmpty()) return
        val sink = if (isStderr) job.stderr else job.stdout
        val room = job.maxOutputChars - sink.length
        if (room > 0) {
            sink.append(text, 0, minOf(text.length, room))
        }
        if (text.length > room) {
            if (isStderr) job.stderrTruncated = true else job.stdoutTruncated = true
        }
    }

    private fun snapshotOf(job: ManagedJob, stdoutOffset: Int, stderrOffset: Int): ShellJobSnapshot =
        synchronized(lock) {
            val sStart = stdoutOffset.coerceIn(0, job.stdout.length)
            val eStart = stderrOffset.coerceIn(0, job.stderr.length)
            ShellJobSnapshot(
                id = job.id,
                state = job.state,
                backend = job.backend,
                exitCode = job.exitCode,
                stdout = job.stdout.substring(sStart),
                stderr = job.stderr.substring(eStart),
                nextStdoutOffset = job.stdout.length,
                nextStderrOffset = job.stderr.length,
                stdoutTruncated = job.stdoutTruncated,
                stderrTruncated = job.stderrTruncated,
                startedAtMs = job.startedAtMs,
                finishedAtMs = job.finishedAtMs,
                error = job.error
            )
        }

    private fun evictLocked() {
        while (jobs.size > maxRetainedJobs) {
            val oldestTerminal = jobs.entries.firstOrNull { it.value.state.isTerminal } ?: break
            jobs.remove(oldestTerminal.key)
        }
    }

    private fun destroyProcessTree(process: Process) {
        runCatching { process.destroy() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
        if (runCatching { process.isAlive }.getOrDefault(false)) {
            runCatching { process.destroyForcibly() }
        }
    }

    companion object {
        const val MAX_CONCURRENT_JOBS = 2
        const val MAX_RETAINED_JOBS = 8
        const val MAX_OUTPUT_CHARS = 64 * 1024
        const val DEFAULT_TIMEOUT_MS = 15_000L
        const val MAX_TIMEOUT_MS = 60_000L
        private const val DRAIN_JOIN_MS = 500L

        private val SAFE_ENV_KEYS = setOf(
            "PATH", "HOME", "TMPDIR", "LANG", "LC_ALL", "TERM",
            "USER", "LOGNAME", "ANDROID_ROOT", "ANDROID_DATA", "EXTERNAL_STORAGE"
        )
        private val SECRET_KEY_PATTERN = Regex(
            "(KEY|TOKEN|SECRET|PASS|AUTH|COOKIE|PROXY|OPENAI|ANTHROPIC|GEMINI|DEEPSEEK)",
            RegexOption.IGNORE_CASE
        )

        fun scrubbedEnv(baseEnv: Map<String, String>): Map<String, String> =
            baseEnv.filter { (key, _) ->
                key in SAFE_ENV_KEYS && !SECRET_KEY_PATTERN.containsMatchIn(key)
            }
    }
}
