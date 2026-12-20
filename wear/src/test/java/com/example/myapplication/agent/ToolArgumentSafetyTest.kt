package com.example.myapplication.agent

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ToolArgumentSafetyTest {
    @Test fun splitEscapedEmojiIsValidOnlyOnceBothFramesAreAssembled() {
        val stream = StreamAccumulator()
        stream.applyAll(listOf(StreamDelta.ToolCall(0, "id", "fixture.write", """{"name":"庭院é\ud83c""")))
        assertEquals("tool_arguments_incomplete", ToolDispatchLedger().claim(stream.toolCalls().single()))
        stream.applyAll(listOf(StreamDelta.ToolCall(0, null, "", """\udf31"}""")))
        val joined = stream.toolCalls().single()
        assertNull(ToolDispatchLedger().claim(joined))
        assertEquals("庭院é🌱", joined.parseArgs().getString("name"))
    }

    @Test fun escapedLoneSurrogateAndOversizeUtf8CannotReachDefaultActions() {
        val base = ToolCall("fixture", "fs.read", "{}")
        assertEquals("tool_arguments_incomplete", ToolDispatchLedger().claim(
            base.copy(arguments = """{"target":"\ud800"}""")))
        assertEquals("tool_arguments_incomplete", ToolDispatchLedger().claim(
            base.copy(arguments = "{\"target\":\"${"园".repeat(22_000)}\"}")))
        assertEquals("tool_arguments_incomplete", ToolDispatchLedger().claim(
            base.copy(arguments = """{"target":"\u0000"}""")))
        assertFalse(("孤" + '\ud800').hasCompleteUnicode())
    }
}
