package com.example.myapplication.agent

import java.security.MessageDigest
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** Per explicit user turn, also shared by nested workers. No replay of a tool
 * that could have changed state, even when it never returned a receipt. */
internal class ToolDispatchLedger(private val limit: Int = 1024) {
    private val seenIds = HashSet<String>()
    private val mutations = HashSet<String>()

    data class Batch(val calls: List<ToolCall>, val conflictingIds: Set<String>)

    fun normalize(raw: List<ToolCall>): Batch {
        val calls = linkedMapOf<String, ToolCall>()
        val conflicts = hashSetOf<String>()
        for (call in raw) {
            val first = calls.putIfAbsent(call.id, call) ?: continue
            if (first.name != call.name || first.arguments != call.arguments) conflicts += call.id
        }
        return Batch(calls.values.toList(), conflicts)
    }

    /** Claim before asking for authorization or executing. A refusal is not
     * interpreted as proof that a previous side effect succeeded. */
    @Synchronized
    fun claim(call: ToolCall, ambiguousId: Boolean = false, syntheticId: Boolean = false): String? {
        if (ambiguousId) return "conflicting_tool_id"
        if (call.id.isBlank() || call.id.length > 1024 || call.name.length !in 1..256 ||
            call.arguments.length > 65_536) return "tool_identity_unavailable"
        if (!hasCompleteToolArguments(call)) return "tool_arguments_incomplete"
        // Delegation spends normal shared allowances for new provider IDs.
        // Recycled synthetic IDs (e.g. per-response Gemini indices) are covered
        // by the request repeat budget, not by a false cross-response match.
        if (call.name == SubAgentPolicy.TOOL_NAME) {
            if (syntheticId) return null
            if (call.id in seenIds) return "duplicate_tool_id"
            if (seenIds.size >= limit) return "tool_receipt_capacity"
            seenIds += call.id
            return null
        }
        if (call.name in knownReadOnly) return null
        if (!syntheticId && call.id in seenIds) return "duplicate_tool_id"
        val signature = run {
            val canonical = try {
                canonical(JSONObject(call.arguments), 0)
            } catch (_: Exception) {
                call.arguments.trim()
            }
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(call.name.toByteArray(Charsets.UTF_8))
            digest.update(0)
            Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest(canonical.toByteArray(Charsets.UTF_8)))
        }
        if (signature in mutations) return "duplicate_tool_operation"
        if ((!syntheticId && seenIds.size >= limit) || mutations.size >= limit)
            return "tool_receipt_capacity"
        if (!syntheticId) seenIds += call.id
        mutations += signature
        return null
    }

    private fun canonical(v: Any?, depth: Int): String {
        require(depth < 20)
        return when (v) {
            is JSONObject -> v.keys().asSequence().sorted().joinToString(",", "{", "}") {
                JSONObject.quote(it) + ":" + canonical(v.get(it), depth + 1)
            }
            is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canonical(v.get(it), depth + 1) }
            is String -> JSONObject.quote(v)
            else -> v?.toString() ?: "null"
        }
    }

    companion object {
        // Only built-in, locally determined readers; unknown/MCP/extensions
        // may have side effects regardless of descriptions supplied by a model.
        private val knownReadOnly = setOf("fs.read", "fs.grep", "fs.glob", "get_device_status")
        fun refusal(reason: String): String = JSONObject().put("status", "rejected").put("error_type", reason)
            .put("message", "工具未再次执行；先核对现有结果。如需重做，请由用户另发任务。").toString()
    }
}
