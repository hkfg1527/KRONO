package com.example.myapplication.agent

import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray

/** 空转检测的判定结果：继续、先提示一次、收口停手。 */
enum class IdleSpinDecision { CONTINUE, NUDGE, STOP }

/**
 * 工具轮数策略。轮数没有上限（主人明确要求），防烧电只靠三件事：
 * 1) 取消：顶层 isCancelled 置位后循环立刻退出；
 * 2) 能量提示：连续工具轮达到 [ENERGY_HINT_AFTER_TURNS] 时注入一次"立即总结"提示，不做硬中断；
 * 3) 空转检测：连续重复同一份调用先提示、再收口，避免"无上限"退化成真死循环。
 */
object AgentLoopPolicy {
    /** 连续工具轮数的软阈值：到这里注入一次收尾提示。 */
    const val ENERGY_HINT_AFTER_TURNS = 40

    /** 同一份调用连续重复到这一轮先注入一次"别再重复"提示。 */
    const val IDLE_SPIN_NUDGE_AFTER = 3

    /** 提示之后仍然重复到这一轮才收口：这是空转，不是轮数上限。 */
    const val IDLE_SPIN_STOP_AFTER = 5

    /** 设置项可调范围：2（激进）到 8（宽容）。 */
    const val MIN_IDLE_SPIN_STOP = 2
    const val MAX_IDLE_SPIN_STOP = 8

    fun shouldInjectEnergyHint(consecutiveToolTurns: Int, alreadyInjected: Boolean): Boolean =
        !alreadyInjected && consecutiveToolTurns >= ENERGY_HINT_AFTER_TURNS

    fun energyHintText(turns: Int): String =
        "已连续执行 " + turns + " 轮工具，请立即总结当前结果并结束。"

    /**
     * 空转判定。[stopAfter] 来自设置项 idle_spin_stop_after，夹在 2..8：
     * 小于 2 会在第二次相同调用就收口（正常重试也被打断），大于 8 等于放任死循环。
     *
     * 提示轮（NUDGE）永远落在停手前两轮；最小档 stopAfter = 2 时提示轮被夹到 2、与停手轮重合，
     * 而 STOP 分支先判 —— 于是**最小档没有提示轮，第二次重复就是最后一次机会**。这是口径不是漏判，
     * 由 IdleSpinStopTest.theAggressiveStopHasNoNudgeTurnAndThatIsTheContract 钉住。
     */
    fun idleSpinDecision(
        consecutiveSameCall: Int,
        stopAfter: Int = IDLE_SPIN_STOP_AFTER,
        nudgeAfter: Int = IDLE_SPIN_NUDGE_AFTER
    ): IdleSpinDecision {
        val stop = stopAfter.coerceIn(MIN_IDLE_SPIN_STOP, MAX_IDLE_SPIN_STOP)
        // 提示永远落在停手前两轮：用户把收口调早/调晚时，提示跟着一起移动
        val nudge = if (stopAfter == IDLE_SPIN_STOP_AFTER) {
            nudgeAfter.coerceIn(2, stop)
        } else {
            (stop - (IDLE_SPIN_STOP_AFTER - IDLE_SPIN_NUDGE_AFTER)).coerceIn(2, stop)
        }
        return when {
            consecutiveSameCall >= stop -> IdleSpinDecision.STOP
            consecutiveSameCall >= nudge -> IdleSpinDecision.NUDGE
            else -> IdleSpinDecision.CONTINUE
        }
    }

    fun idleSpinText(toolName: String, repeats: Int): String =
        "同一份调用 [" + toolName + "] 已连续重复 " + repeats +
            " 次且入参完全一致，结果不会因为再调一次而变化：请立刻换策略或直接总结收尾。"

    /** 工具调用的"同一份"签名：名字与入参都相同才算同一次调用。 */
    fun signatureOf(calls: List<ToolCall>): String =
        calls.joinToString("|") { it.name + "#" + it.arguments }
}

/** 空转检测器：只追踪"连续同一份调用"，一旦换了调用立即归零。 */
class IdleSpinDetector(
    /** 空转收口阈值，来自设置项 idle_spin_stop_after。 */
    private val stopAfter: Int = AgentLoopPolicy.IDLE_SPIN_STOP_AFTER
) {
    private var lastSignature: String? = null
    private var repeats = 0

    fun observe(signature: String): IdleSpinDecision {
        if (signature == lastSignature) {
            repeats += 1
        } else {
            lastSignature = signature
            repeats = 1
        }
        return AgentLoopPolicy.idleSpinDecision(repeats, stopAfter = stopAfter)
    }

    fun reset() {
        lastSignature = null
        repeats = 0
    }
}

