package com.example.myapplication.agent

import kotlinx.coroutines.withTimeoutOrNull

/**
 * 工具结果回灌给模型前的裁剪策略。
 *
 * 一次 shell/文件读取吐回几十 KB 是常态，而模型真正需要的通常只是开头那一段。
 * 裁剪放在**请求体构造**这一处（主循环与子代理共用同一份规则），而不是在各个工具里各裁一刀：
 * 工具那边裁会把截断永久写进历史，用户放大上限也找不回原文；这里裁只影响这一次请求。
 */
object ToolOutputPolicy {

    /** 上限夹到 500..50000 字符；NaN 之类不适用（Int），越界一律夹取。 */
    fun clampMaxChars(value: Int): Int =
        value.coerceIn(AgentPreferences.MIN_TOOL_RESULT_CHARS, AgentPreferences.MAX_TOOL_RESULT_CHARS)

    /**
     * 只裁工具结果（role == TOOL），其余角色原样返回 ——
     * 用户自己说的话被截断会出大事故。
     */
    fun truncate(content: String?, role: String, limit: Int): String? {
        if (content == null) return null
        if (role != AgentRole.TOOL) return content
        return boundedText(content, clampMaxChars(limit), MAX_MODEL_RECEIPT_BYTES)
    }

    internal const val MAX_MODEL_RECEIPT_BYTES = 64 * 1024
    internal const val MAX_STORED_RECEIPT_BYTES = 192 * 1024
    internal const val DEFAULT_RECEIPT_DEADLINE_MS = 90_000L

    /** Does not replace or swallow the caller's cancellation (e.g. stop). */
    internal suspend fun <T : Any> awaitReceipt(
        timeoutMs: Long = DEFAULT_RECEIPT_DEADLINE_MS, read: suspend () -> T,
    ): T? = withTimeoutOrNull(timeoutMs) { read() }

    internal fun boundedStoredReceipt(result: ToolResult): ToolResult {
        val text = boundedText(result.output, Int.MAX_VALUE, MAX_STORED_RECEIPT_BYTES)
        return if (text === result.output) result else result.copy(output = text, isError = true)
    }

    private fun boundedText(content: String, charLimit: Int, byteLimit: Int): String {
        // Reserve for the marker without building a second full UTF-8 copy.
        val maxPrefixBytes = byteLimit - 128
        var end = 0
        var total = 0
        while (end < content.length && end < charLimit) {
            val char = content[end]
            val width = if (char.isHighSurrogate() && end + 1 < content.length &&
                content[end + 1].isLowSurrogate()) 2 else 1
            val bytes = when {
                char == '\u0000' || width == 1 && (char.isHighSurrogate() || char.isLowSurrogate()) ->
                    return "[partial output: binary or invalid Unicode omitted; outcome unconfirmed]"
                width == 2 -> 4
                char.code <= 0x7f -> 1
                char.code <= 0x7ff -> 2
                else -> 3
            }
            if (end + width > charLimit || total + bytes > maxPrefixBytes) break
            end += width
            total += bytes
        }
        if (end == content.length) return content
        val dropped = content.length - end
        return content.take(end) + "\n……[truncated $dropped chars] [partial preview; not proof of tool success]"
    }
}
