package com.example.myapplication.presentation.ui.settings

import android.content.ActivityNotFoundException
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.workspace.OwnerArtifactArchive
import com.example.myapplication.agent.workspace.OwnerArtifactExport
import com.example.myapplication.agent.workspace.OwnerArtifactExportStatus
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun OwnerArtifactsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val dependencies = remember(context) { RuntimeDependencies.from(context) }
    val archive = dependencies.ownerArtifacts
    val nativeOwner = dependencies.nativeRuntimeOwner()
    val snapshot = nativeOwner?.state?.collectAsState()?.value
    val boundSession = remember(nativeOwner) { snapshot?.activeSessionId }
    val canCapture = snapshot?.activeTask?.isExecuting == true &&
        boundSession != null && snapshot.activeSessionId == boundSession &&
        nativeOwner?.canRetainOwnerArtifact(boundSession) == true
    val scope = rememberCoroutineScope()
    var filename by remember { mutableStateOf("") }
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

    SettingsScreenScaffold(
        state = rememberTransformingLazyColumnState(), onBack = onBack,
        pinEdgeButton = true, showTimeText = false,
    ) { _ ->
        item { SettingsGroupLabel(stringResource(R.string.settings_owner_artifacts), alignment = androidx.compose.ui.Alignment.Center) }
        notice?.let { message -> item { ArtifactNote(message) } }
        if (loaded && rows.isEmpty() && notice == null) item {
            SettingsInfoRow(title = stringResource(R.string.settings_owner_artifacts_empty))
        }
        for (row in rows) item(key = row.id) {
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
                }) { Text(stringResource(R.string.settings_owner_artifacts_export_row, row.name, row.bytes)) }
        }
        item { ArtifactNote(R.string.settings_owner_artifacts_policy) }
        if (canCapture) {
            item {
                Text(stringResource(R.string.settings_owner_artifacts_name))
                BasicTextField(
                    value = filename,
                    onValueChange = { filename = it.take(96) },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item {
                Button(modifier = Modifier.fillMaxWidth(), enabled = filename.isNotBlank() && !working, onClick = {
                    val owner = nativeOwner ?: return@Button
                    val id = boundSession ?: return@Button
                    if (working) return@Button
                    val name = filename.trim()
                    working = true
                    scope.launch {
                        try {
                            notice = if (owner.retainOwnerArtifact(id, name, archive) != null) {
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
                }) { Text(stringResource(R.string.settings_owner_artifacts_keep)) }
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
            }) { Text(stringResource(R.string.settings_owner_artifacts_cleanup)) }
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
