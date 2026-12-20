package com.example.myapplication.presentation.ui.settings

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
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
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

    SettingsScreenScaffold(state = rememberTransformingLazyColumnState(), onBack = onBack) { _ ->
        item { Text(stringResource(R.string.settings_legacy_history_title)) }
        item { Text(stringResource(R.string.settings_legacy_history_unmodified)) }
        val selected = plan
        val last = progress
        if (!checked) item { Text(stringResource(R.string.settings_legacy_history_checking)) }
        else if (selected == null) item { Text(stringResource(R.string.settings_legacy_history_invalid)) }
        if (selected != null) {
            val mib = 1024L * 1024
            item {
                Text(stringResource(R.string.settings_legacy_history_preflight, selected.total,
                    (selected.recommendedBytes + mib - 1) / mib, selected.availableBytes / mib))
            }
            item { Text(stringResource(R.string.settings_legacy_history_destination, selected.candidateLocation)) }
            if (!selected.canStart) item { Text(stringResource(R.string.settings_legacy_history_space)) }
        }
        if (failure) item { Text(stringResource(R.string.settings_legacy_history_failed)) }
        when (val result = verification) {
            is LegacyCandidateCheck.Verified -> item {
                Text(stringResource(R.string.settings_legacy_history_verified,
                    result.sessions, result.toolRecords, result.storedImages, result.missingImages))
            }
            LegacyCandidateCheck.SourceChanged -> item {
                Text(stringResource(R.string.settings_legacy_history_changed))
            }
            LegacyCandidateCheck.Invalid -> item {
                Text(stringResource(R.string.settings_legacy_history_candidate_invalid))
            }
            else -> Unit
        }
        if (last != null) item {
            Text(stringResource(if (last.stagedComplete) R.string.settings_legacy_history_ready
                else R.string.settings_legacy_history_progress, last.migrated, last.total))
        }
        if (job != null) item {
            Button(modifier = Modifier.fillMaxWidth(), onClick = { job?.cancel() }) {
                Text(stringResource(R.string.settings_legacy_history_cancel))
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
            }) { Text(stringResource(R.string.settings_legacy_history_confirm)) }
        }
    }
}
