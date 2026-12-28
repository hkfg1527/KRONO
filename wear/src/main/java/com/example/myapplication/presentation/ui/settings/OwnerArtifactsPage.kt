package com.example.myapplication.presentation.ui.settings

import android.content.ActivityNotFoundException
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.workspace.OwnerArtifactArchive
import com.example.myapplication.agent.workspace.OwnerArtifactExport
import com.example.myapplication.agent.workspace.OwnerArtifactExportStatus
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal interface OwnerArtifactsPageOwner {
    val state: StateFlow<AgentRuntimeSnapshot?>
    fun canRetainOwnerArtifact(sessionId: String): Boolean
    suspend fun retainOwnerArtifact(
        sessionId: String,
        name: String,
        archive: OwnerArtifactArchive,
    ): OwnerArtifactArchive.Item?
}

private class RuntimeOwnerArtifactsPageOwner(private val owner: AgentRuntime) : OwnerArtifactsPageOwner {
    override val state: StateFlow<AgentRuntimeSnapshot?> = owner.state

    override fun canRetainOwnerArtifact(sessionId: String): Boolean =
        owner.canRetainOwnerArtifact(sessionId)

    override suspend fun retainOwnerArtifact(
        sessionId: String,
        name: String,
        archive: OwnerArtifactArchive,
    ): OwnerArtifactArchive.Item? = owner.retainOwnerArtifact(sessionId, name, archive)
}

@Composable
internal fun OwnerArtifactsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val dependencies = remember(context) { RuntimeDependencies.from(context) }
    val nativeOwner = dependencies.nativeRuntimeOwner()
    val pageOwner = remember(nativeOwner) { nativeOwner?.let(::RuntimeOwnerArtifactsPageOwner) }
    OwnerArtifactsPage(onBack, dependencies.ownerArtifacts, pageOwner)
}

