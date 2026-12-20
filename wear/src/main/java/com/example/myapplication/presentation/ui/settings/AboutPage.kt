package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.example.myapplication.BuildConfig
import com.example.myapplication.R

@Composable
internal fun AboutPage(onBack: () -> Unit) {
    var ownerTools by remember { mutableStateOf(false) }
    if (ownerTools) {
        OwnerToolsPage(onBack = { ownerTools = false })
        return
    }
    val resources = LocalContext.current.resources
    val license = remember(resources) {
        resources.openRawResource(R.raw.mit_license).bufferedReader().use { file ->
            file.readText().trim().split(Regex("\\r?\\n\\r?\\n")).map { it.lines().joinToString(" ") }
        }
    }
    SettingsScreenScaffold(
        state = rememberTransformingLazyColumnState(),
        onBack = onBack,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "header") {
            SettingsHeaderRow(title = stringResource(R.string.settings_about), motion = motion, onBack = onBack)
        }
        item(key = "product") {
            Text(
                text = stringResource(R.string.app_name) + "\n" + BuildConfig.VERSION_NAME,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        item(key = "author") {
            Text(
                text = stringResource(R.string.settings_about_author) + "\n花开富贵1527\n(hkfg1527)",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        item(key = "local-owner-tools") {
            SettingsNavRow(
                title = stringResource(R.string.settings_owner_tools), value = "",
                onClick = { ownerTools = true },
            )
        }
        item(key = "disclaimer") { SettingsGroupLabel(stringResource(R.string.settings_about_disclaimer)) }
        listOf(
            R.string.settings_about_accuracy,
            R.string.settings_about_privacy,
            R.string.settings_about_risks,
            R.string.settings_about_cost,
            R.string.settings_about_warranty,
        ).forEach { id ->
            item(key = id) { AboutParagraph(stringResource(id)) }
        }
        item(key = "license") { SettingsGroupLabel(stringResource(R.string.settings_about_license)) }
        license.forEachIndexed { index, text ->
            item(key = "mit-$index") { AboutParagraph(text) }
        }
    }
}

@Composable
private fun AboutParagraph(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
    )
}
