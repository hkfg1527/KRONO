package com.example.myapplication.presentation.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.FilledTonalButton
import com.example.myapplication.R
import com.example.myapplication.agent.ToolPermissionRule

internal enum class DirectoryApproval(val zh: String, val en: String) {
    ANY("全部审批", "All policies"),
    MANDATORY("强制审批", "Mandatory approval"),
    ASK("策略询问", "Ask by policy"),
    WRITES("写入需审批", "Ask on writes"),
    DENIED("拒绝执行", "Denied"),
    PERMITTED("策略允许", "Allowed by policy"),
}

internal enum class SavedRules(val zh: String, val en: String) {
    ALL("全部策略", "All rules"),
    DIRECT("仅已覆写", "Overrides only"),
    UNLISTED("未列出的覆写", "Unlisted overrides"),
    INHERITED("默认或继承", "Default or inherited"),
}

internal data class ToolDirectoryQuery(
    val text: String = "",
    val source: CapabilitySource? = null,
    val approval: DirectoryApproval = DirectoryApproval.ANY,
    val overrides: SavedRules = SavedRules.ALL,
) {
    private fun byName(name: String, remote: String?, display: String): Boolean {
        val term = text.trim()
        return term.isEmpty() || name.contains(term, true) || remote?.contains(term, true) == true ||
            display.contains(term, true)
    }

    fun matches(item: CapabilityDirectoryItem, display: String = ""): Boolean {
        if (source != null && source != item.source) return false
        val policy = when {
            item.effectiveRule == ToolPermissionRule.DENY -> DirectoryApproval.DENIED
            item.requiresApprovalAlways -> DirectoryApproval.MANDATORY
            item.effectiveRule == ToolPermissionRule.ASK -> DirectoryApproval.ASK
            item.conditionalWriteApproval -> DirectoryApproval.WRITES
            else -> DirectoryApproval.PERMITTED
        }
        return (approval == DirectoryApproval.ANY || approval == policy) &&
            byName(item.entry.name, item.remoteToolName, display)
    }

    fun matches(row: ToolRuleRowItem, display: String = ""): Boolean =
        byName(row.name, row.remoteToolName, display) && when (overrides) {
            SavedRules.ALL -> true
            SavedRules.DIRECT -> row.directRule != null
            SavedRules.UNLISTED -> row.isExtraSavedRule
            SavedRules.INHERITED -> row.directRule == null
        }
}

@Composable
internal fun ToolDirectoryControls(
    query: ToolDirectoryQuery,
    isZh: Boolean,
    rules: Boolean,
    update: (ToolDirectoryQuery) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        M3ESettingsTextField(
            value = query.text,
            onValueChange = { update(query.copy(text = it.take(96))) },
            placeholder = if (isZh) "搜索工具或远端名称" else "Tool or remote name",
            modifier = Modifier.fillMaxWidth(),
        )
        if (rules) {
            val mode = query.overrides
            ChoicePill(R.drawable.ic_m3_filter_24, if (isZh) mode.zh else mode.en) {
                update(query.copy(overrides = SavedRules.entries[(mode.ordinal + 1) % SavedRules.entries.size]))
            }
        } else {
            val source = when (query.source) {
                null -> if (isZh) "全部来源" else "All sources"
                CapabilitySource.BUILTIN -> if (isZh) "内置" else "Built-in"
                CapabilitySource.CUSTOM -> if (isZh) "自写" else "Custom"
                CapabilitySource.MCP -> "MCP"
            }
            ChoicePill(R.drawable.ic_m3_filter_24, source) {
                update(query.copy(source = CapabilitySource.entries.getOrNull((query.source?.ordinal ?: -1) + 1)))
            }
            val mode = query.approval
            ChoicePill(R.drawable.ic_m3_shield_24, if (isZh) mode.zh else mode.en) {
                update(query.copy(approval = DirectoryApproval.entries[(mode.ordinal + 1) % DirectoryApproval.entries.size]))
            }
        }
    }
}

@Composable
private fun ChoicePill(@DrawableRes iconRes: Int, label: String, onClick: () -> Unit) {
    FilledTonalButton(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        onClick = onClick,
        label = { InlineIconLabel(iconRes = iconRes, label = "$label  ›") },
    )
}
