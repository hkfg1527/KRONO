package com.example.myapplication.agent.remote

import com.example.myapplication.agent.contract.MemoryEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.math.BigDecimal
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor

/** 与传输层解耦的请求模型：NanoHTTPD 的 session 只在这里被翻译一次。 */
data class ConsoleRequest(
    val method: String,
    val path: String,
    val query: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val bodyBytes: Int = 0,
    val bodyTooLarge: Boolean = false,
    /** 对端 IP：失败限流按它分桶，避免局域网内任一主机把合法用户锁在门外。 */
    val client: String = "",
) {
    fun header(name: String): String? =
        headers[name.lowercase()] ?: headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun queryParam(name: String): String? =
        query[name] ?: query.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

class ConsoleResponse(
    val status: Int,
    val body: ByteArray,
    val contentType: String,
    val stream: InputStream? = null,
    val closeHook: (() -> Unit)? = null,
) {
    val isStream: Boolean
        get() = stream != null

    fun text(): String = String(body, StandardCharsets.UTF_8)

    companion object {
        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        const val SSE_CONTENT_TYPE = "text/event-stream; charset=utf-8"

        fun json(status: Int, payload: String): ConsoleResponse =
            ConsoleResponse(status, payload.toByteArray(StandardCharsets.UTF_8), JSON_CONTENT_TYPE)

        fun bytes(status: Int, payload: ByteArray, contentType: String): ConsoleResponse =
            ConsoleResponse(status, payload, contentType)

        fun stream(
            status: Int,
            contentType: String,
            input: InputStream,
            closeHook: (() -> Unit)? = null,
        ): ConsoleResponse = ConsoleResponse(status, ByteArray(0), contentType, input, closeHook)
    }
}

/** 长期记忆 CRUD 端口：纯接口，避免控制台 API 直接依赖 Android Context。 */
interface ConsoleMemoryPort {
    fun list(): List<MemoryEntry>
    fun add(content: String): MemoryEntry?
    fun update(id: String, content: String): Boolean
    fun delete(id: String): Boolean
}

/** 控制台任务列表的窄投影，不包含对话与工具正文。 */
data class ConsoleTaskSummary(
    val id: String,
    val status: String,
    val activeToolCount: Int,
    val completedToolCount: Int,
    val createdAtMs: Long,
    val active: Boolean,
    /** Opaque identity of the one model-facing run, only when a durable checkpoint supplies it. */
    val runId: String? = null,
    /** Explicit source state; no run identity and read failure remain distinct. */
    val harnessState: String = "NO_RUN_ID",
    val harnessEventCount: Int? = null,
    val harnessEventsTruncated: Boolean? = null,
    val latestSafeHarnessEvent: ConsoleSafeHarnessEvent? = null,
    val checkpointRecoveryState: String = "NO_CHECKPOINT",
    /** No independent verifier is wired to this projection today. */
    val verifierState: String = "NOT_PRESENT",
    val receiptOutcome: String? = null,
    /** Presence only: this does not mean the receipt was independently verified. */
    val receiptCursorPresent: Boolean? = false,
    /** Bounded, name-only view of tools executing in the current loop turn. */
    val activeToolNames: List<String> = emptyList(),
    /** Bounded loop phase derived by the trusted runtime projection. */
    val loopPhase: String? = null,
    /** Pending approval identifier only; never includes command text or prompt. */
    val approvalRequestId: String? = null,
    /** Safe tool name for the pending approval only. */
    val approvalToolName: String? = null,
    /** Whether ALLOW_AND_REMEMBER is allowed for the pending approval. */
    val approvalRememberable: Boolean? = null,
)

/** Safe event metadata from the persistent Harness store; never contains event payloads. */
data class ConsoleSafeHarnessEvent(
    val kind: String,
    val sequence: Long,
    val durable: Boolean = true,
    val terminal: Boolean,
    val toolOutcome: String? = null,
)

/** 为本地控制台提供只读任务元数据与轻量变更订阅。 */
interface ConsoleTaskPort {
    fun list(): List<ConsoleTaskSummary>
    fun subscribe(onChange: () -> Unit): () -> Unit = {}
}

enum class ConsoleApprovalDecision {
    ALLOW_ONCE,
    ALLOW_AND_REMEMBER,
    DENY,
}

data class ConsoleControlResult(
    val ok: Boolean,
    val sessionId: String? = null,
    val error: String? = null,
    val status: Int = if (ok) 200 else 409,
)

/** 控制台任务控制端口：直接委托给唯一 RuntimeController owner。 */
interface ConsoleTaskControlPort {
    fun start(sessionId: String?, prompt: String, requestId: String): ConsoleControlResult
    fun stop(sessionId: String, requestId: String): ConsoleControlResult
    fun approve(
        sessionId: String,
        approvalRequestId: String,
        decision: ConsoleApprovalDecision,
        requestId: String,
    ): ConsoleControlResult
}

/** 提醒管理端口：纯接口，避免控制台 API 直接依赖 Android Context。 */
interface ConsoleReminderPort {
    fun list(includeHistory: Boolean): Map<String, Any?>
    fun add(title: String, dueAtMs: Long, zoneId: String, dedupeKey: String?): Map<String, Any?>
    fun add(
        title: String,
        dueAtMs: Long,
        zoneId: String,
        dedupeKey: String?,
        repeat: String,
    ): Map<String, Any?> = add(title, dueAtMs, zoneId, dedupeKey)
    fun pause(id: String): Map<String, Any?> =
        linkedMapOf("ok" to false, "status" to "error", "error" to "unsupported")
    fun resume(id: String): Map<String, Any?> =
        linkedMapOf("ok" to false, "status" to "error", "error" to "unsupported")
    fun cancel(id: String): Map<String, Any?>
    fun snooze(id: String, delayMs: Long): Map<String, Any?>
}

/** 私人/计划清单管理端口：直接委托给 PocketLists.execute，避免重复存储。 */
interface ConsoleListsPort {
    fun execute(plan: Boolean, args: JSONObject): JSONObject
}

/** 多模型交叉评审端口：纯接口，避免控制台 API 直接依赖 Android Context 或凭据细节。 */
interface ConsoleModelReviewPort {
    fun status(): Map<String, Any?>
    fun start(
        sessionId: String,
        prompt: String,
        firstProfileId: String,
        secondProfileId: String,
        synthesizerProfileId: String?,
        rounds: Int,
        maxCalls: Int,
        retries: Int,
        chinese: Boolean,
    ): Map<String, Any?>
}

/** 工作区脚本管理端口：纯接口，避免控制台 API 直接依赖 Android Context 或文件系统。 */
interface ConsoleScriptsPort {
    fun list(): Map<String, Any?>
    fun register(
        id: String,
        relativePath: String,
        description: String,
        argsSchema: List<Map<String, Any?>>,
        timeoutMs: Long,
    ): Map<String, Any?>
    fun remove(id: String): Map<String, Any?>
    fun run(id: String, args: Map<String, Any?>): Map<String, Any?>
}

/** 只读运行证据聚合端口：纯接口，避免控制台 API 直接依赖 Android Context 或持久化细节。 */
interface ConsoleEvidencePort {
    fun snapshot(sessionId: String? = null): Map<String, Any?>
}

/**
 * Bounded LRU idempotency cache for control writes.
 *
 * Maps requestId -> (payloadHash, status, bodyBytes) so identical retries replay the
 * cached response without invoking the runtime owner twice, while conflicting payloads
 * fail with 409 idempotency_conflict.
 */
private class ConsoleIdempotencyCache(
    private val maxEntries: Int = MAX_ENTRIES,
    private val ttlMs: Long = TTL_MS,
) {
    private data class CachedResponse(
        val payloadHash: String,
        val status: Int,
        val body: ByteArray,
        val storedAtMs: Long,
    )

    private val entries = LinkedHashMap<String, CachedResponse>(16, 0.75f, true)
    private val inFlight = HashMap<String, String>()

    sealed interface Reservation {
        data object Proceed : Reservation
        data class Replay(val status: Int, val body: ByteArray) : Reservation
        data object Conflict : Reservation
        data object InProgress : Reservation
    }

    @Synchronized
    fun begin(requestId: String, payloadHash: String, nowMs: Long): Reservation {
        evictExpired(nowMs)
        val existing = entries[requestId]
        if (existing != null) {
            return if (existing.payloadHash == payloadHash) {
                Reservation.Replay(existing.status, existing.body)
            } else {
                Reservation.Conflict
            }
        }
        val activeHash = inFlight[requestId]
        if (activeHash != null) {
            return if (activeHash == payloadHash) Reservation.InProgress else Reservation.Conflict
        }
        inFlight[requestId] = payloadHash
        return Reservation.Proceed
    }

    @Synchronized
    fun complete(requestId: String, payloadHash: String, status: Int, body: ByteArray, nowMs: Long, cacheResult: Boolean) {
        inFlight.remove(requestId)
        if (!cacheResult) return
        evictExpired(nowMs)
        entries.remove(requestId)
        while (entries.size >= maxEntries) {
            val eldest = entries.keys.firstOrNull() ?: break
            entries.remove(eldest)
        }
        entries[requestId] = CachedResponse(payloadHash, status, body, nowMs)
    }

    private fun evictExpired(nowMs: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (nowMs - entry.storedAtMs >= ttlMs || nowMs < entry.storedAtMs) {
                iterator.remove()
            }
        }
    }

    companion object {
        const val MAX_ENTRIES = 128
        const val TTL_MS = 10L * 60L * 1000L
    }
}

private class TaskEventStream(
    private val port: ConsoleTaskPort,
    private val renderPayload: () -> String,
    private val heartbeatMs: Long,
    private val onClose: (() -> Unit)? = null,
) : InputStream() {
    private val lock = Object()
    private val closeOnce = AtomicBoolean(false)
    private var unsubscribe: (() -> Unit)? = null
    private var closed = false
    private var initialized = false
    private var dirty = false
    private var lastPayload: String? = null
    private var pending: ByteArray = ByteArray(0)
    private var pendingOffset = 0

    init {
        // Subscribe before reading the initial snapshot so concurrent updates mark dirty.
        unsubscribe = runCatching { port.subscribe { markDirty() } }.getOrNull()
    }

    private fun markDirty() {
        synchronized(lock) {
            if (closed) return
            dirty = true
            lock.notifyAll()
        }
    }

    override fun read(): Int {
        val single = ByteArray(1)
        val count = read(single, 0, 1)
        return if (count == -1) -1 else single[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            val frame: ByteArray? = synchronized(lock) {
                if (pendingOffset < pending.size) {
                    val count = minOf(len, pending.size - pendingOffset)
                    System.arraycopy(pending, pendingOffset, b, off, count)
                    pendingOffset += count
                    if (pendingOffset >= pending.size) {
                        pending = ByteArray(0)
                        pendingOffset = 0
                    }
                    return count
                }
                if (closed) return -1
                if (!initialized) {
                    initialized = true
                    null
                } else if (dirty) {
                    dirty = false
                    null
                } else {
                    val deadlineNs = System.nanoTime() + heartbeatMs * 1_000_000L
                    while (!closed && !dirty) {
                        val remainingNs = deadlineNs - System.nanoTime()
                        if (remainingNs <= 0L) {
                            return@synchronized PING_FRAME
                        }
                        val waitMs = remainingNs / 1_000_000L
                        val waitNs = (remainingNs % 1_000_000L).toInt()
                        try {
                            lock.wait(waitMs, waitNs)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            closed = true
                            return -1
                        }
                    }
                    if (closed) return -1
                    dirty = false
                    null
                }
            }
            if (frame != null) {
                return copyFrame(frame, b, off, len)
            }
            val payload = try {
                renderPayload()
            } catch (_: Throwable) {
                close()
                return -1
            }
            val nextFrame = synchronized(lock) {
                if (closed) return -1
                if (lastPayload != null && lastPayload == payload) {
                    null
                } else {
                    lastPayload = payload
                    ("event: tasks\ndata: " + payload + "\n\n").toByteArray(StandardCharsets.UTF_8)
                }
            }
            if (nextFrame != null) {
                return copyFrame(nextFrame, b, off, len)
            }
        }
    }

    private fun copyFrame(frame: ByteArray, dest: ByteArray, off: Int, len: Int): Int {
        val count = minOf(len, frame.size)
        System.arraycopy(frame, 0, dest, off, count)
        if (count < frame.size) {
            synchronized(lock) {
                pending = frame
                pendingOffset = count
            }
        }
        return count
    }

    override fun close() {
        val toUnsub: (() -> Unit)?
        synchronized(lock) {
            closed = true
            toUnsub = unsubscribe
            unsubscribe = null
            pending = ByteArray(0)
            pendingOffset = 0
            lock.notifyAll()
        }
        toUnsub?.let { runCatching { it() } }
        if (closeOnce.compareAndSet(false, true)) {
            onClose?.let { runCatching { it() } }
        }
    }

    companion object {
        private val PING_FRAME = ": ping\n\n".toByteArray(StandardCharsets.UTF_8)
    }
}

