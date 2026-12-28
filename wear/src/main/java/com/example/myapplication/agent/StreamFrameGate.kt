package com.example.myapplication.agent

/** Decide on lengths before materializing strings or copying historical blocks.
 * Structural boundaries/terminal state are never delayed by this display gate. */
internal class StreamFrameGate(intervalMs: Long, charsPerFrame: Int) {
    private val intervalMs = intervalMs.coerceIn(16L, 250L)
    private val charQuantum = charsPerFrame.coerceIn(24, 512)
    private var lastLength = -1
    private var emittedAt = 0L

    fun hasPending(length: Int) = lastLength >= 0 && length > lastLength

    fun allow(length: Int, nowMs: Long, structural: Boolean = false): Boolean {
        if (!structural && lastLength >= 0 && nowMs - emittedAt < intervalMs &&
            length - lastLength < charQuantum) return false
        lastLength = length
        emittedAt = nowMs
        return true
    }
}
