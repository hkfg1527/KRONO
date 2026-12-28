package com.example.myapplication.agent

import com.example.myapplication.R
import com.example.myapplication.agent.remote.ConsoleJson

/** 解析并读取提示词预设清单（JSON 数组，含 id / name / prompt）。 */
internal object PromptPresetPolicy {
    fun listPresets(presetsJson: String): List<Pair<String, String>> {
        val raw = presetsJson.trim()
        if (raw.isEmpty() || raw == "[]") return emptyList()
        val parsed = ConsoleJson.parseObject("{\"items\":$raw}") ?: return emptyList()
        val items = parsed["items"] as? List<*> ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (entry in items) {
            val map = entry as? Map<*, *> ?: continue
            val id = (map["id"] as? String)?.trim().orEmpty()
            val name = (map["name"] as? String)?.trim().orEmpty().ifEmpty { id }
            if (id.isNotEmpty()) out += id to name
        }
        return out
    }

    fun resolveActivePrompt(presetsJson: String, activePresetId: String): String {
        val targetId = activePresetId.trim()
        val raw = presetsJson.trim()
        if (targetId.isEmpty() || raw.isEmpty() || raw == "[]") return ""
        val parsed = ConsoleJson.parseObject("{\"items\":$raw}") ?: return ""
        val items = parsed["items"] as? List<*> ?: return ""
        for (entry in items) {
            val map = entry as? Map<*, *> ?: continue
            val id = (map["id"] as? String)?.trim().orEmpty()
            if (id == targetId) {
                return (map["prompt"] as? String)?.trim().orEmpty()
            }
        }
        return ""
    }
}

/**
 * 执行型 agent 系统提示词的装配器。
 *
 * 四段硬约束（身份 / 能力 / 纪律 / 边界）放在资源里（values 与 values-zh 各一份），
 * 装配顺序与去空规则固定在这里，因此单测既能钉住顺序，也能钉住资源文案本身。
 */
object AgentSystemPrompt {

    /** Five core behavioral constraint resources, in fixed assembly order. */
    val SECTION_RES_IDS: List<Int> = listOf(
        R.string.agent_prompt_identity,
        R.string.agent_prompt_behavioral_rules,
        R.string.agent_prompt_response_format,
        R.string.agent_prompt_edge_cases,
        R.string.agent_prompt_completion
    )

    /**
     * Memory and host context stay ahead of the five core sections;
     * [customPrompt] (reply style, preset, and user instructions) is always appended
     * after the core sections and never replaces them.
     */
    fun compose(
        sections: List<String>,
        memoryHeader: String,
        telemetryBlock: String,
        customPrompt: String
    ): String {
        val core = sections.map { it.trim() }.filter { it.isNotEmpty() }
        val custom = customPrompt.trim()
        return buildList {
            add(memoryHeader.trim())
            add(telemetryBlock.trim())
            addAll(core)
            if (custom.isNotEmpty()) add(custom)
        }.filter { it.isNotEmpty() }.joinToString("\n\n")
    }
}

/**
 * 系统提示词的重建键：记忆总开关 + 长期笔记全文。
 *
 * 这两项是会话内**可变**的（remember_fact 随时能写、设置页随时能关），
 * 其余输入（四段资源、遥测）在会话内不再变化，因此键只由它们两个组成。
 */
internal fun memoryPromptRevision(
    enabled: Boolean,
    notes: String,
    replyStyle: String = ReplyStyle.DEFAULT_STORAGE,
    customSystemPrompt: String = "",
    structuredNotes: String = "",
    activePreset: String = ""
): String = buildString {
    append(if (enabled) "memory=on" else "memory=off")
    append('\n').append(notes)
    append('\n').append(structuredNotes)
    append('\n').append(replyStyle)
    append('\n').append(customSystemPrompt.trim())
    append('\n').append(activePreset)
}

/**
 * 会话系统提示词的重建闸门。
 *
 * 记忆变了就必须重装系统头，否则同一会话里新记住的偏好要重开会话才生效（就是"拨了没反应"）；
 * 记忆没变则复用上一份字符串 —— 每轮无条件重装会白读四段资源再拼一遍字符串。
 * 装配本身交给 [assemble]（生产上是 [AgentSystemPrompt.compose]），本类只管"要不要重装"。
 */
class SessionSystemPrompt(
    private val revision: () -> String,
    private val assemble: () -> String
) {
    private var builtForRevision: String? = null
    private var prompt: String? = null

    /**
     * 把最新提示词同步进会话历史：没有 system 头就插到最前，有就整条替换（位置不变）。
     *
     * @param force true 表示无视修订键强制重装（initSystemMessage / resetConversation 这类
     *              语义上是"新会话"的时机，资源段或自定义提示词可能已经变了）。
     * @return true = 这次真的重装了；false = 修订键没变，复用了旧字符串。
     */
    fun sync(history: MutableList<ChatMessage>, force: Boolean = false): Boolean {
        val currentRevision = revision()
        if (!force && currentRevision == builtForRevision && prompt != null) return false
        val fresh = assemble()
        prompt = fresh
        builtForRevision = currentRevision
        val headIndex = history.indexOfFirst { it.role == AgentRole.SYSTEM }
        val message = ChatMessage(role = AgentRole.SYSTEM, content = fresh)
        if (headIndex >= 0) history[headIndex] = message else history.add(0, message)
        return true
    }

    /** 使修订缓存失效（恢复历史会话等外部灌入 history 后强制重检 SYSTEM 头）。 */
    fun invalidate() {
        builtForRevision = null
    }

    /** 最近一次装配结果；从未装配过时为空串。 */
    fun promptOrEmpty(): String = prompt ?: ""
}