@Composable
internal fun OwnerArtifactsPage(
    onBack: () -> Unit,
    archive: OwnerArtifactArchive,
    owner: OwnerArtifactsPageOwner?,
) {
    val context = LocalContext.current
    val snapshot = owner?.state?.collectAsState(initial = null)?.value
    val boundSession = snapshot?.activeSessionId?.takeIf { sessionId ->
        snapshot.activeTask.isExecuting && owner?.canRetainOwnerArtifact(sessionId) == true
    }
    val canCapture = boundSession != null
    val scope = rememberCoroutineScope()
    var filename by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var order by remember { mutableStateOf(0) }
    var preview by remember { mutableStateOf<String?>(null) }
    var pendingRemoval by remember { mutableStateOf<OwnerArtifactArchive.Item?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var rows by remember { mutableStateOf<List<OwnerArtifactArchive.Item>>(emptyList()) }
    var notice by remember { mutableStateOf<Int?>(null) }
    var working by remember { mutableStateOf(false) }
    var documentRequest by rememberSaveable { mutableStateOf<String?>(null) }

    val onDocument: (Uri?) -> Unit = result@{ uri ->
        val id = documentRequest ?: return@result
        documentRequest = null
        if (uri == null) return@result
        if (uri.scheme != "content") {
            notice = R.string.settings_owner_artifacts_export_not_written
            return@result
        }
        working = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val owner = coroutineContext
                    archive.open(id)?.use { item ->
                        OwnerArtifactExport.write(item.data, open = {
                            val resolver = context.contentResolver
                            val nonEmpty = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                                ?.use { it.moveToFirst() && !it.isNull(0) && it.getLong(0) > 0 } == true
                            // CreateDocument creates a new destination. Check providers which
                            // report size, and use append instead of truncating on open.
                            if (nonEmpty) null else resolver.openOutputStream(uri, "wa")
                        }) { !owner.isActive }
                    } ?: OwnerArtifactExportStatus.NOT_WRITTEN
                }
                notice = when (result) {
                    OwnerArtifactExportStatus.COMPLETE -> R.string.settings_owner_artifacts_exported
                    OwnerArtifactExportStatus.NOT_WRITTEN -> R.string.settings_owner_artifacts_export_not_written
                    OwnerArtifactExportStatus.POSSIBLY_PARTIAL -> R.string.settings_owner_artifacts_export_partial
                }
            } catch (_: IOException) {
                notice = R.string.settings_owner_artifacts_export_not_written
            } finally { working = false }
        }
    }
    val textExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain"), onDocument)
    val csvExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv"), onDocument)

    suspend fun reload() {
        rows = withContext(Dispatchers.IO) { archive.items() }
        loaded = true
    }

    LaunchedEffect(archive) {
        try { reload() }
        catch (_: IOException) { notice = R.string.settings_owner_artifacts_error }
    }

    var matches by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(query, rows) {
        matches = null
        val term = query.trim()
        if (term.isNotEmpty()) {
            kotlinx.coroutines.delay(250)
            try {
                matches = withContext(Dispatchers.IO) { archive.items(term).map { it.id }.toSet() }
            } catch (_: IOException) { notice = R.string.settings_owner_artifacts_error }
        }
    }
    val visible = remember(rows, order, query, matches) {
        val filtered = if (query.isBlank()) rows else rows.filter { matches?.contains(it.id) == true }
        when (order) {
            1 -> filtered.sortedByDescending { it.bytes }
            2 -> filtered.sortedBy { it.expiresAt }
            3 -> filtered.sortedBy { it.name.lowercase() }
            else -> filtered
        }
    }
    AlertDialog(
        visible = pendingRemoval != null,
        onDismissRequest = { pendingRemoval = null },
        title = { Text(stringResource(R.string.artifact_confirm, pendingRemoval?.name.orEmpty())) },
        text = { Text(stringResource(R.string.artifact_only)) },
        dismissButton = { AlertDialogDefaults.DismissButton(onClick = { pendingRemoval = null }) },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(onClick = confirm@{
                val target = pendingRemoval ?: return@confirm
                pendingRemoval = null
                working = true
                scope.launch {
                    try {
                        notice = if (withContext(Dispatchers.IO) { archive.remove(target) })
                            R.string.artifact_deleted else R.string.settings_owner_artifacts_error
                        preview = null
                        reload()
                    } catch (_: IOException) { notice = R.string.settings_owner_artifacts_error }
                    finally { working = false }
                }
            })
        },
    )
    SettingsScreenScaffold(
        state = rememberTransformingLazyColumnState(), onBack = onBack,
        showTimeText = false,
    ) { _ ->
        item { SettingsGroupLabel(stringResource(R.string.settings_owner_artifacts), alignment = androidx.compose.ui.Alignment.Center) }
        notice?.let { message -> item { ArtifactNote(message) } }
        if (loaded && rows.isEmpty() && notice == null) item {
            SettingsInfoRow(title = stringResource(R.string.settings_owner_artifacts_empty))
        }
        if (rows.isNotEmpty()) {
            item {
                val atLimit = archive.capacity > 0 && rows.size >= archive.capacity
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CardHeaderRow(
                            iconRes = R.drawable.ic_m3_storage_24,
                            title = stringResource(
                                R.string.artifact_usage,
                                rows.size,
                                archive.capacity,
                                rows.sumOf { it.bytes },
                            ),
                            iconTint = if (atLimit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            titleColor = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.labelSmall,
                            iconSize = 16.dp,
                        )
                        QuotaProgressBar(
                            used = rows.size.toLong(),
                            total = archive.capacity.toLong(),
                            fillColor = if (atLimit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            item {
                M3ESettingsTextField(value = query, onValueChange = { query = it.take(80) },
                    placeholder = stringResource(R.string.artifact_search))
            }
            item {
                val orders = listOf(R.string.artifact_newest, R.string.artifact_largest,
                    R.string.artifact_oldest, R.string.artifact_name)
                FilledTonalButton(modifier = Modifier.fillMaxWidth(), onClick = { order = (order + 1) % orders.size }) {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_m3_sort_24,
                        label = stringResource(orders[order]),
                    )
                }
            }
            if (matches != null && visible.isEmpty()) item { ArtifactNote(R.string.artifact_none) }
        }
        for (row in visible) {
            item(key = row.id) {
                val expiry = remember(row) {
                    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                        .format(java.util.Date(row.expiresAt))
                }
                FilledTonalButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { preview = if (preview == row.id) null else row.id },
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_m3_visibility_24),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    label = {
                        Text(
                            text = row.name,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    secondaryLabel = {
                        val action = stringResource(if (preview == row.id) R.string.artifact_hide else R.string.artifact_preview)
                        Text(
                            text = action + " · " + stringResource(R.string.artifact_expires, expiry),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
            if (preview == row.id) item(key = "preview-" + row.id) { ArtifactPreview(archive, row) }
            item(key = "export-" + row.id) {
                Button(modifier = Modifier.fillMaxWidth(),
                    enabled = !working && documentRequest == null, onClick = {
                        if (working || documentRequest != null) return@Button
                        documentRequest = row.id
                        try {
                            if (row.mime == "text/csv") csvExport.launch(row.name)
                            else textExport.launch(row.name)
                        } catch (_: ActivityNotFoundException) {
                            documentRequest = null
                            notice = R.string.settings_owner_artifacts_export_unavailable
                        } catch (_: SecurityException) {
                            documentRequest = null
                            notice = R.string.settings_owner_artifacts_export_unavailable
                        }
                    }) {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_m3_export_24,
                        label = stringResource(R.string.settings_owner_artifacts_export_row, row.name, row.bytes),
                        maxLines = 1,
                    )
                }
            }
            item(key = "delete-" + row.id) {
                FilledTonalButton(modifier = Modifier.fillMaxWidth(), enabled = !working && documentRequest == null,
                    onClick = { pendingRemoval = row }) {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_delete_24,
                        label = stringResource(R.string.artifact_remove, row.name),
                        maxLines = 1,
                    )
                }
            }
        }
        item { ArtifactNote(R.string.settings_owner_artifacts_policy) }
        if (canCapture) {
            item {
                M3ESettingsTextField(
                    value = filename,
                    onValueChange = { filename = it.take(96) },
                    placeholder = stringResource(R.string.settings_owner_artifacts_name),
                    hintLines = 3,
                    enabled = !working,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
                )
            }
            item {
                Button(modifier = Modifier.fillMaxWidth(), enabled = filename.isNotBlank() && !working, onClick = {
                    val captureOwner = owner ?: return@Button
                    val id = boundSession ?: return@Button
                    if (working) return@Button
                    val name = filename.trim()
                    working = true
                    scope.launch {
                        try {
                            notice = if (captureOwner.retainOwnerArtifact(id, name, archive) != null) {
                                filename = ""
                                R.string.settings_owner_artifacts_saved
                            } else R.string.settings_owner_artifacts_unavailable
                            reload()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: IOException) {
                            notice = R.string.settings_owner_artifacts_error
                        } catch (_: IllegalArgumentException) {
                            notice = R.string.settings_owner_artifacts_error
                        } finally { working = false }
                    }
                }) {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_m3_archive_24,
                        label = stringResource(R.string.settings_owner_artifacts_keep),
                    )
                }
            }
        } else item { ArtifactNote(R.string.settings_owner_artifacts_unavailable) }
        item {
            Button(modifier = Modifier.fillMaxWidth(), enabled = !working, onClick = {
                if (working) return@Button
                working = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { archive.clearExpired() }
                        reload()
                    } catch (_: IOException) {
                        notice = R.string.settings_owner_artifacts_error
                    } finally { working = false }
                }
            }) {
                InlineIconLabel(
                    iconRes = R.drawable.ic_delete_24,
                    label = stringResource(R.string.settings_owner_artifacts_cleanup),
                )
            }
        }
    }
}

@Composable
private fun ArtifactNote(id: Int) {
    Text(
        text = stringResource(id),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
        style = MaterialTheme.typography.bodySmall,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ArtifactPreview(archive: OwnerArtifactArchive, row: OwnerArtifactArchive.Item) {
    var page by remember(row) { mutableStateOf(0) }
    var pages by remember(row) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(row) {
        pages = try {
            withContext(Dispatchers.IO) {
                archive.open(row.id)?.use { entry ->
                    val text = entry.data.decodeToString()
                    buildList {
                        var start = 0
                        while (start < text.length) {
                            var end = minOf(start + 240, text.length)
                            if (end < text.length && text[end - 1].isHighSurrogate()) end--
                            add(text.substring(start, end))
                            start = end
                        }
                    }
                }.orEmpty()
            }
        } catch (_: IOException) { emptyList() }
        kotlinx.coroutines.delay((row.expiresAt - System.currentTimeMillis()).coerceAtLeast(0L))
        pages = emptyList()
    }
    val content = pages ?: return
    if (content.isEmpty()) {
        ArtifactNote(R.string.settings_owner_artifacts_error)
        return
    }
    androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth()) {
        Text(content[page], style = MaterialTheme.typography.bodySmall)
        if (content.size > 1) {
            Text("${page + 1} / ${content.size}")
            FilledTonalButton(onClick = { page-- }, enabled = page > 0) { Text(stringResource(R.string.artifact_prev)) }
            FilledTonalButton(onClick = { page++ }, enabled = page < content.lastIndex) { Text(stringResource(R.string.artifact_next)) }
        }
    }
}
