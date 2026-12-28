package com.example.myapplication.presentation.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.SettingsChangeBus
import com.example.myapplication.agent.contract.MemoryEntry
import com.example.myapplication.agent.contract.MemoryFactBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class MemoryOrder(val zh: String, val en: String) {
    ORIGINAL("原顺序", "Original"), RECENT("最近更新", "Recent"), LONGEST("最长优先", "Longest")
}

internal fun List<MemoryEntry>.selectMemories(
    query: String,
    category: String?,
    order: MemoryOrder,
): List<MemoryEntry> {
    val term = query.trim()
    val result = filter { entry ->
        (category == null || category == entry.category) &&
            (entry.content.contains(term, true) || entry.category.contains(term, true))
    }
    return when (order) {
        MemoryOrder.ORIGINAL -> result
        MemoryOrder.RECENT -> result.sortedByDescending { it.updatedAt }
        MemoryOrder.LONGEST -> result.sortedByDescending { it.content.length }
    }
}

internal fun List<MemoryEntry>.checkMemoryDraft(text: String, limit: Int) =
    MemoryFactBook.classify(map { it.content }, text.trim(), AgentPreferences.MAX_MEMORY_FACTS, limit)

@Composable
internal fun MemoryCandidatePage(zh: Boolean, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var candidates by remember { mutableStateOf<List<MemoryEntry>>(emptyList()) }
    var draft by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<Pair<MemoryEntry, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun refresh(clearDraft: Boolean = false, action: ((RuntimeDependencies) -> Boolean)? = null) {
        if (busy) return
        busy = true
        notice = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val runtime = RuntimeDependencies.from(context.applicationContext ?: context)
                        val saved = action?.invoke(runtime)
                        if (saved == true) SettingsChangeBus.bump()
                        saved to runtime.memory.listCandidates()
                    }
                }
                result.onSuccess { (saved, rows) ->
                    candidates = rows
                    if (clearDraft && saved == true) {
                        draft = ""
                        category = ""
                    }
                    notice = when (saved) {
                        false -> if (zh) "未更新，请检查重复、容量和长度" else "Check duplicates, capacity and length"
                        true -> if (zh) "已更新" else "Updated"
                        null -> null
                    }
                }.onFailure {
                    notice = if (zh) "记忆存储不可用，请刷新核对" else "Storage unavailable. Refresh to check."
                }
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(Unit) { refresh() }
    BackHandler(onBack = onBack)
    SettingsScreenScaffold(state = rememberTransformingLazyColumnState(), onBack = onBack) { motion ->
        item { SettingsHeaderRow(if (zh) "候选记忆" else "Pending memories", motion, onBack) }
        item {
            Text(
                if (zh) "暂存内容经你确认后才会用于对话" else "Only approved memories are used in chat.",
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
        item {
            M3ESettingsTextField(
                value = draft, onValueChange = { draft = it },
                placeholder = if (zh) "候选内容" else "Candidate text",
                enabled = !busy, maxLines = 3, shape = RoundedCornerShape(18.dp),
            )
        }
        item {
            M3ESettingsTextField(
                value = category, onValueChange = { category = it.take(32) },
                placeholder = if (zh) "分类（可选）" else "Category (optional)", enabled = !busy,
            )
        }
        item {
            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = draft.isNotBlank() && !busy,
                onClick = {
                    val text = draft.trim()
                    val group = category.trim()
                    refresh(clearDraft = true) { runtime ->
                        runtime.memory.proposeCandidate(text, group, runtime.preferences.memoryMaxFactLength) != null
                    }
                },
                label = {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_drawer_add,
                        label = if (zh) "暂存待确认" else "Save for review",
                    )
                },
            )
        }
        notice?.let { message -> item { Text(message, textAlign = TextAlign.Center) } }
        item {
            FilledTonalButton(
                modifier = Modifier.fillMaxWidth(), enabled = !busy,
                onClick = { refresh() },
                label = {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_m3_refresh_24,
                        label = if (zh) "刷新 · ${candidates.size} 条待确认" else "Refresh · ${candidates.size} pending",
                    )
                },
            )
        }
        items(candidates, key = { it.id }) { entry ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                contentPadding = SettingsLayout.RowContentPadding,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (entry.category.isNotBlank()) Text(entry.category, color = MaterialTheme.colorScheme.primary)
                    Text(entry.content, style = MaterialTheme.typography.bodyMedium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        FilledTonalButton(
                            modifier = Modifier.weight(1f), enabled = !busy,
                            onClick = { pending = entry to false },
                            label = {
                                InlineIconLabel(
                                    iconRes = R.drawable.ic_close_24,
                                    label = if (zh) "拒绝" else "Reject",
                                    maxLines = 1,
                                )
                            },
                        )
                        Button(
                            modifier = Modifier.weight(1f), enabled = !busy,
                            onClick = { pending = entry to true },
                            label = {
                                InlineIconLabel(
                                    iconRes = R.drawable.ic_check_24,
                                    label = if (zh) "记住" else "Keep",
                                    maxLines = 1,
                                )
                            },
                        )
                    }
                }
            }
        }
    }
    val review = pending
    AlertDialog(
        visible = review != null,
        onDismissRequest = { pending = null },
        title = {
            Text(if (review?.second == true) {
                if (zh) "加入长期记忆？" else "Add to memory?"
            } else if (zh) "丢弃候选？" else "Discard candidate?")
        },
        text = { Text(review?.first?.content.orEmpty()) },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(onClick = {
                pending = null
                if (review != null) refresh { runtime ->
                    runtime.memory.reviewCandidate(
                        review.first.id, review.second, maxLength = runtime.preferences.memoryMaxFactLength,
                    )
                }
            })
        },
        dismissButton = { AlertDialogDefaults.DismissButton(onClick = { pending = null }) },
    )
}
