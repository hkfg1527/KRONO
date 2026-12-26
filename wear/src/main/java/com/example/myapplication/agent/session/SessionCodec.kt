package com.example.myapplication.agent.session

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.contract.ConversationBlock
import java.util.Base64
import java.util.UUID

data class SessionSnapshot(val sessions: List<ChatSession>, val activeSessionId: String,
    val imagesLimited: Boolean = false)

/** v3 沿用逐行编码，所有自由文本先转 Base64。保留 v1、v2 的读取能力。 */
internal class SessionSnapshotLimitException : java.io.IOException("Session snapshot storage limit exceeded")

internal object SessionCodec {
    private const val VERSION = "v3"
    private const val NONE = "-"
    internal const val MAX_PERSISTED_IMAGE_CHARS = 512 * 1024

    fun encode(
        sessions: List<ChatSession>,
        activeSessionId: String,
        maxImageChars: Int = MAX_PERSISTED_IMAGE_CHARS,
        maxEncodedBytes: Int = Int.MAX_VALUE,
    ): String = Encoder(maxEncodedBytes).apply {
        row(VERSION)
        limitImages(sessions, maxImageChars).forEach { session ->
            row("S", text(session.id), session.createdAt, text(session.title), session.taskStatus.name)
            // 只收紧邻调用且 ID 匹配的回执。尚未执行的调用原样保留，不能伪造完成记录。
            val pending = mutableSetOf<String>()
            session.history.forEach message@{ message ->
                if (message.role == AgentRole.TOOL) {
                    if (!pending.remove(message.toolCallId ?: return@message)) return@message
                } else {
                    pending.clear()
                    if (message.role == AgentRole.ASSISTANT) {
                        message.toolCalls?.forEach { if (it.id.isNotBlank()) pending.add(it.id) }
                    }
                }
                val calls = message.toolCalls?.joinToString(",") {
                    text(it.id) + ":" + text(it.name) + ":" + text(it.arguments)
                }
                row(
                    "H", message.role, text(message.content), maxOf(message.imageCount, message.imageDataUrls.size),
                    text(message.reasoningContent), message.imageDataUrls.joinToString(",") { text(it) },
                    calls ?: NONE, text(message.toolCallId), text(message.name), message.promptTokens,
                    message.completionTokens, text(message.finishReason), message.toolError
                )
            }
            session.conversationBlocks.forEach { block ->
                when (block) {
                    is ConversationBlock.Text -> row(
                        "B", if (block.isUser) "u" else "a", text(block.content), block.imageCount,
                        text(block.id), block.isStreaming
                    )
                    is ConversationBlock.Thought -> row(
                        "T", text(block.id), text(block.reasoning), block.durationMs, block.isStreaming, block.startedAtMs
                    )
                    is ConversationBlock.ToolCall -> row(
                        "C", text(block.id), text(block.toolName), text(block.argsJson),
                        text(block.resultSummary), block.isExecuting
                    )
                }
            }
        }
        row("A", text(activeSessionId))
    }.toString()

    /** 多任务共享一个总预算。超额的旧图片只保留计数，文本和原始内存对象不变。 */
    fun limitImages(sessions: List<ChatSession>, maxChars: Int): List<ChatSession> {
        var remaining = maxChars.coerceAtLeast(0)
        val limited = sessions.toMutableList()
        for (i in sessions.indices.reversed()) {
            val session = sessions[i]
            var changed: MutableList<ChatMessage>? = null
            for (j in session.history.indices.reversed()) {
                val message = session.history[j]
                val size = message.imageDataUrls.sumOf { it.length.toLong() }
                if (size <= remaining) {
                    remaining -= size.toInt()
                } else {
                    if (changed == null) changed = session.history.toMutableList()
                    changed[j] = message.copy(
                        imageDataUrls = emptyList(), imageCount = maxOf(message.imageCount, message.imageDataUrls.size)
                    )
                }
            }
            if (changed != null) limited[i] = session.copy(history = changed)
        }
        return limited
    }