/** 单次任务总步数预算判定：继续或硬熔断。 */
enum class StepBudgetDecision { CONTINUE, HALT }

/**
 * 循环步数硬熔断闸门：达到或超过 [maxSteps] 时强制收口。
 */
object StepBudgetGate {
    const val DEFAULT_MAX_STEPS = 24
    const val MIN_MAX_STEPS = 1
    const val MAX_MAX_STEPS = 100
    const val ERROR_TOOL_BUDGET_EXCEEDED = "tool_budget_exceeded"
    const val ERROR_MODEL_CALL_BUDGET_EXCEEDED = "model_call_budget_exceeded"
    const val ERROR_MODEL_REPEAT_LIMIT_EXCEEDED = "model_repeat_limit_exceeded"

    fun clampMaxSteps(raw: Int): Int = raw.coerceIn(MIN_MAX_STEPS, MAX_MAX_STEPS)

    fun check(stepCount: Int, maxSteps: Int = DEFAULT_MAX_STEPS): StepBudgetDecision {
        val limit = clampMaxSteps(maxSteps)
        return if (stepCount >= limit) StepBudgetDecision.HALT else StepBudgetDecision.CONTINUE
    }

    fun haltMessage(stepCount: Int, maxSteps: Int): String =
        "已达到最大步数限制 ($stepCount/${clampMaxSteps(maxSteps)})"

    fun modelCallBudgetMessage(used: Int, limit: Int): String =
        "已达到任务模型调用上限 ($used/$limit)"
}

/**
 * 线程安全的任务调用额度计数器，供主循环、并行批次与子代理原子扣减。
 */
class TaskBudgetCounter(
    rawLimit: Int,
    minLimit: Int = StepBudgetGate.MIN_MAX_STEPS,
    maxLimit: Int = StepBudgetGate.MAX_MAX_STEPS
) {
    val limit: Int = rawLimit.coerceIn(minLimit, maxLimit)
    private val lock = Any()
    private var consumedUnits = 0
    private var reservedUnits = 0

    val used: Int get() = synchronized(lock) { consumedUnits }
    val reserved: Int get() = synchronized(lock) { reservedUnits }
    val remaining: Int get() = synchronized(lock) { (limit - consumedUnits - reservedUnits).coerceAtLeast(0) }
    val isExhausted: Boolean get() = remaining == 0

    fun tryConsume(count: Int = 1): Boolean {
        require(count > 0) { "count must be positive" }
        return synchronized(lock) {
            if (count > limit - consumedUnits - reservedUnits) false
            else {
                consumedUnits += count
                true
            }
        }
    }

    /**
     * Atomically hold capacity before starting an expensive operation. Call [TaskBudgetReservation.commit]
     * only for attempts that were actually dispatched; [TaskBudgetReservation.close] releases unused
     * capacity on failure or cancellation. A single counter instance is the shared parent/child pool.
     */
    fun reserve(count: Int = 1): TaskBudgetReservation? {
        require(count > 0) { "count must be positive" }
        val accepted = synchronized(lock) {
            if (count > limit - consumedUnits - reservedUnits) false
            else {
                reservedUnits += count
                true
            }
        }
        if (!accepted) return null
        return TaskBudgetReservation(count) { consumed ->
            synchronized(lock) {
                check(reservedUnits >= count) { "budget reservation accounting underflow" }
                reservedUnits -= count
                consumedUnits += consumed
            }
        }
    }
}

/** One-shot settlement for capacity held by [TaskBudgetCounter.reserve]. */
class TaskBudgetReservation internal constructor(
    val units: Int,
    private val settle: (consumedUnits: Int) -> Unit,
) : AutoCloseable {
    private val settled = AtomicBoolean(false)

    /** Charge only units that reached dispatch; any unconsumed reserved units are released. */
    fun commit(consumed: Int = units): Boolean {
        require(consumed in 0..units) { "consumed units must be within the reservation" }
        if (!settled.compareAndSet(false, true)) return false
        settle(consumed)
        return true
    }

    /** Release all capacity when a request failed before dispatch or was cancelled. */
    fun release(): Boolean = commit(consumed = 0)

    override fun close() {
        release()
    }
}

internal class ModelCallRejected(val errorType: String, override val message: String) : Exception(message)

