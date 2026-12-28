package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.session.LegacyCandidateCheck
import com.example.myapplication.agent.session.LegacyMigrationBatch
import com.example.myapplication.agent.session.LegacyMigrationPreflight
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LegacyHistoryMaintenancePage(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { RuntimeDependencies.from(context).sessions }
    val scope = rememberCoroutineScope()
    var plan by remember(store) { mutableStateOf<LegacyMigrationPreflight?>(null) }
    var progress by remember(store) { mutableStateOf<LegacyMigrationBatch?>(null) }
    var job by remember(store) { mutableStateOf<Job?>(null) }
    var verification by remember(store) { mutableStateOf<LegacyCandidateCheck?>(null) }
    var failure by remember(store) { mutableStateOf(false) }
    var checked by remember(store) { mutableStateOf(false) }
    suspend fun preflight() {
        plan = withContext(Dispatchers.IO) {
            val owner = coroutineContext
            try {
                store.legacyMigrationPreflight { owner.ensureActive(); false }
            } catch (_: IOException) {
                null
            }
        }
        checked = true
    }
    suspend fun verifyCandidate() {
        verification = withContext(Dispatchers.IO) {
            val owner = coroutineContext
            store.verifyLegacyCandidate { owner.ensureActive(); false }
        }
    }

    LaunchedEffect(store) {
        preflight()
        if (plan?.hasStaging == true) verifyCandidate()
    }

    SettingsScreenScaffold(state = rememberTransformingLazyColumnState(), onBack = onBack) { motion ->
        item {
            SettingsHeaderRow(
                title = stringResource(R.string.settings_legacy_history_title),
                motion = motion,
                onBack = onBack,
            )
        }
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                contentPadding = SettingsLayout.RowContentPadding,
            ) {
                CardHeaderRow(
                    iconRes = R.drawable.ic_m3_archive_24,
                    title = stringResource(R.string.settings_legacy_history_unmodified),
                    iconTint = MaterialTheme.colorScheme.primary,
                    titleColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    iconSize = 18.dp,
                    maxLines = Int.MAX_VALUE,
                )
            }
        }
        val selected = plan
        val last = progress
        if (!checked) item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                contentPadding = SettingsLayout.RowContentPadding,
            ) {
                CardHeaderRow(
                    iconRes = R.drawable.ic_m3_history_24,
                    title = stringResource(R.string.settings_legacy_history_checking),
                    iconTint = MaterialTheme.colorScheme.primary,
                    titleColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    iconSize = 18.dp,
                    maxLines = Int.MAX_VALUE,
                )
            }
        } else if (selected == null) item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                contentPadding = SettingsLayout.RowContentPadding,
            ) {
                CardHeaderRow(
                    iconRes = R.drawable.ic_m3_warning_24,
                    title = stringResource(R.string.settings_legacy_history_invalid),
                    iconTint = MaterialTheme.colorScheme.error,
                    titleColor = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    iconSize = 18.dp,
                    maxLines = Int.MAX_VALUE,
                )
            }
        }
        if (selected != null) {
            val mib = 1024L * 1024
            val recommendedMb = (selected.recommendedBytes + mib - 1) / mib
            val availableMb = selected.availableBytes / mib
            val spaceLow = !selected.canStart
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CardHeaderRow(
                            iconRes = R.drawable.ic_m3_storage_24,
                            title = stringResource(
                                R.string.settings_legacy_history_preflight,
                                selected.total,
                                recommendedMb,
                                availableMb,
                            ),
                            iconTint = if (spaceLow) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            titleColor = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodySmall,
                            iconSize = 18.dp,
                            maxLines = Int.MAX_VALUE,
                        )
                        if (selected.recommendedBytes > 0L) {
                            QuotaProgressBar(
                                used = selected.availableBytes,
                                total = selected.recommendedBytes,
                                fillColor = if (spaceLow) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = stringResource(R.string.settings_legacy_history_destination, selected.candidateLocation),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (spaceLow) item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                ) {
                    CardHeaderRow(
                        iconRes = R.drawable.ic_m3_warning_24,
                        title = stringResource(R.string.settings_legacy_history_space),
                        iconTint = MaterialTheme.colorScheme.error,
                        titleColor = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        iconSize = 18.dp,
                        maxLines = Int.MAX_VALUE,
                    )
                }
            }
        }
        if (failure) item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                contentPadding = SettingsLayout.RowContentPadding,
            ) {
                CardHeaderRow(
                    iconRes = R.drawable.ic_m3_warning_24,
                    title = stringResource(R.string.settings_legacy_history_failed),
                    iconTint = MaterialTheme.colorScheme.error,
                    titleColor = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    iconSize = 18.dp,
                    maxLines = Int.MAX_VALUE,
                )
            }
        }
        when (val result = verification) {
            is LegacyCandidateCheck.Verified -> item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                ) {
                    CardHeaderRow(
                        iconRes = R.drawable.ic_m3_verified_24,
                        title = stringResource(
                            R.string.settings_legacy_history_verified,
                            result.sessions,
                            result.toolRecords,
                            result.storedImages,
                            result.missingImages,
                        ),
                        iconTint = MaterialTheme.colorScheme.primary,
                        titleColor = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodySmall,
                        iconSize = 18.dp,
                        maxLines = Int.MAX_VALUE,
                    )
                }
            }
            LegacyCandidateCheck.SourceChanged -> item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                ) {
                    CardHeaderRow(
                        iconRes = R.drawable.ic_m3_warning_24,
                        title = stringResource(R.string.settings_legacy_history_changed),
                        iconTint = MaterialTheme.colorScheme.error,
                        titleColor = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        iconSize = 18.dp,
                        maxLines = Int.MAX_VALUE,
                    )
                }
            }
            LegacyCandidateCheck.Invalid -> item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = SettingsLayout.RowContentPadding,
                ) {
                    CardHeaderRow(
                        iconRes = R.drawable.ic_m3_warning_24,
                        title = stringResource(R.string.settings_legacy_history_candidate_invalid),
                        iconTint = MaterialTheme.colorScheme.error,
                        titleColor = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        iconSize = 18.dp,
                        maxLines = Int.MAX_VALUE,
                    )
                }
            }
            else -> Unit
        }
        if (last != null) item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                contentPadding = SettingsLayout.RowContentPadding,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CardHeaderRow(
                        iconRes = if (last.stagedComplete) R.drawable.ic_m3_verified_24 else R.drawable.ic_m3_archive_24,
                        title = stringResource(
                            if (last.stagedComplete) R.string.settings_legacy_history_ready
                            else R.string.settings_legacy_history_progress,
                            last.migrated,
                            last.total,
                        ),
                        iconTint = MaterialTheme.colorScheme.primary,
                        titleColor = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodySmall,
                        iconSize = 18.dp,
                        maxLines = Int.MAX_VALUE,
                    )
                    QuotaProgressBar(
                        used = last.migrated.toLong(),
                        total = last.total.toLong(),
                    )
                }
            }
        }
        if (job != null) item {
            Button(modifier = Modifier.fillMaxWidth(), onClick = { job?.cancel() }) {
                InlineIconLabel(
                    iconRes = R.drawable.ic_close_24,
                    label = stringResource(R.string.settings_legacy_history_cancel),
                )
            }
        } else if (selected?.canStart == true && last?.stagedComplete != true &&
            (verification == null || verification == LegacyCandidateCheck.Missing)
        ) item {
            Button(modifier = Modifier.fillMaxWidth(), onClick = {
                if (job != null) return@Button
                failure = false
                job = scope.launch {
                    try {
                        do {
                            val next = withContext(Dispatchers.IO) {
                                val owner = coroutineContext
                                store.prepareLegacyMigrationBatch(4, selected.fingerprint) {
                                    owner.ensureActive(); false
                                }.getOrThrow()
                            }
                            progress = next
                        } while (!next.stagedComplete)
                        verifyCandidate()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IOException) {
                        failure = true
                        preflight()
                    } finally {
                        job = null
                    }
                }
            }) {
                InlineIconLabel(
                    iconRes = R.drawable.ic_m3_archive_24,
                    label = stringResource(R.string.settings_legacy_history_confirm),
                )
            }
        }
    }
}
