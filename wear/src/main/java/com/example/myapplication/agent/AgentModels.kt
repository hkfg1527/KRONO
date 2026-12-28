package com.example.myapplication.agent

import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.runtime.HarnessEvent
import org.json.JSONArray
import org.json.JSONObject

/**
 * 审批态的视觉光相变枚举
 */
enum class ApprovalVisualState {
    NONE,           // 常态
    PENDING_CASCADE,// 审批中：顶部重力红瀑下倾
    APPROVED_GREEN, // 同意放行：瞬时转翡翠绿
    REJECTED_EBB    // 拒绝退潮：红瀑向上收敛
}

/**
 * Agent 消息角色
 */
object AgentRole {
    const val SYSTEM = "system"
    const val USER = "user"
    const val ASSISTANT = "assistant"
    const val TOOL = "tool"
}

/**
 * 结构化工具调用描述
 */
data class ToolCall(
    val id: String,
    val name: String,
    val arguments: String
) {
    fun parseArgs(): JSONObject {
        return try {
            JSONObject(arguments)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    fun parseArgsMap(): Map<String, Any?> = jsonObjectToMap(parseArgs())

    fun toJson(): JSONObject {
        val obj = JSONObject()
        obj.put("id", id)
        obj.put("type", "function")
        val fnObj = JSONObject()
        fnObj.put("name", name)
        fnObj.put("arguments", arguments)
        obj.put("function", fnObj)
        return obj
    }

    fun toMap(): Map<String, Any?> = mapOf(
        "id" to id,
        "type" to "function",
        "function" to mapOf(
            "name" to name,
            "arguments" to arguments
        )
    )

    companion object {
        fun fromJson(json: JSONObject): ToolCall {
            val id = json.optString("id", System.currentTimeMillis().toString())
            val fn = json.optJSONObject("function") ?: JSONObject()
            val name = fn.optString("name", "")
            val args = fn.optString("arguments", "{}")
            return ToolCall(id, name, args)
        }
    }
}

/**
 * 工具定义 (Function Calling Schema)
 */
data class ToolDefinition(
    val name: String,
    val description: String,
    val parametersSchema: JSONObject
) {
    fun toJson(): JSONObject {
        val root = JSONObject()
        root.put("type", "function")
        val fn = JSONObject()
        fn.put("name", name)
        fn.put("description", description)
        fn.put("parameters", parametersSchema)
        root.put("function", fn)
        return root
    }

    fun toOpenAiMap(): Map<String, Any?> = mapOf(
        "type" to "function",
        "function" to mapOf(
            "name" to name,
            "description" to description,
            "parameters" to jsonObjectToMap(parametersSchema)
        )
    )
}

/**
 * 工具执行结果
 */
data class ToolResult(
    val toolCallId: String,
    val toolName: String,
    val output: String,
    val isError: Boolean = false
)

/**
 * 对话消息体
 */
data class ChatMessage(
    val role: String,
    val content: String? = null,
    val toolCalls: List<ToolCall>? = null,
    val toolCallId: String? = null,
    val name: String? = null,
    val imageDataUrls: List<String> = emptyList(),
    val reasoningContent: String? = null,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val finishReason: String? = null,
    val imageCount: Int = imageDataUrls.size,
    val toolError: Boolean = false
) {
    fun withoutImages(): ChatMessage =
        if (imageDataUrls.isEmpty()) this else copy(imageDataUrls = emptyList())
    /**
     * 送进请求体之前的视图：只按上限裁剪工具结果，其余角色不动。
     *
     * 历史本身保持原文（用户调大上限后还能找回上一轮的完整输出），裁剪只影响这一次序列化。
     */
    fun forPayload(toolResultMaxChars: Int): ChatMessage =
        if (role == AgentRole.TOOL) {
            val preview = ToolOutputPolicy.truncate(content, role, toolResultMaxChars)
            if (preview === content) this else copy(content = preview, toolError = true)
        } else {
            this
        }
    fun toJson(): JSONObject = toJson("auto")

    fun toJson(imageDetail: String): JSONObject {
        val obj = JSONObject()
        obj.put("role", role)
        if (role == AgentRole.USER && imageDataUrls.isNotEmpty()) {
            val parts = JSONArray()
            if (!content.isNullOrBlank()) {
                parts.put(JSONObject().apply {
                    put("type", "text")
                    put("text", content)
                })
            }
            val normalizedDetail = ImageAttachmentProcessor.imageDetailValue(imageDetail)
            imageDataUrls.forEach { url ->
                parts.put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().apply {
                        put("url", url)
                        put("detail", normalizedDetail)
                    })
                })
            }
            obj.put("content", parts)
        } else if (content != null) {
            obj.put("content", content)
        }
        if (role == AgentRole.ASSISTANT && !reasoningContent.isNullOrBlank()) {
            obj.put("reasoning_content", reasoningContent)
        }
        if (!toolCalls.isNullOrEmpty()) {
            val arr = JSONArray()
            toolCalls.forEach { arr.put(it.toJson()) }
            obj.put("tool_calls", arr)
        }
        if (toolCallId != null) obj.put("tool_call_id", toolCallId)
        if (name != null) obj.put("name", name)
        return obj
    }

    fun toOpenAiMap(imageDetail: String = "auto"): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>("role" to role)
        if (role == AgentRole.USER && imageDataUrls.isNotEmpty()) {
            val parts = mutableListOf<Map<String, Any?>>()
            if (!content.isNullOrBlank()) {
                parts += mapOf("type" to "text", "text" to content)
            }
            val normalizedDetail = ImageAttachmentProcessor.imageDetailValue(imageDetail)
            imageDataUrls.forEach { url ->
                parts += mapOf(
                    "type" to "image_url",
                    "image_url" to mapOf(
                        "url" to url,
                        "detail" to normalizedDetail
                    )
                )
            }
            map["content"] = parts
        } else if (content != null) {
            map["content"] = content
        }
        if (role == AgentRole.ASSISTANT && !reasoningContent.isNullOrBlank()) {
            map["reasoning_content"] = reasoningContent
        }
        if (!toolCalls.isNullOrEmpty()) {
            map["tool_calls"] = toolCalls.map { it.toMap() }
        }
        if (toolCallId != null) map["tool_call_id"] = toolCallId
        if (name != null) map["name"] = name
        return map
    }
}