/** 每次实际发送前统一检查。只留上一份请求的摘要，不保留对话、地址或凭据。 */
class ModelCallBudget(
    rawLimit: Int,
    rawRepeatLimit: Int,
    minLimit: Int = AgentPreferences.MIN_MODEL_CALL_BUDGET,
) {
    private val total = TaskBudgetCounter(
        rawLimit, minLimit, AgentPreferences.MAX_MODEL_CALL_BUDGET
    )
    private val repeatLimit = rawRepeatLimit.coerceIn(
        AgentPreferences.MIN_MODEL_REPEAT_LIMIT, AgentPreferences.MAX_MODEL_REPEAT_LIMIT
    )
    private var previous: ByteArray? = null
    private var consecutive = 0

    fun fingerprint(endpoint: String, payload: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").apply {
            update(endpoint.toByteArray(Charsets.UTF_8))
            update(0.toByte())
        }.digest(payload)

    @Synchronized
    fun consume(fingerprint: ByteArray) {
        if (total.isExhausted) {
            throw ModelCallRejected(
                StepBudgetGate.ERROR_MODEL_CALL_BUDGET_EXCEEDED,
                StepBudgetGate.modelCallBudgetMessage(total.used, total.limit)
            )
        }
        val same = fingerprint.contentEquals(previous)
        if (same && consecutive >= repeatLimit) {
            throw ModelCallRejected(
                StepBudgetGate.ERROR_MODEL_REPEAT_LIMIT_EXCEEDED,
                "相同的子模型请求已连续发送 $repeatLimit 次，请调整任务或直接总结。"
            )
        }
        check(total.tryConsume())
        consecutive = if (same) consecutive + 1 else 1
        previous = fingerprint.copyOf()
    }
}

internal enum class ModelDispatchRoute { MAIN, SUB_AGENT, RISK_NARRATION, OWNER_REVIEW, CONTROLLED_WORKER }

/** Counts only explicit transport dispatch attempts made by this app. It is
 * neither a provider billing oracle nor a log of prompts, URLs or credentials. */
internal class ModelDispatchTally {
    private val counts = AtomicIntegerArray(ModelDispatchRoute.entries.size * 2)
    fun mark(route: ModelDispatchRoute, retry: Boolean) {
        counts.incrementAndGet(route.ordinal * 2 + if (retry) 1 else 0)
    }
    fun attempts(route: ModelDispatchRoute, retry: Boolean): Int =
        counts.get(route.ordinal * 2 + if (retry) 1 else 0)

    fun snapshot(): ModelAttemptReceipt {
        fun route(kind: ModelDispatchRoute) = AttemptCount(attempts(kind, false), attempts(kind, true))
        return ModelAttemptReceipt(route(ModelDispatchRoute.MAIN), route(ModelDispatchRoute.SUB_AGENT),
            route(ModelDispatchRoute.RISK_NARRATION), route(ModelDispatchRoute.OWNER_REVIEW),
            route(ModelDispatchRoute.CONTROLLED_WORKER))
    }
}

/** 单个顶层用户任务共享的原子额度（新任务新建实例，彼此隔离）。 */
class TaskBudget(
    val tools: TaskBudgetCounter,
    val subModelCalls: ModelCallBudget,
    private val modelRunTimeoutSeconds: Int,
    val clockMs: () -> Long
) {
    internal val dispatches = ModelDispatchTally()
    internal val toolDispatch = ToolDispatchLedger()
    // 子代理时限在首次子代理 admission 时开始计时。主模型有独立的绝对时限，
    // 由 Dispatcher 首次打开父模型请求时开始；这样接入主模型 deadline 不会
    // 改变已有“从首次子代理开始计时”的语义。
    private val deadlineMs by lazy { clockMs() + modelRunTimeoutSeconds * 1_000L }
    // The parent run window starts when this TaskBudget is created, before any
    // prompt assembly or first HTTP turn.  Child admission keeps the separate
    // lazy deadline above so nested work retains its existing timing contract.
    private val mainDeadlineMs: Long = clockMs() + modelRunTimeoutSeconds * 1_000L

    fun remainingModelMs(): Long = (deadlineMs - clockMs()).coerceAtLeast(0L)

    fun remainingMainModelMs(): Long {
        return (mainDeadlineMs - clockMs()).coerceAtLeast(0L)
    }

    fun requireModelTime(): Int {
        val remaining = remainingModelMs()
        if (remaining == 0L) {
            throw ModelCallRejected(SubAgentReport.ERROR_TIMEOUT, "本次任务的子代理总时限已到")
        }
        return remaining.toInt()
    }

    fun requireMainModelTime(): Int {
        val remaining = remainingMainModelMs()
        if (remaining == 0L) {
            throw ModelCallRejected(SubAgentReport.ERROR_TIMEOUT, "本次任务的主模型时限已到")
        }
        return remaining.toInt()
    }
}
