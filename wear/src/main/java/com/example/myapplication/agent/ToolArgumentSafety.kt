package com.example.myapplication.agent

import com.example.myapplication.agent.remote.ConsoleJson

internal fun String.hasCompleteUnicode(): Boolean {
    var i = 0
    while (i < length) {
        val c = this[i++]
        if (c == '\u0000' || c.isLowSurrogate()) return false
        if (c.isHighSurrogate() && (i == length || !this[i++].isLowSurrogate())) return false
    }
    return true
}

/** Validate after stream fragments have been assembled. Never repair truncated
 * arguments into default operations or use replacement characters as a command. */
internal fun hasCompleteToolArguments(call: ToolCall): Boolean {
    val arguments = call.arguments
    if (!call.id.hasCompleteUnicode() || !call.name.hasCompleteUnicode() ||
        arguments.length > 65_536 || !arguments.hasCompleteUnicode() ||
        arguments.encodeToByteArray().size > 65_536) return false
    if (arguments.isBlank()) return true // existing no-argument contract
    val parsed = ConsoleJson.parseObject(arguments) ?: return false
    fun intact(value: Any?): Boolean = when (value) {
        is String -> value.hasCompleteUnicode()
        is Map<*, *> -> value.all { (key, item) -> intact(key) && intact(item) }
        is List<*> -> value.all(::intact)
        else -> true
    }
    return intact(parsed)
}