internal fun jsonObjectToMap(obj: JSONObject): Map<String, Any?> {
    val keys = obj.keys() ?: return emptyMap()
    val out = linkedMapOf<String, Any?>()
    while (keys.hasNext()) {
        val key = keys.next()
        out[key] = when (val value = obj.opt(key)) {
            is JSONObject -> jsonObjectToMap(value)
            is JSONArray -> jsonArrayToList(value)
            JSONObject.NULL -> null
            else -> value
        }
    }
    return out
}

internal fun jsonArrayToList(arr: JSONArray): List<Any?> {
    val out = ArrayList<Any?>(arr.length())
    for (i in 0 until arr.length()) {
        out += when (val value = arr.opt(i)) {
            is JSONObject -> jsonObjectToMap(value)
            is JSONArray -> jsonArrayToList(value)
            JSONObject.NULL -> null
            else -> value
        }
    }
    return out
}

/**
 * 完整的 Agent 步进执行状态记录
 */
data class AgentExecutionState(
    val prompt: String,
    val thoughtChain: String = "",
    val activeToolCalls: List<ToolCall> = emptyList(),
    val completedToolResults: List<ToolResult> = emptyList(),
    val finalResponse: String = "",
    val conversationBlocks: List<ConversationBlock> = emptyList(), // 时间线交错流
    val approvalVisualState: ApprovalVisualState = ApprovalVisualState.NONE, // 视觉光相变
    val pendingRiskAssessment: RiskAssessment? = null,              // 当前待审批的风险评估
    val isThinking: Boolean = false,
    val isExecutingTool: Boolean = false,
    val isFinished: Boolean = false,
    val errorMessage: String? = null,
    val modelAttempts: ModelAttemptReceipt? = null,
    /** Local to the runtime owner. Never reconstructed from a model response or IPC. */
    internal val terminalEvent: HarnessEvent? = null,
)

enum class TaskStatus { IDLE, RUNNING, WAITING_APPROVAL, COMPLETED, FAILED, CANCELLED, INTERRUPTED }

/** 独立聊天会话。id 同时是该任务的持久化标识。 */
data class ChatSession(
    val id: String = java.util.UUID.randomUUID().toString(),
    val title: String = "新对话",
    val createdAt: Long = System.currentTimeMillis(),
    val conversationBlocks: List<ConversationBlock> = listOf(
        ConversationBlock.Text(
            id = java.util.UUID.randomUUID().toString(),
            content = "主人，今天有什么需要解决的技术或生活问题？",
            isUser = false
        )
    ),
    val history: List<ChatMessage> = emptyList(),
    val taskStatus: TaskStatus = TaskStatus.IDLE
)
