package com.example.myapplication.agent.terminal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** One decoder per lease, preserving at most three unfinished UTF-8 bytes between reads. */
internal class TerminalUtf8Transcript {
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var leftover = ByteArray(0)
    private var ended = false

    fun push(frame: ByteArray): String {
        check(!ended)
        require(frame.size <= 4096)
        return decode(frame, final = false)
    }

    fun finish(): String {
        if (ended) return ""
        ended = true
        return decode(ByteArray(0), final = true)
    }

    private fun decode(frame: ByteArray, final: Boolean): String {
        val bytes = ByteBuffer.wrap(leftover + frame)
        val chars = CharBuffer.allocate(bytes.remaining().coerceAtLeast(1))
        check(decoder.decode(bytes, chars, final).isUnderflow)
        leftover = ByteArray(bytes.remaining()).also(bytes::get)
        if (final) check(decoder.flush(chars).isUnderflow)
        chars.flip()
        return chars.toString().filter { it == '\n' || it == '\t' || !it.isISOControl() }
    }
}

internal fun appendBoundedTerminalText(previous: String, next: String, maxChars: Int = 4096): String {
    val tail = (previous + next).takeLast(maxChars)
    return if (tail.firstOrNull()?.isLowSurrogate() == true) tail.drop(1) else tail
}

/** One volatile, display-only transcript. A late callback cannot refill it. */
internal class EphemeralTerminalOutput : AutoCloseable {
    private var decoder: TerminalUtf8Transcript? = TerminalUtf8Transcript()
    private val contents = MutableStateFlow("")
    val state = contents.asStateFlow()

    @Synchronized fun push(frame: ByteArray) {
        val text = decoder?.push(frame) ?: return
        contents.value = appendBoundedTerminalText(contents.value, text)
    }

    @Synchronized override fun close() {
        decoder = null
        contents.value = ""
    }
}
