package com.example.myapplication.agent

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import com.example.myapplication.presentation.ui.settings.TtsInterruptMode
import com.example.myapplication.presentation.ui.settings.TtsSpeechDecision
import com.example.myapplication.presentation.ui.settings.decide
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 自动播报的 Android 侧出口。
 *
 * TTS 引擎缺失、初始化失败、语言包缺失、合成报错一律只记日志：
 * 播报是锦上添花，任何一步失败都不允许把对话链路带崩。
 */
open class ReplySpeaker(private val context: Context) {

    private data class PendingUtterance(
        val text: String,
        val speechRate: Float,
        val volume: Float,
        val queueMode: TtsQueueMode,
        val interruptMode: TtsInterruptMode,
    )

    @Volatile
    private var engine: TextToSpeech? = null
    private val engineLock = Any()

    /**
     * 就绪标志：主线程的 TTS 初始化回调写，IO 线程的 [speak] 读。
     *
     * 用 AtomicBoolean 而不是普通 Boolean：跨线程读写的可见性与"每次读到最新值"都由它保证，
     * 不会出现 IO 线程永远看到初始的 false、首段回答被反复塞进暂存而不播。
     */
    private val ready = AtomicBoolean(false)

    @Volatile
    private var pendingUtterance: PendingUtterance? = null
    private var utteranceSeq = 0

    /**
     * 朗读一段正文。
     *
     * [speechRate] 来自设置项 `tts_speech_rate`（[AgentPreferences.ttsSpeechRate]）。
     * 语速是引擎级状态而不是单条 utterance 的参数，因此每次合成前都要重设一遍：
     * 否则上一轮设过倍速、之后被别处改回 1.0，用户就会看到"设置还在 1.5 但读得越来越慢"。
     */
    fun speak(
        text: String,
        speechRate: Float = AgentPreferences.DEFAULT_TTS_SPEECH_RATE,
        volume: Float = AgentPreferences.DEFAULT_TTS_VOLUME,
        queueMode: TtsQueueMode = TtsQueueMode.INTERRUPT,
        interruptMode: TtsInterruptMode = TtsInterruptMode.QUEUE,
    ) {
        if (text.isBlank()) return
        try {
            synchronized(engineLock) {
                val tts = ensureEngineLocked()
                if (!ready.get()) {
                    pendingUtterance = PendingUtterance(text, speechRate, volume, queueMode, interruptMode)
                    Log.i(TAG, "TTS 正在冷启动，暂存待就绪后播报")
                    return
                }
                dispatchToEngine(tts, text, speechRate, volume, queueMode, interruptMode)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "播报失败，忽略：" + t.javaClass.simpleName)
        }
    }

    private fun dispatchToEngine(
        tts: TextToSpeech,
        text: String,
        speechRate: Float,
        volume: Float,
        queueMode: TtsQueueMode,
        interruptMode: TtsInterruptMode,
    ) {
        val chunks = splitSentences(text)
        if (chunks.isEmpty()) return
        tts.setSpeechRate(speechRateFor(speechRate))
        val params = android.os.Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volumeFor(volume))
        }
        val engineSpeaking = runCatching { tts.isSpeaking }.getOrDefault(false)
        var hasQueued = false
        for (chunk in chunks) {
            val androidQueueMode = if (!hasQueued) {
                if (engineSpeaking && interruptMode == TtsInterruptMode.RESTART) {
                    TextToSpeech.QUEUE_FLUSH
                } else {
                    queueMode.queueConstant
                }
            } else {
                when (interruptMode.decide(hasPending = true, incoming = chunk)) {
                    TtsSpeechDecision.PLAY_NOW -> TextToSpeech.QUEUE_FLUSH
                    TtsSpeechDecision.QUEUE -> TextToSpeech.QUEUE_ADD
                    TtsSpeechDecision.DROP -> continue
                }
            }
            utteranceSeq++
            tts.speak(chunk, androidQueueMode, params, "reply-" + utteranceSeq)
            hasQueued = true
        }
    }

    private fun splitSentences(text: String): List<String> {
        val parts = SENTENCE_SPLIT_REGEX.split(text.trim())
        return parts.map { it.trim() }.filter { it.isNotBlank() }.ifEmpty {
            listOf(text.trim()).filter { it.isNotBlank() }
        }
    }

    /**
     * 立即停止正在播报 / 待播的内容，但**保留引擎**。
     *
     * 停止键（ChatViewModel.stopAgent 与手势 STOP_TURN）必须立刻闭麦：正文停了、声音还在念上一段，
     * 用户会以为没停。这里不能复用 [release]——它会把引擎一起销毁，下一段回答得重新冷启动 TTS。
     */
    open fun stop() {
        pendingUtterance = null
        try {
            engine?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "停止播报失败，忽略：" + t.javaClass.simpleName)
        }
    }

    fun release() {
        synchronized(engineLock) {
            try {
                pendingUtterance = null
                engine?.stop()
                engine?.shutdown()
            } catch (_: Throwable) {
            } finally {
                engine = null
                ready.set(false)
            }
        }
    }

    private fun ensureEngineLocked(): TextToSpeech {
        engine?.let { return it }
        var createdRef: TextToSpeech? = null
        val created = TextToSpeech(context) { status ->
            synchronized(engineLock) {
                ready.set(status == TextToSpeech.SUCCESS)
                val activeEngine = engine ?: createdRef
                if (ready.get()) {
                    // 语言包缺失不致命：合成时会退化为引擎默认语言，失败也只记日志
                    runCatching { activeEngine?.language = Locale.getDefault() }
                    val queued = pendingUtterance
                    pendingUtterance = null
                    if (queued != null && activeEngine != null) {
                        runCatching {
                            dispatchToEngine(
                                activeEngine,
                                queued.text,
                                queued.speechRate,
                                queued.volume,
                                queued.queueMode,
                                queued.interruptMode,
                            )
                        }
                    }
                } else {
                    pendingUtterance = null
                    Log.i(TAG, "本机没有可用的 TTS 引擎")
                }
            }
        }
        createdRef = created
        engine = created
        return created
    }

    companion object {
        private const val TAG = "ReplySpeaker"
        private val SENTENCE_SPLIT_REGEX = Regex("(?<=[。！？!?\\n])|(?<=\\.)\\s+")

        /**
         * 合成前真正交给引擎的语速。
         *
         * 上下限与出厂值都取自 [AgentPreferences]，与设置项是同一份真值：
         * NaN（控制台写坏的值）退回出厂语速，越界值夹到 0.5..2.0，
         * 于是"语速设有值但引擎收到 0 或 Infinity"这条路在结构上不存在。
         */
        fun speechRateFor(preferenceRate: Float): Float =
            if (preferenceRate.isNaN()) {
                AgentPreferences.DEFAULT_TTS_SPEECH_RATE
            } else {
                preferenceRate.coerceIn(
                    AgentPreferences.MinTtsSpeechRate,
                    AgentPreferences.MaxTtsSpeechRate
                )
            }

        /**
         * 合成前真正交给引擎的音量。
         *
         * 夹到 0.1..1.0：0 会让用户以为播报坏了，而 setVolume 本身接受 0..1，
         * 所以"设了音量但听不见"这条路由夹取结构性地堵住。
         */
        fun volumeFor(preferenceVolume: Float): Float =
            if (preferenceVolume.isNaN()) {
                AgentPreferences.DEFAULT_TTS_VOLUME
            } else {
                preferenceVolume.coerceIn(
                    AgentPreferences.MIN_TTS_VOLUME,
                    AgentPreferences.MAX_TTS_VOLUME
                )
            }
    }
}
