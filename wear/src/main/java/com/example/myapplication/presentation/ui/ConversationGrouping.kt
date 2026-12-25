package com.example.myapplication.presentation.ui

import androidx.annotation.StringRes
import com.example.myapplication.R
import com.example.myapplication.agent.contract.ConversationBlock

/**
 * 视觉呈现的对话单元：
 * 1. 用户输入始终以右对齐气泡展示
 * 2. 属于 Assistant 的所有内容（思考胶囊、工具调用胶囊、正文段落）统一汇聚进同一个方形框内部
 */
sealed class RenderableConversationItem {
    /** 用户发起的问题/指令 (右对齐紧凑聊天气泡) */
    data class UserPrompt(val block: ConversationBlock.Text) : RenderableConversationItem()

    /** Assistant 的完整回复回合 (纯正方形模糊框，内嵌思考、工具调用与正文回复) */
    data class AssistantTurn(
        val key: String,
        val blocks: List<ConversationBlock>
    ) : RenderableConversationItem()
}

/**
 * 工具视觉元数据 (色彩系统 + 展示名资源)。
 * 图标位不使用 emoji 或任何外链字形，只由 [tagColorHex] 驱动一个 6dp 纯色圆点。
 * 展示名走资源 id 以便中英切换；[displayNameRes] 为 null 时回落到工具名原文。
 */
data class ToolVisualMeta(
    val toolName: String,
    @StringRes val displayNameRes: Int?,
    val tagColorHex: Long        // 主题色 ARGB Long
) {
    companion object {
        fun resolve(toolName: String): ToolVisualMeta {
            com.example.myapplication.agent.toolbox.WatchTools.wireAliases[toolName]?.let {
                return resolve(it).copy(toolName = toolName)
            }
            return when (toolName) {
                "device" -> ToolVisualMeta(toolName, R.string.tool_chip_device, 0xFF10B981)
                "personal" -> ToolVisualMeta(toolName, R.string.tool_chip_personal, 0xFF10B981)
                "plan" -> ToolVisualMeta(toolName, R.string.tool_chip_plan, 0xFF10B981)
                "reminder" -> ToolVisualMeta(toolName, R.string.tool_chip_reminder, 0xFF10B981)
                "copy_to_clipboard" -> ToolVisualMeta(toolName, R.string.tool_chip_copy_to_clipboard, 0xFF8B5CF6)
                "monitor" -> ToolVisualMeta(toolName, R.string.tool_chip_monitor, 0xFF10B981)
                "root_diagnose" -> ToolVisualMeta(toolName, R.string.tool_chip_root_diagnose, 0xFFF97316)
                "time_calc" -> ToolVisualMeta(toolName, R.string.tool_chip_time_calc, 0xFF10B981)
                "web_fetch" -> ToolVisualMeta(toolName, R.string.tool_chip_web_fetch, 0xFF10B981)
                "calendar_view" -> ToolVisualMeta(toolName, R.string.tool_chip_calendar_view, 0xFF10B981)
                "clock_view" -> ToolVisualMeta(toolName, R.string.tool_chip_clock_view, 0xFF10B981)
                "watch_settings" -> ToolVisualMeta(toolName, R.string.tool_chip_watch_settings, 0xFF60A5FA)
                "next_alarm" -> ToolVisualMeta(toolName, R.string.tool_chip_next_alarm, 0xFF10B981)
                "run_shell" -> ToolVisualMeta(toolName, R.string.tool_chip_run_shell, 0xFFF97316)
                "memory_search" -> ToolVisualMeta(toolName, R.string.tool_chip_memory_search, 0xFF8B5CF6)
                "memory_update" -> ToolVisualMeta(toolName, R.string.tool_chip_memory_update, 0xFF8B5CF6)
                "memory_forget" -> ToolVisualMeta(toolName, R.string.tool_chip_memory_forget, 0xFF8B5CF6)
                "fs.read" -> ToolVisualMeta(toolName, R.string.tool_chip_fs_read, 0xFF38BDF8)
                "fs.write" -> ToolVisualMeta(toolName, R.string.tool_chip_fs_write, 0xFF38BDF8)
                "fs.edit" -> ToolVisualMeta(toolName, R.string.tool_chip_fs_edit, 0xFF38BDF8)
                "fs.grep" -> ToolVisualMeta(toolName, R.string.tool_chip_fs_grep, 0xFF38BDF8)
                "fs.glob" -> ToolVisualMeta(toolName, R.string.tool_chip_fs_glob, 0xFF38BDF8)
                "fs_inspect" -> ToolVisualMeta(toolName, R.string.tool_chip_fs_inspect, 0xFF38BDF8)
                "fs_copy" -> ToolVisualMeta(toolName, R.string.tool_chip_fs_copy, 0xFF38BDF8)
                "fs_append" -> ToolVisualMeta(toolName, R.string.tool_chip_fs_append, 0xFF38BDF8)
                "fs_compare" -> ToolVisualMeta(toolName, R.string.tool_chip_fs_compare, 0xFF38BDF8)
                "set_alarm" -> ToolVisualMeta(toolName, R.string.tool_chip_set_alarm, 0xFF10B981)
                "start_timer" -> ToolVisualMeta(toolName, R.string.tool_chip_start_timer, 0xFF10B981)
                "create_calendar_event" -> ToolVisualMeta(toolName, R.string.tool_chip_create_calendar_event, 0xFF10B981)
                "run_subagent" -> ToolVisualMeta(toolName, R.string.tool_chip_run_subagent, 0xFF10B981)
                "define_tool" -> ToolVisualMeta(toolName, R.string.tool_chip_define_tool, 0xFF10B981)
                "list_tools" -> ToolVisualMeta(toolName, R.string.tool_chip_list_tools, 0xFF10B981)
                "remove_tool" -> ToolVisualMeta(toolName, R.string.tool_chip_remove_tool, 0xFF10B981)
                "remember_fact" -> ToolVisualMeta(toolName, R.string.tool_chip_remember_fact, 0xFF10B981)
                "provider_web_search" -> ToolVisualMeta(toolName, R.string.tool_chip_provider_web_search, 0xFF10B981)
                "web_search" -> ToolVisualMeta(
                    toolName = toolName,
                    displayNameRes = R.string.tools_name_web_search,
                    tagColorHex = 0xFF06B6D4       // 霓虹青蓝
                )
                "query_time_weather" -> ToolVisualMeta(
                    toolName = toolName,
                    displayNameRes = R.string.tools_name_time_weather,
                    tagColorHex = 0xFFF59E0B       // 琥珀金
                )
                "get_device_status" -> ToolVisualMeta(
                    toolName = toolName,
                    displayNameRes = R.string.tools_name_device_status,
                    tagColorHex = 0xFF10B981       // 翡翠绿
                )
                "vibrate_device" -> ToolVisualMeta(
                    toolName = toolName,
                    displayNameRes = R.string.tools_name_vibrate,
                    tagColorHex = 0xFF8B5CF6       // 紫罗兰
                )
                "set_system_power_mode" -> ToolVisualMeta(
                    toolName = toolName,
                    displayNameRes = R.string.tools_name_power_mode,
                    tagColorHex = 0xFFF97316       // 珊瑚橙
                )
                "adjust_matrix_density" -> ToolVisualMeta(
                    toolName = toolName,
                    displayNameRes = R.string.tools_name_matrix,
                    tagColorHex = 0xFF38BDF8       // 极客天蓝
                )
                else -> ToolVisualMeta(
                    toolName = toolName,
                    displayNameRes = null,
                    tagColorHex = 0xFF94A3B8       // 工业冷灰
                )
            }
        }
    }
}

