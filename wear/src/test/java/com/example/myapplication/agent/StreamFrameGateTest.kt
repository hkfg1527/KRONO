package com.example.myapplication.agent

import org.junit.Assert.*
import org.junit.Test

class StreamFrameGateTest {
    @Test fun longBurstDoesNotMaterializeEveryTailAndFinalFrameStillContainsEverything() {
        val gate = StreamFrameGate(40, 48)
        val accumulator = StringBuilder()
        var frames = 0
        var copiedChars = 0L
        var last = ""
        repeat(12_000) { i ->
            accumulator.append(if (i % 2 == 0) '中' else 'a')
            if (gate.allow(accumulator.length, i.toLong())) {
                frames++
                last = accumulator.toString()
                copiedChars += last.length
            }
        }
        assertTrue(frames < 350)
        assertTrue(copiedChars < 2_200_000L)
        assertTrue(last.isNotEmpty())
        assertTrue(gate.allow(accumulator.length, 12_001L, structural = true))
        last = accumulator.toString()
        assertEquals(12_000, last.length)
        assertTrue(gate.allow(last.length, 12_002L, structural = true)) // zero-change terminal must emit
        println("coalesced 12,000 deltas to $frames display updates, $copiedChars copied characters before terminal")
    }
}
