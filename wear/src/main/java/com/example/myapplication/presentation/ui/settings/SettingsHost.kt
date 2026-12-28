package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import kotlinx.coroutines.CancellationException
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.myapplication.agent.RuntimeDependencies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.example.myapplication.appearance.SettingsStyle
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme

/**
 * 设置页的入口：按外观档位选一套外壳，并以 [WearMaterialTheme] 统一下发莫奈动态配色。
 *
 * 两套外壳共用同一份数据（[SettingsSpec] / [SettingsStore]），这里只做二选一。
 * 先经 [AppearanceBootstrap.ensure] 同步 [AppearanceStore] 持久化状态到运行时镜像，
 * 再由 [WearMaterialTheme]（底层衔接 `monetSchemeOf`）包裹整套设置流程，
 * 保持 OLED 纯黑背景与高饱和度莫奈容器层级。
 */
@Composable
fun SettingsHost(
    onBack: () -> Unit,
    initialSection: SettingsSectionId? = null,
) {
    val context = LocalContext.current
    AppearanceBootstrap.ensure(context)
    val style = WearAppearance.style
    val store = remember(context, style) { SettingsStore(context) }
    var initial by remember(store) { mutableStateOf<SettingsValues?>(null) }
    var failed by remember(store) { mutableStateOf(false) }
    var retry by remember(store) { mutableStateOf(0) }
    // The first snapshot reads memory, network interfaces and extension metadata.
    // Do not mount interactive controls until it is ready, so it cannot overwrite edits.
    LaunchedEffect(store, retry) {
        failed = false
        try {
            initial = withContext(Dispatchers.IO) { store.uiSnapshot() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            DiagnosticLogBuffer.record("E", "Settings", failure.javaClass.simpleName)
            failed = true
        }
    }
    var migrationAvailable by remember(context) { mutableStateOf(false) }
    LaunchedEffect(context) {
        migrationAvailable = withContext(Dispatchers.IO) {
            val owner = coroutineContext
            try {
                RuntimeDependencies.from(context).sessions.legacyMigrationPreflight {
                    owner.ensureActive()
                    false
                } != null
            } catch (_: java.io.IOException) {
                false
            }
        }
    }

    WearMaterialTheme {
        val values = initial
        if (values == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (failed) {
                    Button(onClick = { retry++ }) { Text(stringResource(R.string.ui_history_retry)) }
                } else {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp))
                }
            }
        } else when (style) {
            SettingsStyle.TERMINAL -> TerminalSettingsScreen(
                store = store, onBack = onBack, migrationAvailable = migrationAvailable, initialValues = values,
            )
            SettingsStyle.M3E -> M3ESettingsScreen(
                store = store, onBack = onBack, initialSection = initialSection,
                migrationAvailable = migrationAvailable, initialValues = values,
            )
        }
    }
}
