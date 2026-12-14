package com.example.myapplication.presentation.ui

/** 底栏让位形态：常亮/变淡都算 [Expanded]，收起成小白条是 [Collapsed]。 */
enum class BarPresence { Expanded, Collapsed }

/**
 * 让位状态机的全部可观测状态（整数毫秒，无时钟依赖）。
 *
 * @property presence 展开 / 收起。变淡仍是 [BarPresence.Expanded]——变淡只是换个不透明度，
 *   点击热区、布局位置一个像素都不动。
 * @property alpha 目标不透明度，变淡期间点击位置不变。
 * @property scrolledMs 从本次首次滚动至最近采样的跨度，允许表冠断续滚动。
 * @property lastScrollAtMs 最近一次滚动采样，用于过滤重复与倒序事件。
 * @property fadedAtMs 开始变淡的单调时刻。停手和再次滑动都不会改写它。
 * @property userTookOver 刚轻触展开，直到下一次实际滚动前不允许空闲自动收起。
 * @property turnStartedAtMs 本轮开始时刻。目前仅记录；它是"新对话开始后用户没滚也自动收起"的挂载点
 *   （见 [PresenceEvent.AutoCollapse]）。
 */
data class PresenceState(
    val presence: BarPresence = BarPresence.Expanded,
    val alpha: Float = 1f,
    val scrolledMs: Long = 0L,
    val lastScrollAtMs: Long = Long.MIN_VALUE,
    val fadedAtMs: Long? = null,
    val userTookOver: Boolean = false,
    val turnStartedAtMs: Long = Long.MIN_VALUE,
)

/**
 * 状态机的输入事件。全部带显式时刻，reducer 内部不读 System.currentTimeMillis()，
 * 所以同一串事件在任何机器上都能重放出一模一样的状态。
 */
sealed interface PresenceEvent {
    /** 滚动了一格。表冠一格几十毫秒，相邻两格的间隔就是这里的 atMs 差。 */
    data class Scroll(val atMs: Long) : PresenceEvent

    /** 变淡后的定时唤醒。即使用户已松手，也在原定时刻收起。 */
    data class Idle(val atMs: Long) : PresenceEvent

    /** 新一轮开始（用户发消息 / 新回复开始流式）：清接管标记、清零累计、常亮、重新计时。 */
    data class TurnStart(val atMs: Long) : PresenceEvent

    /** 滚到最新消息处：收起态必须自动展开——收起不能是要额外操作才能退出的死状态。 */
    data class ReachedBottom(val atMs: Long) : PresenceEvent

    /** 轻触主键、展开小白条或主动操作两翼。 */
    data class TapStrip(val atMs: Long) : PresenceEvent

    /** 强制态（执行中 / 审批 / 录音 / 弹窗 / 抽屉）：一律展开、alpha 1.0、不累计、不改接管标记。 */
    data class Forced(val atMs: Long) : PresenceEvent

    /**
     * 扩展点（本轮不接线）：新对话开始后用户压根没转表冠，也应把底栏收成小白条。
     *
     * 现状：界面侧没有任何定时器会投递它，Reducer 侧已经就绪并有用例覆盖
     * （见 `BottomBarPresenceTest.theAutoCollapseHookCollapsesANewConversationNobodyScrolled`）。
     * 后续接线只需一个薄壳：
     * 在 [TurnStart] 之后起一个宿主协程 / LaunchedEffect，若 `now - turnStartedAtMs` 超过阈值
     * 且期间没有滚动，就投递 [AutoCollapse]；用户接管过（[PresenceState.userTookOver]）时它自动让路。
     * 之所以做成独立事件而不是塞进 Idle：空闲清零只管"滚动那条线"，这条线跟"有没有滚过"无关。
     */
    data class AutoCollapse(val atMs: Long) : PresenceEvent
}

/**
 * 默认一滑即淡，按变淡时刻计时，3s 后收起。
 *
 * @property fadeAfterMs 可选的滚动预热时长，默认无。
 * @property collapseAfterMs 从首次变淡到收起的时长。
 * @property idleResetMs 仅当配置了预热时长且尚未变淡，停顿超过此值才取消预热。
 * @property fadeAlpha 变淡时的不透明度，限制在 [0,1]。
 */
data class PresencePolicy(
    val fadeAfterMs: Long = 0L,
    val collapseAfterMs: Long = 3000L,
    val idleResetMs: Long = 240L,
    val fadeAlpha: Float = 0.55f,
)

/**
 * 「底栏渐进让位」的纯状态机。
 *
 * 三段式：常亮（1.0）→ 变淡（[PresencePolicy.fadeAlpha]，仍可点）→ 收起成小白条（[BarPresence.Collapsed]，
 * 不淡、alpha 回到 1.0）。
 *
 * 变淡之后按首次变淡时间计时，后续移动和停顿均不重置。
 * 到底、强制态和新回合清除上一段计时。手动展开只保护到下一次滚动。
 *
 * 纯函数：同样的 `(state, event, policy)` 必得同样的结果；没有定时器、没有协程、没有 Compose 依赖，
 * 因此可以在纯 JVM 单测里把每个阈值钉到毫秒。
 */
object BottomBarPresence {

    /** "还没观测过滚动"的哨兵。用它区分"首次滚动"与"从 0 开始累计"。 */
    private const val NO_OBSERVATION = Long.MIN_VALUE

