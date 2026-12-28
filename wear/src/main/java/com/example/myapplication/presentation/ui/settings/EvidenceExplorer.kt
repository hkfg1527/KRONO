package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.MaterialTheme
import androidx.compose.ui.text.style.LineBreak
import com.example.myapplication.agent.runtime.TaskCheckpointStatus
import com.example.myapplication.agent.runtime.ToolOutcomeStage

internal data class NumberedEvidence(val ordinal: Int, val row: InvocationEvidenceRow)
internal data class ToolBreakdown(val name: String, val count: Int, val failures: Int, val unverified: Int)

private val InvocationEvidenceRow.failedCall get() =
    isError || stage == ToolOutcomeStage.FAILED || stage == ToolOutcomeStage.UNSUPPORTED

internal data class EvidenceSelection(
    val tool: String? = null,
    val source: InvocationEvidenceSource? = null,
    val onlyProblems: Boolean = false,
    val stage: ToolOutcomeStage? = null,
) {
    fun select(rows: List<InvocationEvidenceRow>) = rows.mapIndexedNotNull { index, row ->
        if ((tool == null || row.toolName == tool) && (source == null || row.source == source) &&
            (stage == null || stage == row.stage) && (!onlyProblems || row.failedCall || !row.verified)
        ) NumberedEvidence(rows.size - index, row) else null
    }
}

internal fun rankEvidence(rows: List<InvocationEvidenceRow>) =
    rows.groupBy { it.toolName }.map { (name, group) ->
        ToolBreakdown(name, group.size, group.count { it.failedCall }, group.count { !it.verified })
    }.sortedWith(compareByDescending<ToolBreakdown> { it.failures }.thenByDescending { it.unverified })

internal fun resourceChanges(base: DeviceResourceSummary, current: DeviceResourceSummary, zh: Boolean): List<String> {
    if (base.failed || current.failed) return emptyList()
    return buildList {
        fun change(title: String, a: Number?, b: Number?, unit: String) {
            if (a == null || b == null) return
            val delta = b.toDouble() - a.toDouble()
            if (!delta.isFinite()) return
            val value = java.lang.String.format(java.util.Locale.ROOT, "%+.1f", delta)
                .removeSuffix(".0").replace('-', '−')
            add("$title $value$unit")
        }
        change(if (zh) "可用内存" else "RAM", base.ramAvailableMb, current.ramAvailableMb, " MiB")
        change(if (zh) "剩余空间" else "Storage", base.storageFreeMb, current.storageFreeMb, " MiB")
        change(if (zh) "电量" else "Battery", base.batteryPercent, current.batteryPercent, "%")
        change(if (zh) "电池温度" else "Battery temp", base.batteryTempC, current.batteryTempC, " °C")
    }
}

internal fun checkpointLabel(status: TaskCheckpointStatus, zh: Boolean): String = when (status) {
    TaskCheckpointStatus.WAITING_APPROVAL -> if (zh) "等待审批" else "Awaiting approval"
    TaskCheckpointStatus.COMPLETED -> if (zh) "已完成" else "Completed"
    TaskCheckpointStatus.FAILED -> if (zh) "失败" else "Failed"
    TaskCheckpointStatus.CANCELLED -> if (zh) "已取消" else "Cancelled"
    TaskCheckpointStatus.INTERRUPTED -> if (zh) "已中断" else "Interrupted"
    TaskCheckpointStatus.RECOVERY_REQUIRED -> if (zh) "待恢复" else "Recovery required"
}

@Composable
internal fun DetailActionPair(left: String, right: String, onLeft: () -> Unit, onRight: () -> Unit) {
    val labelStyle = MaterialTheme.typography.labelMedium.copy(lineBreak = LineBreak.Heading)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        FilledTonalButton(modifier = Modifier.weight(1f).heightIn(min = SettingsLayout.RowMinHeight),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp), onClick = onLeft,
            shape = RoundedCornerShape(28.dp, 12.dp, 12.dp, 28.dp)) {
            Text(left, modifier = Modifier.fillMaxWidth(), style = labelStyle, textAlign = TextAlign.Center)
        }
        FilledTonalButton(modifier = Modifier.weight(1f).heightIn(min = SettingsLayout.RowMinHeight),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp), onClick = onRight,
            shape = RoundedCornerShape(12.dp, 28.dp, 28.dp, 12.dp)) {
            Text(right, modifier = Modifier.fillMaxWidth(), style = labelStyle, textAlign = TextAlign.Center)
        }
    }
}
