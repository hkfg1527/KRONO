package com.example.myapplication.presentation

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * 表冠（rotary）与物理键的跨层总线。
 *
 * 为什么需要它：Compose 的 `onRotaryScrollEvent` 要求目标节点持有焦点，真机上焦点可能被别处拿走
 * （实测：注入 `REL_WHEEL` 后 `onRotaryScrollEvent` 一行日志都没有）。Wear 上更可靠的做法是在
 * Activity 的 `onGenericMotionEvent` 里接 `ACTION_SCROLL`，再分发给需要的页面 —— 那条路径不依赖焦点。
 *
 * [enabled] 是安全阀：只有声明接管者存在时才让 Activity 消费滚动，
 * 否则会把聊天页等其它页面的表冠滚动一起吞掉。
 */
object RotaryBus {

    /** 一次按键该滚多少像素：**单按一行，长按一屏**。 */
    const val PageLines = 10

    /**
     * 物理键 / 表冠的"一个刻度"折算成多少像素。
     *
     * 唯一真源在这里：Activity 用它换算按键增量，页面用它把增量还原成"走了几行/几张卡"。
     * 以前这个数写在 `MainActivity` 私有常量里，页面只能靠猜，两边一旦不同步，
     * 同一格表冠在两种外观下走的距离就不一样。
     */
    const val PixelsPerUnit = 36f

    fun deltaForKeyRepeat(repeatCount: Int, linePx: Float, pageLines: Int = PageLines): Float =
        linePx * if (repeatCount <= 0) 1 else pageLines.coerceAtLeast(1)

    private val _events = MutableSharedFlow<Float>(extraBufferCapacity = 64)

    /** 表冠增量（像素语义，正 = 内容向上滚）。 */
    val events: SharedFlow<Float> = _events

    private val _activations = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    /** 执行焦点行（TUI 的 Enter）：Activity 层接键，不依赖 Compose 焦点。 */
    val activations: SharedFlow<Unit> = _activations

    /** 仅当页面确实订阅了旧式行激活事件时，Activity 才能代替 Compose 消费确认键。 */
    val hasActivationConsumer: Boolean
        get() = _activations.subscriptionCount.value > 0

    /**
     * 谁需要接管按键。
     *
     * 按持有者计数而不是单个布尔量：页面切换时不会因为销毁顺序不同把阀门永久卡在 true，
     * 从而吞掉全表的确认键。
     */
    private val owners = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** 只要还有持有者，就需要接管按键。 */
    val enabled: Boolean
        get() = owners.isNotEmpty()

    fun acquire(owner: String) {
        owners.add(owner)
    }

    fun release(owner: String) {
        owners.remove(owner)
    }

    fun emit(delta: Float) {
        if (enabled) _events.tryEmit(delta)
    }

    /** 执行当前焦点行（真终端的 Enter 语义）；无订阅者时返回 false，让调用方回退到 Compose。 */
    fun emitActivate(): Boolean =
        enabled && hasActivationConsumer && _activations.tryEmit(Unit)
}