/**
 * 控制台接口的全部纯逻辑：路由匹配、token 校验、settings 读写与校验、action 分发、静态资源。
 * 不引用任何 Android 或传输层类型，因此可以完整地在 JVM 单测里驱动。
 */
class ConsoleApi(
    private val settings: ConsoleSettingsPort,
    private val capabilities: () -> Map<String, Any?>,
    private val actions: (String) -> String,
    private val assets: (String) -> ByteArray?,
    private val token: () -> String,
    private val serverPort: () -> Int,
    private val uptime: () -> Long,
    private val throttle: ConsoleAuthThrottle = ConsoleAuthThrottle(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val memory: ConsoleMemoryPort? = null,
    private val tasks: ConsoleTaskPort? = null,
    private val taskControl: ConsoleTaskControlPort? = null,
    private val reminders: ConsoleReminderPort? = null,
    private val review: ConsoleModelReviewPort? = null,
    private val scripts: ConsoleScriptsPort? = null,
    private val evidence: ConsoleEvidencePort? = null,
    private val lists: ConsoleListsPort? = null,
) {
    private val idempotency = ConsoleIdempotencyCache()

    fun handle(request: ConsoleRequest): ConsoleResponse = try {
        route(request)
    } catch (_: Throwable) {
        errorJson(500, "internal")
    }

    /**
     * 仅针对 `/api` 路由执行限流与令牌校验，供传输层在读取/缓冲请求体前提前拒掉未鉴权请求。
     * 返回 `null` 表示允许继续（含免鉴权的 `/healthz` 与静态资源路径）。
     */
    fun authorizeApi(request: ConsoleRequest): ConsoleResponse? {
        val path = normalizePath(request.path)
        if (path == HEALTHZ_PATH) return null
        if (path != "/api" && !path.startsWith("/api/")) return null
        val nowMs = clock()
        val peer = request.client
        if (throttle.isLocked(nowMs, peer)) return errorJson(429, "too_many_attempts")
        if (!authorized(request)) {
            throttle.onFailure(nowMs, peer)
            return errorJson(401, "unauthorized")
        }
        throttle.onSuccess(peer)
        return null
    }

    private fun route(request: ConsoleRequest): ConsoleResponse {
        val method = request.method.uppercase()
        val path = normalizePath(request.path)
        if (path == HEALTHZ_PATH) {
            if (method != "GET" && method != "HEAD") return errorJson(405, "method_not_allowed")
            return healthz()
        }
        if (path == "/api" || path.startsWith("/api/")) {
            // 鉴权先于一切：缺 token/错 token 一律 401，不泄露路径是否存在
            authorizeApi(request)?.let { return it }
            return when {
                path == "/api/ping" ->
                    if (method == "GET") ping() else errorJson(405, "method_not_allowed")

                path == "/api/state" ->
                    if (method == "GET") state() else errorJson(405, "method_not_allowed")

                path == "/api/tasks" ->
                    if (method == "GET") listTasks() else errorJson(405, "method_not_allowed")

                path == "/api/tasks/stream" ->
                    if (method == "GET") streamTasks() else errorJson(405, "method_not_allowed")

                path == "/api/tasks/start" ->
                    if (method == "POST") controlStart(request) else errorJson(405, "method_not_allowed")

                path == "/api/tasks/stop" ->
                    if (method == "POST") controlStop(request) else errorJson(405, "method_not_allowed")

                path == "/api/tasks/approve" ->
                    if (method == "POST") controlApprove(request) else errorJson(405, "method_not_allowed")

                path == "/api/reminders" -> when (method) {
                    "GET" -> listReminders(request)
                    "POST" -> addReminder(request)
                    else -> errorJson(405, "method_not_allowed")
                }

                path == "/api/reminders/pause" ->
                    if (method == "POST") pauseReminder(request) else errorJson(405, "method_not_allowed")

                path == "/api/reminders/resume" ->
                    if (method == "POST") resumeReminder(request) else errorJson(405, "method_not_allowed")

                path == "/api/reminders/cancel" ->
                    if (method == "POST") cancelReminder(request) else errorJson(405, "method_not_allowed")

                path == "/api/reminders/snooze" ->
                    if (method == "POST") snoozeReminder(request) else errorJson(405, "method_not_allowed")

                path == "/api/lists" -> when (method) {
                    "GET" -> getLists(request)
                    "POST" -> mutateLists(request)
                    else -> errorJson(405, "method_not_allowed")
                }

                path == "/api/review" ->
                    if (method == "GET") reviewStatus() else errorJson(405, "method_not_allowed")

                path == "/api/review/start" ->
                    if (method == "POST") startReview(request) else errorJson(405, "method_not_allowed")

                path == "/api/scripts" ->
                    if (method == "GET") listScripts() else errorJson(405, "method_not_allowed")

                path == "/api/scripts/register" ->
                    if (method == "POST") registerScript(request) else errorJson(405, "method_not_allowed")

                path == "/api/scripts/remove" ->
                    if (method == "POST") removeScript(request) else errorJson(405, "method_not_allowed")

                path == "/api/scripts/run" ->
                    if (method == "POST") runScript(request) else errorJson(405, "method_not_allowed")

                path == "/api/evidence" ->
                    if (method == "GET") evidenceSnapshot(request) else errorJson(405, "method_not_allowed")

                path == "/api/settings" ->
                    if (method == "POST") updateSettings(request) else errorJson(405, "method_not_allowed")

                path.startsWith("/api/action/") ->
                    if (method == "POST") runAction(path.removePrefix("/api/action/"), request)
                    else errorJson(405, "method_not_allowed")

                path == "/api/memory" || path.startsWith("/api/memory/") -> when (method) {
                    "GET" -> listMemory()
                    "POST" -> upsertMemory(request)
                    "DELETE" -> deleteMemory(path, request)
                    else -> errorJson(405, "method_not_allowed")
                }

                path == "/api/chat/draft-image" ->
                    if (method == "POST") submitDraftImage(request) else errorJson(405, "method_not_allowed")

                else -> errorJson(404, "not_found")
            }
        }
        if (method != "GET" && method != "HEAD") return errorJson(405, "method_not_allowed")
        return serveStatic(path)
    }

    private fun normalizePath(raw: String): String {
        val withoutQuery = raw.trim().substringBefore('?')
        if (withoutQuery.isEmpty()) return "/"
        if (withoutQuery.length <= 1) return "/"
        val trimmed = withoutQuery.trimEnd('/')
        return trimmed.ifEmpty { "/" }
    }

    private fun authorized(request: ConsoleRequest): Boolean {
        val expected = token()
        return ConsoleToken.matches(expected, request.queryParam("t")) ||
            ConsoleToken.matches(expected, request.header("X-Console-Token"))
    }

    private fun ping(): ConsoleResponse = jsonResponse(
        200,
        linkedMapOf<String, Any?>("ok" to true, "version" to API_VERSION, "app" to APP_NAME),
    )

    /**
     * 免鉴权存活探针：PC 排障时用它区分「没起 / 起在别的端口 / 401」。
     * 只回运行参数，不含密钥、令牌与任何网络地址。
     */
    private fun healthz(): ConsoleResponse = jsonResponse(
        200,
        linkedMapOf<String, Any?>(
            "ok" to true,
            "app" to APP_NAME,
            "version" to API_VERSION,
            "port" to serverPort(),
            "uptimeMs" to uptime(),
            "model" to currentModelName(),
        ),
    )

    private fun currentModelName(): String {
        val live = runCatching { settings.snapshot() }.getOrNull().orEmpty()
        return live["modelName"] as? String ?: ""
    }

    private fun state(): ConsoleResponse = jsonResponse(
        200,
        linkedMapOf<String, Any?>(
            "ok" to true,
            "settings" to snapshotWithAliases(),
            "capabilities" to capabilitiesSnapshot(),
            "runtime" to linkedMapOf<String, Any?>("serverPort" to serverPort(), "uptimeMs" to uptime()),
        ),
    )

    /** 完整快照：规范键按注册表顺序输出，别名镜像同一份值。 */
    private fun snapshotWithAliases(): Map<String, Any?> {
        // Secrets are masked here: both /api/state and POST /api/settings build their
        // response through this map. Returning the API key in clear text would hand it to
        // anyone who guesses the 4-digit access code.
        val live = runCatching { settings.snapshot() }.getOrNull().orEmpty()
            .toMutableMap<String, Any?>()
            .apply {
                for (secret in ConsoleSecrets.KEYS) {
                    if (containsKey(secret)) this[secret] = ConsoleSecrets.mask(this[secret] as? String)
                }
                if (containsKey("mcpHeadersJson")) {
                    val rawHeaders = this["mcpHeadersJson"] as? String
                    if (rawHeaders != null) this["mcpHeadersJson"] = ConsoleSecrets.maskHeadersJson(rawHeaders)
                }
                if (containsKey("customHeaders")) {
                    val rawHeaders = this["customHeaders"] as? String
                    if (rawHeaders != null) this["customHeaders"] = ConsoleSecrets.maskHeadersJson(rawHeaders)
                }
                if (containsKey("providerProfiles")) {
                    this["providerProfiles"] = ConsoleSecrets.maskProviderProfiles(this["providerProfiles"])
                }
            }
        val out = LinkedHashMap<String, Any?>()
        for (field in ConsoleFields.ALL) out[field.key] = live[field.key]
        for ((alias, real) in ConsoleFields.ALIASES) {
            if (out.containsKey(real)) out[alias] = out[real]
        }
        return out
    }

    private fun capabilitiesSnapshot(): Map<String, Any?> {
        val live = runCatching { capabilities() }.getOrNull().orEmpty()
        val backend = (live["activeBackend"] as? String)?.trim()?.uppercase()?.takeIf { it in BACKENDS } ?: "DIRECT"
        return linkedMapOf<String, Any?>(
            "root" to (live["root"] as? Boolean ?: false),
            "shizukuInstalled" to (live["shizukuInstalled"] as? Boolean ?: false),
            "shizukuReady" to (live["shizukuReady"] as? Boolean ?: false),
            "activeBackend" to backend,
            "internet" to (live["internet"] as? Boolean ?: false),
            "deviceName" to ((live["deviceName"] as? String)?.trim().orEmpty()),
            "cachedRemoteModels" to (live["cachedRemoteModels"] as? String).orEmpty(),
            "tokenMasked" to ConsoleToken.redacted(token()),
        )
    }

    private fun updateSettings(request: ConsoleRequest): ConsoleResponse {
        if (request.bodyTooLarge || request.bodyBytes > MAX_BODY_BYTES) return errorJson(413, "body_too_large")
        val body = request.body
        if (body.isNullOrBlank()) return errorJson(400, "bad_json")
        val parsed = ConsoleJson.parseObject(body) ?: return errorJson(400, "bad_json")

        val ignored = ArrayList<String>()
        val rejected = ArrayList<String>()
        val pending = ArrayList<Pair<String, Any>>()
        val live = runCatching { settings.snapshot() }.getOrNull().orEmpty()
        // 先全量校验再落库：任何一个字段类型不符都整单拒绝，避免半套设置生效
        for ((key, value) in parsed) {
            val field = ConsoleFields.field(key)
            if (field == null || field.readOnly) {
                ignored += key
                continue
            }
            when (val coerced = ConsoleFields.coerce(field, value)) {
                is ConsoleValue.Valid -> {
                    val candidate = when (field.key) {
                        "mcpHeadersJson" -> ConsoleSecrets.restoreHeadersJson(
                            coerced.value,
                            live["mcpHeadersJson"] as? String
                        )
                        "customHeaders" -> ConsoleSecrets.restoreHeadersJson(
                            coerced.value,
                            live["customHeaders"] as? String
                        )
                        "providerProfiles" -> if (coerced.value is List<*>) {
                            ConsoleSecrets.restoreProviderProfiles(coerced.value, live["providerProfiles"])
                        } else {
                            coerced.value
                        }
                        else -> coerced.value
                    }
                    // 网页把状态接口给的掩码原样回传时，那不是新密钥而是回写事故：保留旧值，绝不落库
                    if (candidate is String &&
                        ConsoleSecrets.isSecret(field.key) &&
                        ConsoleSecrets.isMaskEcho(candidate, live[field.key] as? String)
                    ) {
                        continue
                    }
                    pending += field.key to candidate
                }

                ConsoleValue.BadType -> return errorJson(400, "bad_type", field.key)
                is ConsoleValue.BadValue -> return jsonResponse(
                    400,
                    linkedMapOf<String, Any?>(
                        "ok" to false,
                        "error" to "bad_value",
                        "field" to field.key,
                        "allowed" to coerced.allowed,
                    ),
                )
                is ConsoleValue.OutOfRange -> return jsonResponse(
                    400,
                    linkedMapOf<String, Any?>(
                        "ok" to false,
                        "error" to "bad_value",
                        "field" to field.key,
                        "min" to coerced.min,
                        "max" to coerced.max,
                    ),
                )
            }
        }
        for ((key, value) in pending) {
            // 存储层拒绝必须回给网页：静默当成功就是「网页能改、手表没变」的老问题。
            // 但它与「后端没这个字段」是两件事，分成两个数组回 —— 合成一个的话，
            // 网页会把用户的改动当成"待后端支持"的草稿，然后被 pruneDrafts() 立刻删掉。
            when (settings.write(key, value)) {
                ConsoleWriteResult.OK -> Unit
                ConsoleWriteResult.READ_ONLY -> ignored += key
                ConsoleWriteResult.REJECTED -> rejected += key
            }
        }

        val payload = linkedMapOf<String, Any?>("ok" to true, "settings" to snapshotWithAliases())
        if (ignored.isNotEmpty()) payload["ignored"] = ignored
        if (rejected.isNotEmpty()) payload["rejected"] = rejected
        return jsonResponse(200, payload)
    }

    private fun runAction(name: String, request: ConsoleRequest): ConsoleResponse {
        if (request.bodyTooLarge || request.bodyBytes > MAX_BODY_BYTES) return errorJson(413, "body_too_large")
        if (name !in ACTION_NAMES) return errorJson(404, "not_found")
        val result = runCatching { actions(name) }.getOrNull() ?: return errorJson(500, "action_failed")
        return jsonResponse(200, linkedMapOf<String, Any?>("ok" to true, "result" to result))
    }

    private fun listReminders(request: ConsoleRequest): ConsoleResponse {
        val port = reminders ?: return errorJson(503, "reminders_unavailable")
        val rawInclude = request.queryParam("includeHistory")?.trim()?.lowercase(Locale.ROOT)
        val includeHistory = rawInclude == "true" || rawInclude == "1"
        return reminderResultResponse(port.list(includeHistory))
    }

    private fun addReminder(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val rawTitle = parsed["title"]
        if (rawTitle !is String) return errorJson(400, "bad_type", "title")
        val title = rawTitle.trim()
        if (title.isEmpty() || title.length > MAX_REMINDER_TITLE_CHARS) {
            return errorJson(400, "bad_value", "title")
        }
        val rawDue = parsed["dueAtMs"]
        if (rawDue !is Number) return errorJson(400, "bad_type", "dueAtMs")
        val dueAtMs = parseExactPositiveLong(rawDue) ?: return errorJson(400, "bad_value", "dueAtMs")
        val zoneId = if (!parsed.containsKey("zoneId") || parsed["zoneId"] == null) {
            ZoneId.systemDefault().id
        } else {
            val rawZone = parsed["zoneId"]
            if (rawZone !is String) return errorJson(400, "bad_type", "zoneId")
            val trimmed = rawZone.trim()
            if (trimmed.isEmpty()) {
                ZoneId.systemDefault().id
            } else if (trimmed.length > MAX_REMINDER_ZONE_CHARS || runCatching { ZoneId.of(trimmed) }.isFailure) {
                return errorJson(400, "bad_value", "zoneId")
            } else {
                trimmed
            }
        }
        val dedupeKey = if (!parsed.containsKey("dedupeKey") || parsed["dedupeKey"] == null) {
            null
        } else {
            val rawKey = parsed["dedupeKey"]
            if (rawKey !is String) return errorJson(400, "bad_type", "dedupeKey")
            val trimmed = rawKey.trim()
            if (trimmed.isEmpty()) {
                null
            } else if (trimmed.length > MAX_REMINDER_DEDUPE_KEY_CHARS) {
                return errorJson(400, "bad_value", "dedupeKey")
            } else {
                trimmed
            }
        }
        val repeat = if (!parsed.containsKey("repeat") || parsed["repeat"] == null) {
            "once"
        } else {
            val rawRepeat = parsed["repeat"]
            if (rawRepeat !is String) return errorJson(400, "bad_type", "repeat")
            val normalized = rawRepeat.trim().lowercase(Locale.ROOT)
            if (normalized.isEmpty()) {
                "once"
            } else if (normalized !in REMINDER_REPEATS) {
                return jsonResponse(
                    400,
                    linkedMapOf<String, Any?>(
                        "ok" to false,
                        "error" to "bad_value",
                        "field" to "repeat",
                        "allowed" to REMINDER_REPEATS.toList(),
                    ),
                )
            } else {
                normalized
            }
        }
        val port = reminders ?: return errorJson(503, "reminders_unavailable")
        return reminderResultResponse(port.add(title, dueAtMs, zoneId, dedupeKey, repeat))
    }

    private fun pauseReminder(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val rawId = parsed["id"]
        if (rawId !is String) return errorJson(400, "bad_type", "id")
        val id = validReminderId(rawId) ?: return errorJson(400, "bad_value", "id")
        val port = reminders ?: return errorJson(503, "reminders_unavailable")
        return reminderResultResponse(port.pause(id))
    }

    private fun resumeReminder(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val rawId = parsed["id"]
        if (rawId !is String) return errorJson(400, "bad_type", "id")
        val id = validReminderId(rawId) ?: return errorJson(400, "bad_value", "id")
        val port = reminders ?: return errorJson(503, "reminders_unavailable")
        return reminderResultResponse(port.resume(id))
    }

    private fun getLists(request: ConsoleRequest): ConsoleResponse {
        if (!isAllowedControlOrigin(request)) return errorJson(403, "forbidden_origin")
        val rawStore = request.queryParam("store")
        val store = if (rawStore == null) {
            "personal"
        } else {
            val normalized = rawStore.trim().lowercase(Locale.ROOT)
            if (normalized !in LIST_STORES) return errorJson(400, "bad_value", "store")
            normalized
        }
        val plan = store == "plan"
        val list = request.queryParam("list")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (plan) {
            if (list.isNotEmpty() && list != "plan") return errorJson(400, "bad_value", "list")
        } else if (list.isNotEmpty() && list !in PERSONAL_LIST_BUCKETS) {
            return errorJson(400, "bad_value", "list")
        }
        val query = request.queryParam("query")?.trim().orEmpty()
        if (query.length > MAX_LIST_QUERY_CHARS) return errorJson(400, "bad_value", "query")
        val includeDone = when (request.queryParam("include_done")?.trim()?.lowercase(Locale.ROOT)) {
            null, "", "true", "1" -> true
            "false", "0" -> false
            else -> return errorJson(400, "bad_value", "include_done")
        }
        val rawOffset = request.queryParam("offset")?.trim()
        val offset = if (rawOffset.isNullOrEmpty()) {
            0
        } else {
            rawOffset.toIntOrNull()?.takeIf { it >= 0 } ?: return errorJson(400, "bad_value", "offset")
        }
        val port = lists ?: return errorJson(503, "lists_unavailable")
        val summaryArgs = JSONObject().put("action", "summary").apply {
            if (!plan && list.isNotEmpty()) put("list", list)
        }
        val searchArgs = JSONObject()
            .put("action", "search")
            .put("query", query)
            .put("include_done", includeDone)
            .put("offset", offset)
            .apply {
                if (!plan && list.isNotEmpty()) put("list", list)
            }
        val summaryRaw = executeListsRaw(port, plan, summaryArgs) ?: return errorJson(409, "lists_rejected")
        val searchRaw = when (summaryRaw) {
            is ConsoleResponse -> return summaryRaw
            is Map<*, *> -> executeListsRaw(port, plan, searchArgs)
            else -> return errorJson(409, "lists_rejected")
        }
        val searchMap = when (searchRaw) {
            is ConsoleResponse -> return searchRaw
            is Map<*, *> -> searchRaw
            else -> return errorJson(409, "lists_rejected")
        }
        val summaryMap = summaryRaw
        val summary = linkedMapOf<String, Any?>(
            "total_count" to (summaryMap["total_count"] ?: 0),
            "open_count" to (summaryMap["open_count"] ?: 0),
            "done_count" to (summaryMap["done_count"] ?: 0),
            "duplicate_group_count" to (summaryMap["duplicate_group_count"] ?: 0),
            "recent_open" to (summaryMap["recent_open"] ?: emptyList<Any?>()),
        )
        val items = (searchMap["items"] as? List<*>).orEmpty()
        return jsonResponse(
            200,
            linkedMapOf<String, Any?>(
                "ok" to true,
                "status" to "success",
                "store" to store,
                "list" to if (plan) "plan" else list,
                "query" to query,
                "include_done" to includeDone,
                "offset" to offset,
                "total_count" to (searchMap["total_count"] ?: summary["total_count"] ?: 0),
                "matched_count" to (searchMap["matched_count"] ?: items.size),
                "summary" to summary,
                "items" to items,
            ),
        )
    }

    private fun mutateLists(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val rawStore = parsed["store"]
        if (rawStore !is String) return errorJson(400, "bad_type", "store")
        val store = rawStore.trim().lowercase(Locale.ROOT)
        if (store !in LIST_STORES) return errorJson(400, "bad_value", "store")
        val rawAction = parsed["action"]
        if (rawAction !is String) return errorJson(400, "bad_type", "action")
        val action = rawAction.trim().lowercase(Locale.ROOT)
        if (action !in LIST_ACTIONS) return errorJson(400, "bad_value", "action")
        val plan = store == "plan"
        val list = if (!parsed.containsKey("list") || parsed["list"] == null) {
            ""
        } else {
            val rawList = parsed["list"]
            if (rawList !is String) return errorJson(400, "bad_type", "list")
            rawList.trim().lowercase(Locale.ROOT)
        }
        if (plan) {
            if (list.isNotEmpty() && list != "plan") return errorJson(400, "bad_value", "list")
        } else if (list.isNotEmpty() && list !in PERSONAL_LIST_BUCKETS) {
            return errorJson(400, "bad_value", "list")
        }
        val args = JSONObject().put("action", action)
        if (!plan && list.isNotEmpty()) args.put("list", list)
        when (action) {
            "add" -> {
                val rawText = parsed["text"]
                if (rawText !is String) return errorJson(400, "bad_type", "text")
                val text = rawText.trim()
                if (text.length !in 1..MAX_LIST_TEXT_CHARS) return errorJson(400, "bad_value", "text")
                args.put("text", text)
                if (!plan && list == "expenses") {
                    val rawAmount = parsed["amount"]
                    if (rawAmount !is String) return errorJson(400, "bad_type", "amount")
                    val amount = rawAmount.trim()
                    if (!LIST_AMOUNT_PATTERN.matches(amount) ||
                        runCatching { BigDecimal(amount).signum() > 0 }.getOrDefault(false).not()
                    ) {
                        return errorJson(400, "bad_value", "amount")
                    }
                    args.put("amount", amount)
                }
            }
            "complete", "reopen", "remove" -> {
                val rawId = parsed["id"]
                if (rawId !is String) return errorJson(400, "bad_type", "id")
                val id = validReminderId(rawId) ?: return errorJson(400, "bad_value", "id")
                args.put("id", id)
            }
            "search" -> {
                val query = if (!parsed.containsKey("query") || parsed["query"] == null) {
                    ""
                } else {
                    val rawQuery = parsed["query"]
                    if (rawQuery !is String) return errorJson(400, "bad_type", "query")
                    val trimmed = rawQuery.trim()
                    if (trimmed.length > MAX_LIST_QUERY_CHARS) return errorJson(400, "bad_value", "query")
                    trimmed
                }
                val includeDone = if (!parsed.containsKey("include_done") || parsed["include_done"] == null) {
                    true
                } else {
                    parsed["include_done"] as? Boolean ?: return errorJson(400, "bad_type", "include_done")
                }
                val offset = if (!parsed.containsKey("offset") || parsed["offset"] == null) {
                    0
                } else {
                    val rawOffset = parsed["offset"] as? Number ?: return errorJson(400, "bad_type", "offset")
                    val parsedOffset = parseExactLong(rawOffset) ?: return errorJson(400, "bad_value", "offset")
                    if (parsedOffset !in 0L..Int.MAX_VALUE.toLong()) return errorJson(400, "bad_value", "offset")
                    parsedOffset.toInt()
                }
                args.put("query", query)
                args.put("include_done", includeDone)
                args.put("offset", offset)
            }
        }
        val port = lists ?: return errorJson(503, "lists_unavailable")
        val raw = executeListsRaw(port, plan, args)
        val map = when (raw) {
            is ConsoleResponse -> return raw
            is Map<*, *> -> raw
            else -> return errorJson(409, "lists_rejected")
        }
        val out = LinkedHashMap<String, Any?>()
        out["ok"] = true
        out["store"] = store
        for ((k, v) in map) {
            val key = k?.toString() ?: continue
            out[key] = v
        }
        return jsonResponse(200, out)
    }

    private fun executeListsRaw(port: ConsoleListsPort, plan: Boolean, args: JSONObject): Any? {
        val raw = try {
            port.execute(plan, args)
        } catch (e: IllegalArgumentException) {
            val msg = e.message.orEmpty()
            return when {
                msg.contains("100") -> errorJson(409, "list_limit")
                msg.contains("不属于") -> errorJson(409, "list_mismatch")
                else -> errorJson(400, "bad_value")
            }
        } catch (e: IllegalStateException) {
            val msg = e.message.orEmpty()
            return when {
                msg.contains("找不到") -> errorJson(404, "not_found")
                msg.contains("无法保存") -> errorJson(503, "storage_unavailable")
                else -> errorJson(409, "lists_rejected")
            }
        }
        if (raw.optString("status") != "success") return errorJson(409, "lists_rejected")
        return orgJsonObjectToMap(raw)
    }

    private fun orgJsonObjectToMap(obj: JSONObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = orgJsonValueToAny(obj.opt(key))
        }
        return out
    }

    private fun orgJsonArrayToList(arr: JSONArray): List<Any?> {
        val out = ArrayList<Any?>(arr.length())
        for (i in 0 until arr.length()) {
            out += orgJsonValueToAny(arr.opt(i))
        }
        return out
    }

    private fun orgJsonValueToAny(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> orgJsonObjectToMap(value)
        is JSONArray -> orgJsonArrayToList(value)
        is Boolean, is Int, is Long, is Short, is Byte, is Float, is Double, is String -> value
        else -> value.toString()
    }

    private fun cancelReminder(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val rawId = parsed["id"]
        if (rawId !is String) return errorJson(400, "bad_type", "id")
        val id = validReminderId(rawId) ?: return errorJson(400, "bad_value", "id")
        val port = reminders ?: return errorJson(503, "reminders_unavailable")
        return reminderResultResponse(port.cancel(id))
    }

    private fun snoozeReminder(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val rawId = parsed["id"]
        if (rawId !is String) return errorJson(400, "bad_type", "id")
        val id = validReminderId(rawId) ?: return errorJson(400, "bad_value", "id")
        val rawDelay = parsed["delayMs"]
        if (rawDelay !is Number) return errorJson(400, "bad_type", "delayMs")
        val delayMs = parseExactPositiveLong(rawDelay) ?: return errorJson(400, "bad_value", "delayMs")
        if (delayMs !in MIN_REMINDER_SNOOZE_MS..MAX_REMINDER_SNOOZE_MS) {
            return jsonResponse(
                400,
                linkedMapOf<String, Any?>(
                    "ok" to false,
                    "error" to "bad_value",
                    "field" to "delayMs",
                    "min" to MIN_REMINDER_SNOOZE_MS,
                    "max" to MAX_REMINDER_SNOOZE_MS,
                ),
            )
        }
        val port = reminders ?: return errorJson(503, "reminders_unavailable")
        return reminderResultResponse(port.snooze(id, delayMs))
    }

    private fun validReminderId(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.length !in 1..MAX_REMINDER_ID_CHARS) return null
        return if (trimmed.all(::isSafeIdChar)) trimmed else null
    }

    /**
     * ConsoleJson parses integers outside Int range (such as epoch ms) as Double.
     * Accept only exact finite integer values within IEEE-754 safe range.
     */
    private fun parseExactLong(number: Number): Long? = when (number) {
        is Int, is Long, is Short, is Byte -> number.toLong()
        is Double, is Float -> {
            val d = number.toDouble()
            if (!d.isFinite() || d < -MAX_SAFE_JSON_INT || d > MAX_SAFE_JSON_INT || floor(d) != d) null
            else d.toLong()
        }
        else -> null
    }

    private fun parseExactPositiveLong(number: Number): Long? =
        parseExactLong(number)?.takeIf { it > 0L }

    private fun reviewStatus(): ConsoleResponse {
        val port = review ?: return errorJson(503, "review_unavailable")
        val raw = port.status()
        if (raw["ok"] == false) {
            val code = sanitizeErrorCode(raw["error"] as? String, fallback = "review_unavailable")
            val status = when (code) {
                "review_unavailable", "runtime_unavailable", "unavailable" -> 503
                else -> 409
            }
            return errorJson(status, code)
        }
        val profiles = (raw["profiles"] as? List<*>).orEmpty().mapNotNull { entry ->
            val map = entry as? Map<*, *> ?: return@mapNotNull null
            val id = (map["id"] as? String)?.trim()?.takeIf { REVIEW_PROFILE_ID_PATTERN.matches(it) }
                ?: return@mapNotNull null
            val name = (map["name"] as? String)?.trim().orEmpty().ifEmpty { id }.take(MAX_REVIEW_LABEL_CHARS)
            val host = sanitizeHost((map["host"] as? String).orEmpty())
            val model = (map["model"] as? String)?.trim().orEmpty().take(MAX_REVIEW_MODEL_CHARS)
            linkedMapOf<String, Any?>(
                "id" to id,
                "name" to name,
                "host" to host,
                "model" to model,
            )
        }
        val activeProfileId = (raw["activeProfileId"] as? String)
            ?.trim()
            ?.takeIf { REVIEW_PROFILE_ID_PATTERN.matches(it) }
        val callBudget = (raw["callBudget"] as? Number)
            ?.let(::parseExactLong)
            ?.coerceIn(0L, 100L)
            ?.toInt()
            ?: 0
        val requestRetries = (raw["requestRetries"] as? Number)
            ?.let(::parseExactLong)
            ?.coerceIn(0L, 5L)
            ?.toInt()
            ?: 0
        val reports = (raw["reports"] as? List<*>).orEmpty().mapNotNull { entry ->
            val map = entry as? Map<*, *> ?: return@mapNotNull null
            val text = (map["text"] as? String)?.take(MAX_REVIEW_REPORT_CHARS) ?: return@mapNotNull null
            val supplier = (map["supplier"] as? String)?.trim().orEmpty().take(MAX_REVIEW_LABEL_CHARS)
            linkedMapOf<String, Any?>(
                "supplier" to supplier,
                "text" to text,
            )
        }
        val sessionId = (raw["sessionId"] as? String)?.let(::sanitizeTaskId)?.takeIf(String::isNotEmpty)
        val sessionTitle = (raw["sessionTitle"] as? String)?.trim().orEmpty().take(MAX_REVIEW_TITLE_CHARS)
        return jsonResponse(
            200,
            linkedMapOf<String, Any?>(
                "ok" to true,
                "available" to (raw["available"] == true),
                "sessionId" to sessionId,
                "sessionTitle" to sessionTitle,
                "profiles" to profiles,
                "activeProfileId" to activeProfileId,
                "callBudget" to callBudget,
                "requestRetries" to requestRetries,
                "reports" to reports,
            ),
        )
    }

    private fun startReview(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val sessionId = validSessionId(parsed["sessionId"])
            ?: return errorJson(400, "bad_value", "sessionId")
        val rawPrompt = parsed["prompt"]
        if (rawPrompt !is String) return errorJson(400, "bad_type", "prompt")
        if (rawPrompt.isBlank() || rawPrompt.length > MAX_REVIEW_PROMPT_CHARS) {
            return errorJson(400, "bad_value", "prompt")
        }
        val firstRaw = parsed["firstProfileId"]
        if (firstRaw !is String) return errorJson(400, "bad_type", "firstProfileId")
        if (!REVIEW_PROFILE_ID_PATTERN.matches(firstRaw)) {
            return errorJson(400, "bad_value", "firstProfileId")
        }
        val secondRaw = parsed["secondProfileId"]
        if (secondRaw !is String) return errorJson(400, "bad_type", "secondProfileId")
        if (!REVIEW_PROFILE_ID_PATTERN.matches(secondRaw) || secondRaw == firstRaw) {
            return errorJson(400, "bad_value", "secondProfileId")
        }
        val synthesizerProfileId = if (!parsed.containsKey("synthesizerProfileId") || parsed["synthesizerProfileId"] == null) {
            null
        } else {
            val rawSynth = parsed["synthesizerProfileId"]
            if (rawSynth !is String) return errorJson(400, "bad_type", "synthesizerProfileId")
            val trimmed = rawSynth.trim()
            if (trimmed.isEmpty()) {
                null
            } else if (!REVIEW_PROFILE_ID_PATTERN.matches(trimmed)) {
                return errorJson(400, "bad_value", "synthesizerProfileId")
            } else {
                trimmed
            }
        }
        val roundsNum = parsed["rounds"] as? Number ?: return errorJson(400, "bad_type", "rounds")
        val rounds = parseExactLong(roundsNum)?.toInt() ?: return errorJson(400, "bad_value", "rounds")
        if (rounds !in 1..MAX_REVIEW_ROUNDS) return errorJson(400, "bad_value", "rounds")

        val retriesNum = parsed["retries"] as? Number ?: return errorJson(400, "bad_type", "retries")
        val retries = parseExactLong(retriesNum)?.toInt() ?: return errorJson(400, "bad_value", "retries")
        if (retries !in 0..MAX_REVIEW_RETRIES) return errorJson(400, "bad_value", "retries")

        val maxCallsNum = parsed["maxCalls"] as? Number ?: return errorJson(400, "bad_type", "maxCalls")
        val maxCalls = parseExactLong(maxCallsNum)?.toInt() ?: return errorJson(400, "bad_value", "maxCalls")
        val minCalls = rounds * 2 + if (synthesizerProfileId != null) 1 else 0
        if (maxCalls !in minCalls..MAX_REVIEW_CALLS) {
            return jsonResponse(
                400,
                linkedMapOf<String, Any?>(
                    "ok" to false,
                    "error" to "bad_value",
                    "field" to "maxCalls",
                    "min" to minCalls,
                    "max" to MAX_REVIEW_CALLS,
                ),
            )
        }
        val chinese = if (!parsed.containsKey("chinese") || parsed["chinese"] == null) {
            false
        } else {
            parsed["chinese"] as? Boolean ?: return errorJson(400, "bad_type", "chinese")
        }
        val port = review ?: return errorJson(503, "review_unavailable")
        val result = port.start(
            sessionId = sessionId,
            prompt = rawPrompt,
            firstProfileId = firstRaw,
            secondProfileId = secondRaw,
            synthesizerProfileId = synthesizerProfileId,
            rounds = rounds,
            maxCalls = maxCalls,
            retries = retries,
            chinese = chinese,
        )
        if (result["ok"] == true) {
            return jsonResponse(
                200,
                linkedMapOf<String, Any?>(
                    "ok" to true,
                    "accepted" to true,
                    "sessionId" to ((result["sessionId"] as? String)?.let(::sanitizeTaskId)?.takeIf(String::isNotEmpty) ?: sessionId),
                ),
            )
        }
        val code = sanitizeErrorCode(
            (result["error"] as? String) ?: (result["error_type"] as? String),
            fallback = "review_rejected",
        )
        val status = when (code) {
            "review_unavailable", "runtime_unavailable", "unavailable" -> 503
            "session_not_found", "not_found" -> 404
            "invalid_request", "bad_value", "bad_type" -> 400
            "busy", "refused" -> 409
            else -> 409
        }
        return errorJson(status, code)
    }

    private fun listScripts(): ConsoleResponse {
        val port = scripts ?: return errorJson(503, "scripts_unavailable")
        val result = port.list()
        if (result["ok"] == false || result["status"] == "error") {
            return scriptErrorResponse(result)
        }
        val items = (result["scripts"] as? List<*>).orEmpty().mapNotNull { entry ->
            val map = entry as? Map<*, *> ?: return@mapNotNull null
            val id = (map["id"] as? String)?.takeIf { SCRIPT_ID_PATTERN.matches(it) } ?: return@mapNotNull null
            val relativePath = (map["relative_path"] as? String)?.takeIf(::isValidScriptRelativePath)
                ?: return@mapNotNull null
            val sha256 = (map["sha256"] as? String)?.trim().orEmpty()
                .lowercase(Locale.ROOT)
                .filter { it in '0'..'9' || it in 'a'..'f' }
                .take(64)
            val version = (map["version"] as? Number)?.let(::parseExactLong)?.toInt()?.coerceAtLeast(1) ?: 1
            val timeoutMs = (map["timeout_ms"] as? Number)?.let(::parseExactLong)
                ?.coerceIn(MIN_SCRIPT_TIMEOUT_MS, MAX_SCRIPT_TIMEOUT_MS) ?: DEFAULT_SCRIPT_TIMEOUT_MS
            val description = (map["description"] as? String).orEmpty().take(MAX_SCRIPT_DESCRIPTION_CHARS)
            val registeredAtMs = (map["registered_at_ms"] as? Number)?.let(::parseExactLong)?.coerceAtLeast(0L) ?: 0L
            val schema = (map["args_schema"] as? List<*>).orEmpty().mapNotNull(::sanitizeScriptArgSpecOutput)
            linkedMapOf<String, Any?>(
                "id" to id,
                "relative_path" to relativePath,
                "sha256" to sha256,
                "version" to version,
                "timeout_ms" to timeoutMs,
                "description" to description,
                "args_schema" to schema,
                "registered_at_ms" to registeredAtMs,
            )
        }
        return jsonResponse(
            200,
            linkedMapOf<String, Any?>(
                "ok" to true,
                "status" to "success",
                "count" to items.size,
                "scripts" to items,
            ),
        )
    }

    private fun registerScript(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val rawId = parsed["id"]
        if (rawId !is String) return errorJson(400, "bad_type", "id")
        if (!SCRIPT_ID_PATTERN.matches(rawId)) return errorJson(400, "bad_value", "id")

        val rawPath = parsed["relativePath"]
        if (rawPath !is String) return errorJson(400, "bad_type", "relativePath")
        if (!isValidScriptRelativePath(rawPath)) return errorJson(400, "bad_value", "relativePath")

        val description = if (!parsed.containsKey("description") || parsed["description"] == null) {
            ""
        } else {
            val rawDesc = parsed["description"]
            if (rawDesc !is String) return errorJson(400, "bad_type", "description")
            if (rawDesc.indexOf('\u0000') >= 0 || rawDesc.length > MAX_SCRIPT_DESCRIPTION_CHARS) {
                return errorJson(400, "bad_value", "description")
            }
            rawDesc.trim()
        }

        val timeoutMs = if (!parsed.containsKey("timeoutMs") || parsed["timeoutMs"] == null) {
            DEFAULT_SCRIPT_TIMEOUT_MS
        } else {
            val rawTimeout = parsed["timeoutMs"] as? Number ?: return errorJson(400, "bad_type", "timeoutMs")
            val parsedTimeout = parseExactPositiveLong(rawTimeout) ?: return errorJson(400, "bad_value", "timeoutMs")
            if (parsedTimeout !in MIN_SCRIPT_TIMEOUT_MS..MAX_SCRIPT_TIMEOUT_MS) {
                return jsonResponse(
                    400,
                    linkedMapOf<String, Any?>(
                        "ok" to false,
                        "error" to "bad_value",
                        "field" to "timeoutMs",
                        "min" to MIN_SCRIPT_TIMEOUT_MS,
                        "max" to MAX_SCRIPT_TIMEOUT_MS,
                    ),
                )
            }
            parsedTimeout
        }

        val argsSchema = if (!parsed.containsKey("argsSchema") || parsed["argsSchema"] == null) {
            emptyList()
        } else {
            val rawSchema = parsed["argsSchema"] as? List<*> ?: return errorJson(400, "bad_type", "argsSchema")
            parseScriptArgsSchema(rawSchema) ?: return errorJson(400, "bad_value", "argsSchema")
        }

        val port = scripts ?: return errorJson(503, "scripts_unavailable")
        val result = port.register(rawId, rawPath, description, argsSchema, timeoutMs)
        if (result["ok"] == false || result["status"] == "error") {
            return scriptErrorResponse(result)
        }
        return jsonResponse(
            200,
            linkedMapOf<String, Any?>(
                "ok" to true,
                "status" to "success",
                "id" to ((result["id"] as? String)?.takeIf { SCRIPT_ID_PATTERN.matches(it) } ?: rawId),
                "relative_path" to ((result["relative_path"] as? String)?.takeIf(::isValidScriptRelativePath) ?: rawPath),
                "sha256" to (result["sha256"] as? String).orEmpty().lowercase(Locale.ROOT)
                    .filter { it in '0'..'9' || it in 'a'..'f' }.take(64),
                "version" to ((result["version"] as? Number)?.let(::parseExactLong)?.toInt()?.coerceAtLeast(1) ?: 1),
                "timeout_ms" to ((result["timeout_ms"] as? Number)?.let(::parseExactLong)
                    ?.coerceIn(MIN_SCRIPT_TIMEOUT_MS, MAX_SCRIPT_TIMEOUT_MS) ?: timeoutMs),
            ),
        )
    }

    private fun removeScript(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val rawId = parsed["id"]
        if (rawId !is String) return errorJson(400, "bad_type", "id")
        if (!SCRIPT_ID_PATTERN.matches(rawId)) return errorJson(400, "bad_value", "id")
        val port = scripts ?: return errorJson(503, "scripts_unavailable")
        val result = port.remove(rawId)
        if (result["ok"] == false || result["status"] == "error") {
            return scriptErrorResponse(result)
        }
        return jsonResponse(
            200,
            linkedMapOf<String, Any?>(
                "ok" to true,
                "status" to "success",
                "id" to rawId,
                "removed" to (result["removed"] != false),
            ),
        )
    }

    private fun runScript(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val rawId = parsed["id"]
        if (rawId !is String) return errorJson(400, "bad_type", "id")
        if (!SCRIPT_ID_PATTERN.matches(rawId)) return errorJson(400, "bad_value", "id")

        val args = if (!parsed.containsKey("args") || parsed["args"] == null) {
            emptyMap<String, Any?>()
        } else {
            val rawArgs = parsed["args"] as? Map<*, *> ?: return errorJson(400, "bad_type", "args")
            if (rawArgs.size > MAX_SCRIPT_ARGS) return errorJson(400, "bad_value", "args")
            val normalized = LinkedHashMap<String, Any?>(rawArgs.size)
            for ((k, v) in rawArgs) {
                val key = k as? String ?: return errorJson(400, "bad_type", "args")
                if (!SCRIPT_ARG_NAME_PATTERN.matches(key)) return errorJson(400, "bad_value", "args")
                when (v) {
                    is String -> {
                        if (v.indexOf('\u0000') >= 0 || v.length > MAX_SCRIPT_STRING_ARG_LENGTH) {
                            return errorJson(400, "bad_value", "args")
                        }
                        normalized[key] = v
                    }
                    is Boolean -> normalized[key] = v
                    is Number -> {
                        val exact = parseExactLong(v) ?: return errorJson(400, "bad_value", "args")
                        normalized[key] = exact
                    }
                    else -> return errorJson(400, "bad_type", "args")
                }
            }
            normalized
        }

        val port = scripts ?: return errorJson(503, "scripts_unavailable")
        val result = port.run(rawId, args)
        val rawStatus = (result["status"] as? String)?.trim()?.lowercase(Locale.ROOT)
        val rawStdout = (result["stdout"] as? String).orEmpty()
        val rawStderr = (result["stderr"] as? String).orEmpty()
        val stdout = rawStdout.take(MAX_SCRIPT_OUTPUT_CHARS)
        val stderr = rawStderr.take(MAX_SCRIPT_OUTPUT_CHARS)
        val truncated = (result["truncated"] == true) ||
            rawStdout.length > MAX_SCRIPT_OUTPUT_CHARS ||
            rawStderr.length > MAX_SCRIPT_OUTPUT_CHARS
        val exitCode = (result["exit_code"] as? Number)?.let(::parseExactLong)?.toInt()
        val errorType = ((result["error_type"] as? String) ?: (result["error"] as? String))
            ?.let { sanitizeErrorCode(it, fallback = "") }
            ?.takeIf(String::isNotEmpty)

        if (rawStatus in SCRIPT_RECEIPT_STATUSES) {
            return jsonResponse(
                200,
                linkedMapOf<String, Any?>(
                    "ok" to (result["ok"] == true && rawStatus == "completed"),
                    "status" to rawStatus,
                    "exit_code" to exitCode,
                    "stdout" to stdout,
                    "stderr" to stderr,
                    "truncated" to truncated,
                    "error_type" to errorType,
                ),
            )
        }
        val code = errorType ?: "script_rejected"
        val httpStatus = scriptHttpStatusForError(code)
        return jsonResponse(
            httpStatus,
            linkedMapOf<String, Any?>(
                "ok" to false,
                "status" to "error",
                "error" to code,
                "exit_code" to null,
                "stdout" to stdout,
                "stderr" to stderr,
                "truncated" to truncated,
                "error_type" to code,
            ),
        )
    }

    private fun scriptErrorResponse(result: Map<String, Any?>): ConsoleResponse {
        val code = sanitizeErrorCode(
            (result["error_type"] as? String) ?: (result["error"] as? String),
            fallback = "script_rejected",
        )
        return jsonResponse(
            scriptHttpStatusForError(code),
            linkedMapOf<String, Any?>(
                "ok" to false,
                "status" to "error",
                "error" to code,
                "error_type" to code,
            ),
        )
    }

    private fun scriptHttpStatusForError(code: String): Int = when (code) {
        "not_found", "script_missing" -> 404
        "invalid_id", "invalid_description", "invalid_timeout", "invalid_schema",
        "invalid_arg_name", "duplicate_arg_name", "invalid_path", "not_regular_file",
        "script_too_large", "unknown_arg", "missing_arg", "invalid_arg_type",
        "invalid_arg_value", "arg_too_long", "arg_out_of_range", "bad_value", "bad_type" -> 400
        "digest_mismatch", "path_outside_workspace", "registry_limit_reached", "registry_corrupted" -> 409
        "workspace_unavailable", "scripts_unavailable", "launch_failed",
        "registry_write_failed", "registry_write_denied",
        "script_read_failed", "script_read_denied", "interrupted" -> 503
        else -> 409
    }

    private fun parseScriptArgsSchema(rawSchema: List<*>): List<Map<String, Any?>>? {
        if (rawSchema.size > MAX_SCRIPT_ARGS) return null
        val seenNames = HashSet<String>()
        val normalized = ArrayList<Map<String, Any?>>(rawSchema.size)
        for (entry in rawSchema) {
            val map = entry as? Map<*, *> ?: return null
            val name = map["name"] as? String ?: return null
            if (!SCRIPT_ARG_NAME_PATTERN.matches(name)) return null
            if (!seenNames.add(name.lowercase(Locale.ROOT))) return null
            val rawType = (map["type"] as? String)?.trim()?.uppercase(Locale.ROOT) ?: return null
            if (rawType !in SCRIPT_ARG_TYPES) return null
            val required = if (!map.containsKey("required") || map["required"] == null) {
                true
            } else {
                map["required"] as? Boolean ?: return null
            }
            val maxLength = if (!map.containsKey("maxLength") || map["maxLength"] == null) {
                128
            } else {
                val n = map["maxLength"] as? Number ?: return null
                parseExactLong(n)?.toInt() ?: return null
            }
            if (rawType == "STRING" && maxLength !in 1..MAX_SCRIPT_STRING_ARG_LENGTH) return null
            val minValue = if (!map.containsKey("minValue") || map["minValue"] == null) {
                null
            } else {
                val n = map["minValue"] as? Number ?: return null
                parseExactLong(n) ?: return null
            }
            val maxValue = if (!map.containsKey("maxValue") || map["maxValue"] == null) {
                null
            } else {
                val n = map["maxValue"] as? Number ?: return null
                parseExactLong(n) ?: return null
            }
            if (rawType == "INT" && minValue != null && maxValue != null && minValue > maxValue) return null
            normalized += linkedMapOf<String, Any?>(
                "name" to name,
                "type" to rawType,
                "required" to required,
                "maxLength" to maxLength,
                "minValue" to minValue,
                "maxValue" to maxValue,
            )
        }
        return normalized
    }

    private fun sanitizeScriptArgSpecOutput(raw: Any?): Map<String, Any?>? {
        val map = raw as? Map<*, *> ?: return null
        val name = (map["name"] as? String)?.takeIf { SCRIPT_ARG_NAME_PATTERN.matches(it) } ?: return null
        val type = (map["type"] as? String)?.trim()?.uppercase(Locale.ROOT)?.takeIf { it in SCRIPT_ARG_TYPES }
            ?: return null
        val required = map["required"] != false
        val maxLength = (map["max_length"] as? Number)?.let(::parseExactLong)?.toInt()
            ?.coerceIn(1, MAX_SCRIPT_STRING_ARG_LENGTH) ?: 128
        val minValue = (map["min_value"] as? Number)?.let(::parseExactLong)
        val maxValue = (map["max_value"] as? Number)?.let(::parseExactLong)
        return linkedMapOf<String, Any?>(
            "name" to name,
            "type" to type,
            "required" to required,
            "max_length" to maxLength,
            "min_value" to minValue,
            "max_value" to maxValue,
        )
    }

    private fun isValidScriptRelativePath(rawPath: String): Boolean {
        if (rawPath.isBlank() || rawPath.indexOf('\u0000') >= 0 || rawPath.any { it.code < 0x20 || it.code == 0x7F }) {
            return false
        }
        if (rawPath.contains(':') || rawPath.contains('\\') || rawPath.startsWith('/')) return false
        val segments = rawPath.split('/')
        if (segments.size < 2 || segments[0] != "scripts") return false
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
        if (segments.size == 2 && (segments[1] == ".registry.json" || segments[1].startsWith(".registry."))) {
            return false
        }
        return true
    }

    private fun sanitizeHost(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (SAFE_HOST_PATTERN.matches(trimmed)) return trimmed
        val parsed = runCatching {
            URI(if (trimmed.contains("://")) trimmed else "https://$trimmed")
        }.getOrNull() ?: return ""
        val host = parsed.host?.takeIf(String::isNotBlank) ?: return ""
        return if (parsed.port >= 0) "$host:${parsed.port}" else host
    }

    private fun sanitizeErrorCode(raw: String?, fallback: String): String = raw
        ?.trim()
        ?.lowercase(Locale.ROOT)
        ?.filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }
        ?.take(64)
        ?.takeIf(String::isNotEmpty)
        ?: fallback

    private fun reminderResultResponse(result: Map<String, Any?>): ConsoleResponse {
        if (result["ok"] == true) {
            val sanitized = LinkedHashMap<String, Any?>(sanitizeReminderMap(result))
            sanitized["ok"] = true
            return jsonResponse(200, sanitized)
        }
        val rawError = (result["error"] as? String) ?: (result["error_type"] as? String)
        val code = sanitizeReminderErrorCode(rawError)
        val status = when (code) {
            "not_found" -> 404
            "reconciliation_required", "invalid_state", "reminder_limit" -> 409
            "storage_unavailable", "reminders_unavailable" -> 503
            "invalid_title", "invalid_zone", "invalid_repeat", "past_due_time", "invalid_snooze",
            "bad_value", "bad_type", "bad_request" -> 400
            else -> 409
        }
        val payload = linkedMapOf<String, Any?>("ok" to false, "error" to code)
        if (code == "reconciliation_required" && result["reconciliation_persisted"] is Boolean) {
            payload["reconciliation_persisted"] = result["reconciliation_persisted"]
        }
        return jsonResponse(status, payload)
    }

    private fun sanitizeReminderErrorCode(raw: String?): String = raw
        ?.trim()
        ?.lowercase(Locale.ROOT)
        ?.filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }
        ?.take(64)
        ?.takeIf(String::isNotEmpty)
        ?: "reminder_rejected"

    private fun sanitizeReminderMap(source: Map<*, *>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((key, value) in source) {
            val name = key?.toString() ?: continue
            if (name in SENSITIVE_REMINDER_KEYS) continue
            out[name] = sanitizeReminderValue(value)
        }
        return out
    }

    private fun sanitizeReminderValue(value: Any?): Any? = when (value) {
        is Map<*, *> -> sanitizeReminderMap(value)
        is List<*> -> value.map(::sanitizeReminderValue)
        else -> value
    }

    private fun evidenceSnapshot(request: ConsoleRequest): ConsoleResponse {
        if (!isAllowedControlOrigin(request)) return errorJson(403, "forbidden_origin")
        val rawSessionId = request.queryParam("sessionId")
        val sessionId = if (rawSessionId == null) {
            null
        } else {
            val trimmed = rawSessionId.trim()
            if (!isValidEvidenceSessionId(trimmed)) return errorJson(400, "bad_value", "sessionId")
            trimmed
        }
        val port = evidence ?: return errorJson(503, "evidence_unavailable")
        val raw = port.snapshot(sessionId)
        if (raw["ok"] == false) {
            val code = sanitizeErrorCode(raw["error"] as? String, fallback = "evidence_unavailable")
            val status = when (code) {
                "evidence_unavailable", "runtime_unavailable", "storage_unavailable", "unavailable" -> 503
                "session_not_found", "not_found" -> 404
                "bad_value", "bad_type" -> 400
                else -> 409
            }
            return errorJson(status, code)
        }
        val sourceMode = (raw["source_mode"] as? String)
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it in EVIDENCE_SOURCE_MODES }
            ?: "standard"
        val receiptCursorPresent = raw["receipt_cursor_present"] == true
        // No independent external verifier is wired into Console today; cursor existence must
        // never be surfaced as independent verification even if an upstream map says true.
        val verifiedIndependently = false
        val rawSummary = raw["outcome_summary"] as? Map<*, *>
        val outcomeSummary = LinkedHashMap<String, Any?>(EVIDENCE_SUMMARY_KEYS.size)
        for (key in EVIDENCE_SUMMARY_KEYS) {
            outcomeSummary[key] = nonNegativeEvidenceCount(rawSummary?.get(key))
        }
        val recentInvocations = (raw["recent_invocations"] as? List<*>).orEmpty()
            .asSequence()
            .mapNotNull(::sanitizeEvidenceInvocation)
            .take(MAX_EVIDENCE_INVOCATIONS)
            .toList()
        val limitations = LinkedHashSet<String>()
        for (entry in (raw["limitations"] as? List<*>).orEmpty()) {
            val code = (entry as? String)?.trim()?.lowercase(Locale.ROOT) ?: continue
            if (EVIDENCE_LIMITATION_PATTERN.matches(code) && limitations.size < MAX_EVIDENCE_LIMITATIONS) {
                limitations += code
            }
        }
        // Always include core honesty boundaries even if a custom port omitted them.
        if (limitations.size < MAX_EVIDENCE_LIMITATIONS) {
            limitations += "cursor_existence_is_not_independent_verification"
        }
        if (limitations.size < MAX_EVIDENCE_LIMITATIONS) {
            limitations += "no_cross_process_replay_enabled"
        }
        val resolvedSessionId = sessionId ?: (raw["session_id"] as? String)
            ?.trim()
            ?.takeIf(::isValidEvidenceSessionId)
        return jsonResponse(
            200,
            linkedMapOf<String, Any?>(
                "ok" to true,
                "session_id" to resolvedSessionId,
                "source_mode" to sourceMode,
                "receipt_cursor_present" to receiptCursorPresent,
                "verified_independently" to verifiedIndependently,
                "active_run_count" to nonNegativeEvidenceCount(raw["active_run_count"]),
                "waiting_approval_count" to nonNegativeEvidenceCount(raw["waiting_approval_count"]),
                "unresolved_unknown_count" to nonNegativeEvidenceCount(raw["unresolved_unknown_count"]),
                "outcome_summary" to outcomeSummary,
                "recent_invocations" to recentInvocations,
                "limitations" to limitations.toList(),
            ),
        )
    }

    private fun isValidEvidenceSessionId(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > MAX_TASK_ID_CHARS) return false
        if (raw == "." || raw.contains("..") || raw.contains('/') || raw.contains('\\')) return false
        return EVIDENCE_SESSION_ID_PATTERN.matches(raw)
    }

    private fun nonNegativeEvidenceCount(value: Any?): Int {
        val parsed = (value as? Number)?.let(::parseExactLong) ?: return 0
        return parsed.coerceIn(0L, MAX_EVIDENCE_COUNT.toLong()).toInt()
    }

    private fun sanitizeEvidenceInvocation(raw: Any?): Map<String, Any?>? {
        val map = raw as? Map<*, *> ?: return null
        val toolName = (map["tool_name"] as? String)?.let(::sanitizeToolName)?.takeIf(String::isNotEmpty)
            ?: return null
        val stage = (map["stage"] as? String)?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it in EVIDENCE_OUTCOME_STAGES }
            ?: "unknown"
        val verified = map["verified"] == true
        val reason = (map["reason"] as? String)?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it in SAFE_EVIDENCE_REASONS }
            ?: "unclassified"
        val status = (map["status"] as? String)?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it in SAFE_EVIDENCE_STATUSES }
            ?: stage
        return linkedMapOf<String, Any?>(
            "tool_name" to toolName,
            "stage" to stage,
            "verified" to verified,
            "reason" to reason,
            "status" to status,
        )
    }

    private fun listMemory(): ConsoleResponse {
        val port = memory ?: return errorJson(503, "memory_unavailable")
        val entries = port.list().map { it.toJsonMap() }
        return jsonResponse(200, linkedMapOf<String, Any?>("ok" to true, "entries" to entries))
    }

    /** 只返回 [ConsoleTaskSummary] 明确允许的元数据字段。 */
    private fun listTasks(): ConsoleResponse {
        val port = tasks ?: return errorJson(503, "tasks_unavailable")
        return ConsoleResponse.json(200, buildTasksJson(port))
    }

    private fun streamTasks(): ConsoleResponse {
        val port = tasks ?: return errorJson(503, "tasks_unavailable")
        val stream = TaskEventStream(
            port = port,
            renderPayload = { buildTasksJson(port) },
            heartbeatMs = SSE_HEARTBEAT_MS,
        )
        return ConsoleResponse.stream(200, ConsoleResponse.SSE_CONTENT_TYPE, stream)
    }

    private fun buildTasksJson(port: ConsoleTaskPort): String {
        val normalized = port.list().mapNotNull { task ->
            val id = sanitizeTaskId(task.id)
            if (id.isEmpty()) return@mapNotNull null
            val status = task.status.trim().uppercase(Locale.ROOT).takeIf { it in TASK_STATUSES } ?: "UNKNOWN"
            task.copy(id = id, status = status, runId = task.runId?.let(::sanitizeRunId))
        }
        // A new run in an older session must not disappear behind the history limit.
        val rows = normalized.sortedBy { task ->
            when {
                task.status == "WAITING_APPROVAL" -> 0
                task.status == "RUNNING" -> 1
                task.active -> 2
                else -> 3
            }
        }.take(MAX_TASKS).map { task ->
            val status = task.status
            linkedMapOf<String, Any?>(
                "id" to task.id,
                "status" to status,
                "running" to (status == "RUNNING" || status == "WAITING_APPROVAL"),
                "waitingApproval" to (status == "WAITING_APPROVAL"),
                "activeToolCount" to task.activeToolCount.coerceIn(0, MAX_TASK_COUNTER),
                "completedToolCount" to task.completedToolCount.coerceIn(0, MAX_TASK_COUNTER),
                "createdAtMs" to task.createdAtMs.coerceAtLeast(0L),
                "active" to task.active,
                "harnessState" to sanitizeHarnessState(task.harnessState),
                "checkpointRecoveryState" to sanitizeCheckpointState(task.checkpointRecoveryState),
                "verifierState" to sanitizeVerifierState(task.verifierState),
            ).apply {
                task.receiptOutcome?.trim()?.uppercase(Locale.ROOT)?.takeIf { it in RECEIPT_OUTCOMES }
                    ?.let { put("receiptOutcome", it) }
                task.runId?.let(::sanitizeRunId)?.takeIf(String::isNotEmpty)?.let { put("runId", it) }
                task.harnessEventCount?.let { count ->
                    put("harnessEventCount", count.coerceIn(0, MAX_HARNESS_EVENT_COUNT))
                    put("harnessEventsTruncated", task.harnessEventsTruncated == true || count > MAX_HARNESS_EVENT_COUNT)
                }
                task.latestSafeHarnessEvent?.let(::safeHarnessEventMap)?.let { put("latestSafeHarnessEvent", it) }
                task.receiptCursorPresent?.let { put("receiptCursorPresent", it) }
                val toolNames = task.activeToolNames
                    .asSequence()
                    .map(::sanitizeToolName)
                    .filter(String::isNotEmpty)
                    .distinct()
                    .take(MAX_ACTIVE_TOOL_NAMES)
                    .toList()
                if (toolNames.isNotEmpty()) put("activeToolNames", toolNames)
                task.loopPhase
                    ?.let(::sanitizeLoopPhase)
                    ?.takeIf(String::isNotEmpty)
                    ?.let { put("loopPhase", it) }
                if (status == "WAITING_APPROVAL") {
                    task.approvalRequestId
                        ?.let(::sanitizeRequestId)
                        ?.takeIf(String::isNotEmpty)
                        ?.let { put("approvalRequestId", it) }
                    task.approvalToolName
                        ?.let(::sanitizeToolName)
                        ?.takeIf(String::isNotEmpty)
                        ?.let { put("approvalToolName", it) }
                    task.approvalRememberable?.let { put("approvalRememberable", it) }
                }
            }
        }
        return ConsoleJson.write(
            linkedMapOf<String, Any?>(
                "ok" to true,
                "total" to normalized.size,
                "truncated" to (normalized.size > MAX_TASKS),
                "tasks" to rows,
            ),
        )
    }

    private fun controlStart(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val requestId = validRequestId(parsed["requestId"])
            ?: return errorJson(400, "bad_value", "requestId")
        val rawPrompt = parsed["prompt"]
        if (rawPrompt !is String) return errorJson(400, "bad_type", "prompt")
        if (rawPrompt.trim().isEmpty() || rawPrompt.length > MAX_CONTROL_PROMPT_CHARS) {
            return errorJson(400, "bad_value", "prompt")
        }
        val sessionId = if (parsed.containsKey("sessionId") && parsed["sessionId"] != null) {
            validSessionId(parsed["sessionId"]) ?: return errorJson(400, "bad_value", "sessionId")
        } else {
            null
        }
        val port = taskControl ?: return errorJson(503, "task_control_unavailable")
        val payloadHash = controlPayloadHash(
            "start",
            sessionId.orEmpty(),
            rawPrompt,
        )
        return executeIdempotentControl(requestId, payloadHash) {
            port.start(sessionId, rawPrompt, requestId)
        }
    }

    private fun controlStop(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val requestId = validRequestId(parsed["requestId"])
            ?: return errorJson(400, "bad_value", "requestId")
        val sessionId = validSessionId(parsed["sessionId"])
            ?: return errorJson(400, "bad_value", "sessionId")
        val port = taskControl ?: return errorJson(503, "task_control_unavailable")
        val payloadHash = controlPayloadHash("stop", sessionId)
        return executeIdempotentControl(requestId, payloadHash) {
            port.stop(sessionId, requestId)
        }
    }

    private fun controlApprove(request: ConsoleRequest): ConsoleResponse {
        val parsed = parseControlRequest(request) ?: return controlPreflightError(request)
        val requestId = validRequestId(parsed["requestId"])
            ?: return errorJson(400, "bad_value", "requestId")
        val sessionId = validSessionId(parsed["sessionId"])
            ?: return errorJson(400, "bad_value", "sessionId")
        val approvalRequestId = validRequestId(parsed["approvalRequestId"])
            ?: return errorJson(400, "bad_value", "approvalRequestId")
        val rawDecision = (parsed["decision"] as? String)?.trim()?.uppercase(Locale.ROOT)
        val decision = rawDecision?.let { name ->
            ConsoleApprovalDecision.entries.firstOrNull { it.name == name }
        } ?: return jsonResponse(
            400,
            linkedMapOf<String, Any?>(
                "ok" to false,
                "error" to "bad_value",
                "field" to "decision",
                "allowed" to ConsoleApprovalDecision.entries.map { it.name },
            ),
        )
        val port = taskControl ?: return errorJson(503, "task_control_unavailable")
        val payloadHash = controlPayloadHash("approve", sessionId, approvalRequestId, decision.name)
        return executeIdempotentControl(requestId, payloadHash) {
            port.approve(sessionId, approvalRequestId, decision, requestId)
        }
    }

    private fun controlPreflightError(request: ConsoleRequest): ConsoleResponse {
        if (!isAllowedControlOrigin(request)) return errorJson(403, "forbidden_origin")
        if (request.bodyTooLarge || request.bodyBytes > MAX_BODY_BYTES) return errorJson(413, "body_too_large")
        return errorJson(400, "bad_json")
    }

    private fun parseControlRequest(request: ConsoleRequest): Map<String, Any?>? {
        if (!isAllowedControlOrigin(request)) return null
        if (request.bodyTooLarge || request.bodyBytes > MAX_BODY_BYTES) return null
        val body = request.body
        if (body.isNullOrBlank()) return null
        return ConsoleJson.parseObject(body)
    }

    private fun executeIdempotentControl(
        requestId: String,
        payloadHash: String,
        invoke: () -> ConsoleControlResult,
    ): ConsoleResponse {
        val nowMs = clock()
        when (val reservation = idempotency.begin(requestId, payloadHash, nowMs)) {
            is ConsoleIdempotencyCache.Reservation.Replay -> {
                return ConsoleResponse.bytes(reservation.status, reservation.body, ConsoleResponse.JSON_CONTENT_TYPE)
            }
            ConsoleIdempotencyCache.Reservation.Conflict -> return errorJson(409, "idempotency_conflict")
            ConsoleIdempotencyCache.Reservation.InProgress -> return errorJson(409, "idempotency_in_progress")
            ConsoleIdempotencyCache.Reservation.Proceed -> Unit
        }
        var cached = false
        var finalStatus = 500
        var finalBody = ByteArray(0)
        try {
            val result = invoke()
            val status = if (result.ok) 200 else result.status.coerceIn(400, 599)
            val payload = if (result.ok) {
                linkedMapOf<String, Any?>(
                    "ok" to true,
                    "requestId" to requestId,
                ).apply {
                    result.sessionId?.let(::sanitizeTaskId)?.takeIf(String::isNotEmpty)?.let { put("sessionId", it) }
                }
            } else {
                linkedMapOf<String, Any?>(
                    "ok" to false,
                    "error" to (result.error?.takeIf(String::isNotBlank) ?: "control_rejected"),
                    "requestId" to requestId,
                ).apply {
                    result.sessionId?.let(::sanitizeTaskId)?.takeIf(String::isNotEmpty)?.let { put("sessionId", it) }
                }
            }
            finalStatus = status
            finalBody = ConsoleJson.write(payload).toByteArray(StandardCharsets.UTF_8)
            cached = status < 500
            return ConsoleResponse.bytes(finalStatus, finalBody, ConsoleResponse.JSON_CONTENT_TYPE)
        } finally {
            idempotency.complete(requestId, payloadHash, finalStatus, finalBody, clock(), cached)
        }
    }

    private fun isAllowedControlOrigin(request: ConsoleRequest): Boolean {
        val fetchSite = request.header("Sec-Fetch-Site")?.trim()?.lowercase(Locale.ROOT)
        if (fetchSite == "cross-site") return false
        val originRaw = request.header("Origin")?.trim()
        if (originRaw.isNullOrEmpty()) return true
        if (originRaw.equals("null", ignoreCase = true)) return false
        val origin = parseOrigin(originRaw) ?: return false
        val hostRaw = request.header("Host")?.trim().orEmpty()
        if (hostRaw.isEmpty()) return false
        val host = parseHostHeader(hostRaw, defaultPort = if (origin.scheme == "https") 443 else 80) ?: return false
        // ConsoleServer serves plain HTTP only; require matching http scheme and host[:port].
        if (origin.scheme != "http") return false
        return origin.host.equals(host.host, ignoreCase = true) && origin.port == host.port
    }

    private data class ParsedOrigin(val scheme: String, val host: String, val port: Int)
    private data class ParsedHost(val host: String, val port: Int)

    private fun parseOrigin(raw: String): ParsedOrigin? {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val path = uri.rawPath
        if (!path.isNullOrEmpty() && path != "/") return null
        val host = uri.host?.takeIf(String::isNotBlank) ?: return null
        val defaultPort = if (scheme == "https") 443 else 80
        val port = if (uri.port >= 0) uri.port else defaultPort
        if (port !in 1..65535) return null
        return ParsedOrigin(scheme, host, port)
    }

    private fun parseHostHeader(raw: String, defaultPort: Int): ParsedHost? {
        if (raw.any { it.isWhitespace() || it == '/' || it == '@' || it == '\\' }) return null
        val host: String
        val portText: String?
        if (raw.startsWith("[")) {
            val closeIdx = raw.indexOf(']')
            if (closeIdx <= 1) return null
            host = raw.substring(0, closeIdx + 1)
            val rest = raw.substring(closeIdx + 1)
            portText = when {
                rest.isEmpty() -> null
                rest.startsWith(":") -> rest.substring(1)
                else -> return null
            }
        } else {
            val colonIdx = raw.lastIndexOf(':')
            if (colonIdx >= 0 && raw.indexOf(':') == colonIdx) {
                host = raw.substring(0, colonIdx)
                portText = raw.substring(colonIdx + 1)
            } else if (colonIdx < 0) {
                host = raw
                portText = null
            } else {
                return null
            }
        }
        if (host.isBlank()) return null
        val port = if (portText == null) {
            defaultPort
        } else {
            if (portText.isEmpty() || !portText.all { it in '0'..'9' }) return null
            portText.toIntOrNull() ?: return null
        }
        if (port !in 1..65535) return null
        return ParsedHost(host, port)
    }

    private fun validRequestId(value: Any?): String? {
        val raw = value as? String ?: return null
        if (raw.length !in 1..MAX_REQUEST_ID_CHARS) return null
        return if (raw.all(::isSafeIdChar)) raw else null
    }

    private fun validSessionId(value: Any?): String? {
        val raw = value as? String ?: return null
        if (raw.trim().isEmpty() || raw.length !in 1..MAX_TASK_ID_CHARS) return null
        return if (raw.all { it.code >= 0x20 && it.code != 0x7f }) raw else null
    }

    private fun sanitizeRequestId(raw: String): String = raw.trim()
        .filter(::isSafeIdChar)
        .take(MAX_REQUEST_ID_CHARS)

    private fun isSafeIdChar(ch: Char): Boolean =
        ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "_.:-"

    private fun controlPayloadHash(vararg parts: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) {
            val header = "${part.length}:".toByteArray(StandardCharsets.UTF_8)
            digest.update(header)
            digest.update(part.toByteArray(StandardCharsets.UTF_8))
            digest.update('\n'.code.toByte())
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun sanitizeTaskId(raw: String): String = buildString(minOf(raw.length, MAX_TASK_ID_CHARS)) {
        for (char in raw) {
            if (char.code >= 0x20 && char.code != 0x7f && length < MAX_TASK_ID_CHARS) append(char)
        }
    }.trim()

    private fun sanitizeRunId(raw: String): String = raw.trim()
        .filter { it.isLetterOrDigit() || it in "_.:-" }
        .take(MAX_RUN_ID_CHARS)

    private fun sanitizeHarnessState(raw: String): String = raw.trim().uppercase(Locale.ROOT)
        .takeIf { it in HARNESS_STATES } ?: "UNAVAILABLE"

    private fun sanitizeCheckpointState(raw: String): String = raw.trim().uppercase(Locale.ROOT)
        .takeIf { it in CHECKPOINT_STATES } ?: "UNAVAILABLE"

    private fun sanitizeVerifierState(raw: String): String = raw.trim().uppercase(Locale.ROOT)
        .takeIf { it in VERIFIER_STATES } ?: "UNAVAILABLE"

    private fun safeHarnessEventMap(event: ConsoleSafeHarnessEvent): Map<String, Any?>? {
        val kind = event.kind.trim().uppercase(Locale.ROOT).takeIf { it in HARNESS_EVENT_KINDS } ?: return null
        if (event.sequence <= 0L) return null
        val outcome = event.toolOutcome?.trim()?.uppercase(Locale.ROOT)?.takeIf { it in RECEIPT_OUTCOMES }
        return linkedMapOf<String, Any?>(
            "kind" to kind,
            "sequence" to event.sequence,
            "durable" to event.durable,
            "terminal" to event.terminal,
        ).apply {
            if (outcome != null) put("toolOutcome", outcome)
        }
    }

    private fun sanitizeEvidenceCode(raw: String): String = raw.trim()
        .uppercase(Locale.ROOT)
        .filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
        .take(MAX_EVIDENCE_CODE_CHARS)

    private fun sanitizeToolName(raw: String): String = raw.trim()
        .filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' || it == ':' }
        .take(MAX_TOOL_NAME_CHARS)

    private fun sanitizeLoopPhase(raw: String): String = raw.trim()
        .uppercase(Locale.ROOT)
        .filter { it.isLetterOrDigit() || it == '_' }
        .take(MAX_LOOP_PHASE_CHARS)

    private fun upsertMemory(request: ConsoleRequest): ConsoleResponse {
        if (request.bodyTooLarge || request.bodyBytes > MAX_BODY_BYTES) return errorJson(413, "body_too_large")
        val body = request.body
        if (body.isNullOrBlank()) return errorJson(400, "bad_json")
        val parsed = ConsoleJson.parseObject(body) ?: return errorJson(400, "bad_json")
        val port = memory ?: return errorJson(503, "memory_unavailable")

        val id = (parsed["id"] as? String)?.trim().orEmpty()
        val content = (parsed["content"] as? String)?.trim().orEmpty()
        if (content.isEmpty()) return errorJson(400, "bad_request", "content")

        if (id.isNotEmpty()) {
            if (!port.update(id, content)) {
                return if (port.list().any { it.id == id }) errorJson(400, "memory_rejected", "content")
                else errorJson(404, "not_found")
            }
            val updated = port.list().firstOrNull { it.id == id } ?: MemoryEntry(id = id, content = content)
            return jsonResponse(200, linkedMapOf<String, Any?>("ok" to true, "entry" to updated.toJsonMap()))
        }

        val created = port.add(content) ?: return errorJson(400, "memory_rejected", "content")
        return jsonResponse(200, linkedMapOf<String, Any?>("ok" to true, "entry" to created.toJsonMap()))
    }

    private fun deleteMemory(path: String, request: ConsoleRequest): ConsoleResponse {
        if (request.bodyTooLarge || request.bodyBytes > MAX_BODY_BYTES) return errorJson(413, "body_too_large")
        val port = memory ?: return errorJson(503, "memory_unavailable")
        val fromPath = if (path.startsWith("/api/memory/")) path.removePrefix("/api/memory/").trim() else ""
        val fromQuery = request.queryParam("id")?.trim().orEmpty()
        val fromBody = request.body
            ?.takeIf { it.isNotBlank() }
            ?.let { ConsoleJson.parseObject(it)?.get("id") as? String }
            ?.trim()
            .orEmpty()
        val id = fromPath.ifEmpty { fromQuery.ifEmpty { fromBody } }
        if (id.isEmpty()) return errorJson(400, "bad_request", "id")
        if (!port.delete(id)) return errorJson(404, "not_found")
        return jsonResponse(200, linkedMapOf<String, Any?>("ok" to true, "deleted" to true, "id" to id))
    }

    private fun submitDraftImage(request: ConsoleRequest): ConsoleResponse {
        if (request.bodyTooLarge || request.bodyBytes > MAX_DRAFT_IMAGE_BODY_BYTES) {
            return errorJson(413, "body_too_large")
        }
        val body = request.body
        if (body.isNullOrBlank()) return errorJson(400, "bad_json")
        val parsed = ConsoleJson.parseObject(body) ?: return errorJson(400, "bad_json")

        val rawImages = (parsed["images"] as? List<*>) ?: (parsed["imageDataUrls"] as? List<*>)
            ?: return errorJson(400, "bad_type", "images")
        if (rawImages.isEmpty()) return errorJson(400, "bad_value", "images")
        if (rawImages.size > MAX_DRAFT_IMAGES) return errorJson(400, "too_many_images", "images")

        val images = ArrayList<String>(rawImages.size)
        for (item in rawImages) {
            val url = (item as? String)?.trim().orEmpty()
            if (!isValidImageDataUrl(url)) return errorJson(400, "bad_value", "images")
            images += url
        }
        val prompt = (parsed["prompt"] as? String)?.trim().orEmpty()
        val packet = ConsoleChatInbox.submit(PhoneDraftPacket(imageDataUrls = images, prompt = prompt))
        return jsonResponse(
            200,
            linkedMapOf<String, Any?>(
                "ok" to true,
                "id" to packet.id,
                "count" to packet.imageDataUrls.size,
            ),
        )
    }

    private fun isValidImageDataUrl(url: String): Boolean {
        if (!url.startsWith("data:image/", ignoreCase = true)) return false
        val markerIdx = url.indexOf(";base64,", ignoreCase = true)
        if (markerIdx <= "data:image/".length) return false
        return url.substring(markerIdx + ";base64,".length).isNotBlank()
    }

    private fun MemoryEntry.toJsonMap(): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "content" to content,
        "index" to index,
        "createdAt" to createdAt,
        "updatedAt" to updatedAt,
    )

    private fun serveStatic(path: String): ConsoleResponse {
        val name = when (path) {
            "/", "/index.html" -> "index.html"
            "/app.js" -> "app.js"
            "/app.css" -> "app.css"
            "/manifest.webmanifest" -> "manifest.webmanifest"
            "/pc-files.html" -> "pc-files.html"
            "/pc-files.js" -> "pc-files.js"
            "/bridge.py" -> "bridge.py"
            "/bridge.ps1" -> "bridge.ps1"
            else -> return errorJson(404, "not_found")
        }
        val payload = runCatching { assets(name) }.getOrNull() ?: return errorJson(404, "not_found")
        return ConsoleResponse.bytes(200, payload, STATIC_RESOURCES[name] ?: "application/octet-stream")
    }

    private fun errorJson(status: Int, error: String, field: String? = null): ConsoleResponse {
        val payload = linkedMapOf<String, Any?>("ok" to false, "error" to error)
        if (field != null) payload["field"] = field
        return jsonResponse(status, payload)
    }

    private fun jsonResponse(status: Int, payload: Map<String, Any?>): ConsoleResponse =
        ConsoleResponse.json(status, ConsoleJson.write(payload))

    companion object {
        const val APP_NAME = "KRONO"
        const val API_VERSION = 1
        const val HEALTHZ_PATH = "/healthz"
        const val MAX_BODY_BYTES = 64 * 1024
        const val MAX_DRAFT_IMAGE_BODY_BYTES = 2 * 1024 * 1024
        private const val MAX_DRAFT_IMAGES = 4
        const val MAX_TASKS = 50
        const val MAX_TASK_ID_CHARS = 64
        const val MAX_RUN_ID_CHARS = 64
        const val MAX_REQUEST_ID_CHARS = 64
        const val MAX_CONTROL_PROMPT_CHARS = 4096
        const val MAX_REMINDER_TITLE_CHARS = 120
        const val MAX_REMINDER_ID_CHARS = 128
        const val MAX_REMINDER_ZONE_CHARS = 64
        const val MAX_REMINDER_DEDUPE_KEY_CHARS = 128
        const val MIN_REMINDER_SNOOZE_MS = 60_000L
        const val MAX_REMINDER_SNOOZE_MS = 86_400_000L
        private val REMINDER_REPEATS = setOf("once", "daily", "weekdays", "weekly")
        private val LIST_STORES = setOf("personal", "plan")
        private val PERSONAL_LIST_BUCKETS = setOf("todo", "shopping", "notes", "expenses")
        private val LIST_ACTIONS = setOf(
            "add", "complete", "reopen", "remove", "merge_duplicates", "search", "summary",
        )
        private const val MAX_LIST_TEXT_CHARS = 240
        private const val MAX_LIST_QUERY_CHARS = 120
        private val LIST_AMOUNT_PATTERN = Regex("^[0-9]{1,8}([.][0-9]{1,2})?$")
        const val MAX_REVIEW_PROMPT_CHARS = 2_000
        private const val MAX_REVIEW_ROUNDS = 3
        private const val MAX_REVIEW_CALLS = 28
        private const val MAX_REVIEW_RETRIES = 3
        private const val MAX_REVIEW_LABEL_CHARS = 72
        private const val MAX_REVIEW_MODEL_CHARS = 200
        private const val MAX_REVIEW_TITLE_CHARS = 128
        private const val MAX_REVIEW_REPORT_CHARS = 4_000
        const val DEFAULT_SCRIPT_TIMEOUT_MS = 5_000L
        const val MIN_SCRIPT_TIMEOUT_MS = 500L
        const val MAX_SCRIPT_TIMEOUT_MS = 30_000L
        private const val MAX_SCRIPT_DESCRIPTION_CHARS = 256
        private const val MAX_SCRIPT_ARGS = 16
        private const val MAX_SCRIPT_STRING_ARG_LENGTH = 4_096
        private const val MAX_SCRIPT_OUTPUT_CHARS = 16 * 1024
        private const val MAX_SAFE_JSON_INT = 9_007_199_254_740_991.0
        private val REVIEW_PROFILE_ID_PATTERN = Regex("^[a-zA-Z0-9_-]{1,64}$")
        private val SAFE_HOST_PATTERN = Regex("^[a-zA-Z0-9._:\\[\\]-]{1,255}$")
        private val SCRIPT_ID_PATTERN = Regex("^[a-z][a-z0-9_-]{1,39}$")
        private val SCRIPT_ARG_NAME_PATTERN = Regex("^[a-zA-Z_][a-zA-Z0-9_]{0,31}$")
        private val SCRIPT_ARG_TYPES = setOf("STRING", "INT", "BOOLEAN")
        private val SCRIPT_RECEIPT_STATUSES = setOf("completed", "failed", "timed_out")
        private val SENSITIVE_REMINDER_KEYS = setOf(
            "dedupeKey", "dedupe_key", "operationKey", "operation_key", "reconciliation_key",
        )
        const val SSE_HEARTBEAT_MS = 15_000L
        private const val MAX_TASK_COUNTER = 99
        private const val MAX_HARNESS_EVENT_COUNT = 4096
        private const val MAX_EVIDENCE_CODE_CHARS = 64
        private const val MAX_TOOL_NAME_CHARS = 64
        private const val MAX_LOOP_PHASE_CHARS = 32
        private const val MAX_ACTIVE_TOOL_NAMES = 4

        const val MAX_EVIDENCE_INVOCATIONS = 20
        private const val MAX_EVIDENCE_LIMITATIONS = 12
        private const val MAX_EVIDENCE_COUNT = 1_000_000
        private val EVIDENCE_SESSION_ID_PATTERN = Regex("^[A-Za-z0-9_.:-]{1,64}$")
        private val EVIDENCE_LIMITATION_PATTERN = Regex("^[a-z0-9_]{1,64}$")
        private val EVIDENCE_SOURCE_MODES = setOf("standard", "detached")
        private val EVIDENCE_OUTCOME_STAGES = setOf(
            "requested", "opened", "accepted", "succeeded", "failed", "unsupported", "unknown",
        )
        private val EVIDENCE_SUMMARY_KEYS = listOf(
            "requested", "opened", "accepted", "succeeded", "failed", "unsupported", "unknown",
            "total_count", "verified_count", "unverified_count",
        )
        private val SAFE_EVIDENCE_STATUSES = setOf(
            "requested", "opened", "accepted", "succeeded", "failed", "unsupported", "unknown",
            "reported_ok", "declined", "not_run", "needs_user_confirmation", "unresolved", "tool_error",
        )
        private val SAFE_EVIDENCE_REASONS = setOf(
            "empty_output", "binary_or_invalid_output", "truncated_preview", "invalid_json",
            "unknown_outcome", "unsupported", "wifi_only", "http_error", "timed_out", "timeout",
            "unsafe_url", "missed", "missed_no_permission", "needs_user_confirmation",
            "calendar_opened_without_date", "requested", "opened", "accepted", "partial_output",
            "running", "not_run", "time_only_weather_unavailable", "reconciliation_required",
            "reminder_status_ok", "unverified_receipt", "notification_permission_denied",
            "reminder_cancelled", "reminder_paused", "delivery_not_guaranteed", "reminder_fired",
            "reminder_unscheduled", "reminder_paused_state", "reminder_inexact",
            "reminder_exact_scheduled", "reminder_unverified", "reminder_list_ok", "reminder_ok",
            "missing_status", "unrecognized_status", "explicitly_verified", "unverified_ui_launch",
            "ui_launch_unverified", "intent_dispatched_unverified", "unverified_request",
            "interrupted", "output_truncated", "job_completed", "job_state_unknown",
            "invalid_ok_field", "ok_false", "missing_exit_code", "invalid_exit_code",
            "non_zero_exit", "exit_zero", "status_success", "clipboard_written",
            "clipboard_not_copied", "clipboard_unverified", "no_results", "empty_snippet",
            "source_truncated", "local_search_fallback", "web_ok", "queued", "enqueued",
            "pending", "notifications_not_ready", "delivered", "fired", "posted", "sent",
            "notification_unverified", "tool_result_unknown", "tool_audit_unavailable",
            "alarm_app_unavailable", "timer_app_unavailable", "calendar_app_unavailable",
            "hosted_search_unavailable", "ui_unavailable", "root_unavailable",
            "privilege_unavailable", "clipboard_unavailable", "memory_unavailable",
            "storage_unavailable", "mcp_disabled", "error", "failed", "rejected", "declined",
            "killed", "stopped", "cancelled", "canceled", "missing_receipt", "receipt_failed",
            "receipt_declined", "receipt_not_run", "receipt_reported_ok_unverified",
            "unresolved_invocation", "unclassified",
        )
        private val TASK_STATUSES = setOf(
            "IDLE", "RUNNING", "WAITING_APPROVAL", "COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED",
            // Forward-compatible terminal/evidence states emitted by newer runtimes. Keeping
            // them in the narrow console projection lets the UI expose recovery and receipt
            // truth without widening the session TaskStatus enum or accepting arbitrary input.
            "UNKNOWN", "NOT_RUN", "RECOVERY_REQUIRED", "VERIFIED", "UNVERIFIED", "VALIDATION_FAILED",
        )
        private val HARNESS_STATES = setOf("AVAILABLE", "NO_RUN_ID", "UNAVAILABLE")
        private val CHECKPOINT_STATES = setOf(
            "NO_CHECKPOINT", "UNAVAILABLE", "EXECUTION_IN_PROGRESS", "RECOVERY_REQUIRED",
            "WAITING_APPROVAL", "COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED",
        )
        private val VERIFIER_STATES = setOf("NOT_PRESENT", "UNAVAILABLE", "UNKNOWN", "VERIFIED", "UNVERIFIED")
        private val HARNESS_EVENT_KINDS = setOf(
            "TASK_STARTED", "MODEL_TURN_STARTED", "TOOL_REQUESTED", "TOOL_RESULT_RECORDED",
            "HANDOFF_STARTED", "HANDOFF_COMPLETED", "SNAPSHOT_SAVED", "TASK_STOPPED", "TASK_FAILED",
        )
        private val RECEIPT_OUTCOMES = setOf("REPORTED_OK", "FAILED", "DECLINED", "UNKNOWN", "NOT_RUN")

        private val BACKENDS = setOf("ROOT", "SHIZUKU", "DIRECT")

        val ACTION_NAMES: List<String> = listOf(
            "probe-privilege",
            "test-asr",
            "clear-memory",
            "refresh-models",
            "export-settings",
            "connection-test",
            "compact-now",
            "reset-settings",
            "net-diag",
        )

        val STATIC_RESOURCES: Map<String, String> = linkedMapOf(
            "index.html" to "text/html; charset=utf-8",
            "app.js" to "text/javascript; charset=utf-8",
            "app.css" to "text/css; charset=utf-8",
            "manifest.webmanifest" to "application/manifest+json; charset=utf-8",
            "pc-files.html" to "text/html; charset=utf-8",
            "pc-files.js" to "text/javascript; charset=utf-8",
            "bridge.py" to "text/x-python; charset=utf-8",
            "bridge.ps1" to "text/plain; charset=utf-8",
        )
    }
}