/**
 * 将平铺的交错 blocks 分组为可视化的呈现回合
 */
object ConversationGrouping {
    fun groupBlocks(
        blocks: List<ConversationBlock>,
        activeUserPrompts: Set<String> = emptySet(),
        pendingThought: ConversationBlock.Thought? = null
    ): List<RenderableConversationItem> {
        if (blocks.isEmpty()) return emptyList()

        val result = mutableListOf<RenderableConversationItem>()
        var currentAssistantBlocks = mutableListOf<ConversationBlock>()

        fun flushAssistant() {
            if (currentAssistantBlocks.isNotEmpty()) {
                // 同一个提问的等待、摘要、正文锚定同一条目，首包不替换整张卡。
                val prompt = result.lastOrNull() as? RenderableConversationItem.UserPrompt
                val key = prompt?.let { "reply:" + it.block.id } ?: currentAssistantBlocks.first().id
                result.add(RenderableConversationItem.AssistantTurn(key, currentAssistantBlocks.toList()))
                currentAssistantBlocks = mutableListOf()
            }
        }

        for (block in blocks) {
            val isUser = block is ConversationBlock.Text && (block.isUser || activeUserPrompts.contains(block.id))
            if (isUser) {
                flushAssistant()
                result.add(RenderableConversationItem.UserPrompt(block as ConversationBlock.Text))
            } else {
                currentAssistantBlocks.add(block)
            }
        }
        if (pendingThought != null && currentAssistantBlocks.isEmpty() &&
            result.lastOrNull() is RenderableConversationItem.UserPrompt) {
            currentAssistantBlocks.add(pendingThought)
        }
        flushAssistant()

        return result
    }
}