    /** 常亮与收起态的目标不透明度。变淡值来自 policy。 */
    private const val FULL_ALPHA = 1f

    fun reduce(
        state: PresenceState,
        event: PresenceEvent,
        policy: PresencePolicy = PresencePolicy(),
    ): PresenceState = when (event) {
        is PresenceEvent.Scroll -> onScroll(state, event.atMs, policy)
        is PresenceEvent.Idle -> onIdle(state, event.atMs, policy)
        is PresenceEvent.TurnStart -> onTurnStart(state, event.atMs)
        is PresenceEvent.ReachedBottom -> expand(state)
        is PresenceEvent.TapStrip -> expand(state).copy(userTookOver = true)
        is PresenceEvent.Forced -> expand(state)
        is PresenceEvent.AutoCollapse -> onAutoCollapse(state, event.atMs)
    }

    private fun onScroll(state: PresenceState, atMs: Long, policy: PresencePolicy): PresenceState {
        val last = state.lastScrollAtMs
        // 时间戳乱序或重复（事件重放、多指、时钟回拨）：整条事件当作没发生。
        // 只前移观测点会让累计凭空多出一大段，只累计不改观测点又会让下一次重复计算——两头都会闪 alpha。
        if (last != NO_OBSERVATION && atMs <= last) return state
        // 首次观测只记录时刻：从哨兵值直接减 atMs 会溢出，且"刚挂上监听"不该算作用户滚过。
        val deltaMs = if (last == NO_OBSERVATION) 0L else atMs - last
        val scrolledMs = if (state.fadedAtMs == null && deltaMs > policy.idleResetMs) 0L
            else saturatingAdd(state.scrolledMs, deltaMs)
        val fadedAtMs = state.fadedAtMs ?: atMs.takeIf { scrolledMs >= policy.fadeAfterMs }
        val collapsed = state.presence == BarPresence.Collapsed ||
            (fadedAtMs != null && atMs - fadedAtMs >= policy.collapseAfterMs)
        return state.copy(
            presence = if (collapsed) BarPresence.Collapsed else BarPresence.Expanded,
            alpha = alphaFor(collapsed, scrolledMs, policy),
            userTookOver = false,
            scrolledMs = scrolledMs,
            lastScrollAtMs = atMs,
            fadedAtMs = if (collapsed) null else fadedAtMs,
        )
    }

    private fun onIdle(state: PresenceState, atMs: Long, policy: PresencePolicy): PresenceState {
        val last = state.lastScrollAtMs
        if (last == NO_OBSERVATION || atMs < last || state.userTookOver) return state
        val started = state.fadedAtMs
        if (started != null) {
            if (atMs - started < policy.collapseAfterMs) return state
            return expand(state).copy(presence = BarPresence.Collapsed)
        }
        if (atMs - last <= policy.idleResetMs) return state
        return state.copy(alpha = FULL_ALPHA, scrolledMs = 0L, lastScrollAtMs = NO_OBSERVATION)
    }

    private fun onTurnStart(state: PresenceState, atMs: Long): PresenceState = state.copy(
        presence = BarPresence.Expanded,
        alpha = FULL_ALPHA,
        scrolledMs = 0L,
        lastScrollAtMs = NO_OBSERVATION,
        fadedAtMs = null,
        userTookOver = false,
        turnStartedAtMs = atMs,
    )

    /**
     * 展开并清零累计（到底 / 轻触 / 强制态共用）。
     *
     * 不动 [PresenceState.userTookOver]：要不要改接管标记由各事件自己决定
     * （轻触是接管、强制态不碰），避免"关个弹窗就把用户的接管意图吃掉了"。
     * 复位后第一笔滚动重新计时，避免把阅读或录音时长计入滚动。
     */
    private fun expand(state: PresenceState): PresenceState = state.copy(
        presence = BarPresence.Expanded,
        alpha = FULL_ALPHA,
        scrolledMs = 0L,
        lastScrollAtMs = NO_OBSERVATION,
        fadedAtMs = null,
    )

    /** 扩展点：新对话后无人滚动的自动收起。用户已接管时让路。 */
    private fun onAutoCollapse(state: PresenceState, atMs: Long): PresenceState =
        if (state.userTookOver) {
            state
        } else {
            state.copy(
                presence = BarPresence.Collapsed,
                alpha = FULL_ALPHA,
                scrolledMs = 0L,
                lastScrollAtMs = maxOf(state.lastScrollAtMs, atMs),
                fadedAtMs = null,
            )
        }

    /** 目标不透明度：收起态不淡；越过淡出门才用 policy 的值，并夹进真实可用的 [0,1]。 */
    private fun alphaFor(collapsed: Boolean, scrolledMs: Long, policy: PresencePolicy): Float = when {
        collapsed -> FULL_ALPHA
        scrolledMs >= policy.fadeAfterMs -> policy.fadeAlpha.coerceIn(0f, 1f)
        else -> FULL_ALPHA
    }

    /** 累计只增不减；加到头就钉在 [Long.MAX_VALUE]，绝不回绕成负数（回绕会让 3s 阈值永远判错）。 */
    private fun saturatingAdd(total: Long, deltaMs: Long): Long {
        val sum = total + deltaMs
        return if (sum < total) Long.MAX_VALUE else sum
    }
}