    fun decode(raw: String): SessionSnapshot? {
        return try {
            val lines = raw.lineSequence().filter { it.isNotBlank() }.iterator()
            if (!lines.hasNext()) return null
            val header = lines.next().trim()
            if (header !in setOf("v1", "v2", VERSION)) return null
            val current = header == VERSION
            val sessions = mutableListOf<ChatSession>()
            var active: String? = null
            var history = mutableListOf<ChatMessage>()
            var blocks = mutableListOf<ConversationBlock>()
            for (line in lines) {
                val p = line.split('\t')
                when (p[0]) {
                    "S" -> {
                        history = mutableListOf()
                        blocks = mutableListOf()
                        val taskStatus = if (current) {
                            val encodedStatus = p.getOrNull(4)
                            if (encodedStatus == null) TaskStatus.IDLE
                            else TaskStatus.entries.firstOrNull { it.name == encodedStatus } ?: return null
                        } else TaskStatus.IDLE
                        sessions += ChatSession(
                            id = if (current) read(p[1]) else p[1],
                            createdAt = p[2].toLong(), title = read(p[3]),
                            history = history, conversationBlocks = blocks, taskStatus = taskStatus
                        )
                    }
                    "H" -> history += decodeMessage(p, current)
                    "B" -> blocks += ConversationBlock.Text(
                        id = if (current) read(p[4]) else UUID.nameUUIDFromBytes(
                            (sessions.last().id + ":" + blocks.size).toByteArray()
                        ).toString(),
                        content = read(p[2]), isUser = p[1] == "u",
                        imageCount = p.getOrNull(3)?.toIntOrNull() ?: 0,
                        isStreaming = current && p[5].toBooleanStrict()
                    )
                    "T" -> blocks += ConversationBlock.Thought(
                        read(p[1]), read(p[2]), p[3].toLong(), p[4].toBooleanStrict(), p[5].toLong()
                    )
                    "C" -> blocks += ConversationBlock.ToolCall(
                        read(p[1]), read(p[2]), read(p[3]), optional(p[4]), p[5].toBooleanStrict()
                    )
                    "A" -> active = if (current) read(p[1]) else p[1]
                    else -> if (current) return null
                }
            }
            if (sessions.isEmpty() || current && active == null) return null
            SessionSnapshot(sessions, sessions.firstOrNull { it.id == active }?.id ?: sessions.first().id)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IndexOutOfBoundsException) {
            null
        } catch (_: NoSuchElementException) {
            null
        }
    }

    private fun decodeMessage(p: List<String>, current: Boolean): ChatMessage {
        val images = p.getOrNull(5).orEmpty().split(',').filter(String::isNotEmpty).map(::read)
        val calls = if (!current || p[6] == NONE) null else {
            p[6].split(',').filter(String::isNotEmpty).map { call ->
                val fields = call.split(':')
                ToolCall(read(fields[0]), read(fields[1]), read(fields[2]))
            }
        }
        return ChatMessage(
            role = p[1], content = optional(p[2]), imageDataUrls = images,
            imageCount = maxOf(p.getOrNull(3)?.toIntOrNull() ?: 0, images.size),
            reasoningContent = if (current) optional(p[4]) else p.getOrNull(4)?.takeIf(String::isNotEmpty)?.let(::read),
            toolCalls = calls, toolCallId = if (current) optional(p[7]) else null,
            name = if (current) optional(p[8]) else null,
            promptTokens = if (current) p[9].toInt() else 0,
            completionTokens = if (current) p[10].toInt() else 0,
            finishReason = if (current) optional(p[11]) else null,
            toolError = if (current) p.getOrNull(12)?.toBooleanStrict() ?: false else false
        )
    }

    /** Check before each transient UTF-8/Base64 allocation, not after copying a whole snapshot. */
    private class Encoder(private val maximum: Int) {
        private val out = StringBuilder()
        private var written = 0L
        private var pendingFields = 0L

        fun text(value: String?): String {
            if (value == null) return NONE
            val available = maximum - written - pendingFields
            if (available < 0L) throw SessionSnapshotLimitException()
            val maxUtf8Bytes = (available / 4L) * 3L
            // UTF-8 byte length is always >= UTF-16 char length (lone surrogates encode as 1-byte '?').
            if (value.length.toLong() > maxUtf8Bytes) throw SessionSnapshotLimitException()
            // Only scan exact UTF-8 byte length when the 3 bytes/char upper bound could exceed budget.
            if (value.length.toLong() * 3L > maxUtf8Bytes &&
                boundedUtf8Size(value, maxUtf8Bytes) < 0L
            ) {
                throw SessionSnapshotLimitException()
            }
            val utf8 = value.toByteArray(Charsets.UTF_8)
            val size = ((utf8.size.toLong() + 2L) / 3L) * 4L
            if (size > available) throw SessionSnapshotLimitException()
            pendingFields += size
            return Base64.getEncoder().encodeToString(utf8)
        }

        private fun boundedUtf8Size(value: String, maxBytes: Long): Long {
            var bytes = 0L
            var i = 0
            val len = value.length
            while (i < len) {
                val ch = value[i]
                val step = when {
                    ch.code < 0x80 -> 1L
                    ch.code < 0x800 -> 2L
                    Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(value[i + 1]) -> {
                        i++
                        4L
                    }
                    Character.isSurrogate(ch) -> 1L
                    else -> 3L
                }
                bytes += step
                if (bytes > maxBytes) return -1L
                i++
            }
            return bytes
        }

        fun row(vararg parts: Any) {
            // Free-text fields above are already Base64 ASCII. The role field is a wire
            // token, but count exact Unicode bytes here rather than assume it is ASCII.
            val fields = parts.map { it.toString() }
            val size = fields.sumOf {
                if (it.length > maximum - written) throw SessionSnapshotLimitException()
                if (it.all { c -> c.code < 128 }) it.length.toLong()
                else it.toByteArray(Charsets.UTF_8).size.toLong()
            } + fields.size
            if (written + size > maximum) throw SessionSnapshotLimitException()
            fields.joinTo(out, separator = "\t", postfix = "\n")
            written += size
            pendingFields = 0
        }

        override fun toString() = out.toString()
    }

    private fun optional(value: String) = if (value == NONE) null else read(value)
    private fun read(value: String) = String(Base64.getDecoder().decode(value), Charsets.UTF_8)
}
