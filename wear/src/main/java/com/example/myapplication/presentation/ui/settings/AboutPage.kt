package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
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
        rowSpacing = 4.dp,
    ) { motion ->
        item(key = "header") {
            SettingsHeaderRow(title = stringResource(R.string.settings_about), motion = motion, onBack = onBack)
        }
        item(key = "product") {
            TitleCard(
                shape = RoundedCornerShape(28.dp, 28.dp, 10.dp, 10.dp),
                title = {
                    CardHeaderRow(
                        iconRes = R.drawable.ic_m3_verified_24,
                        title = stringResource(R.string.app_name),
                        iconTint = MaterialTheme.colorScheme.primary,
                        titleColor = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.titleMedium,
                        iconSize = 20.dp,
                    )
                },
                subtitle = {
                    Text(
                        text = BuildConfig.VERSION_NAME,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                contentPadding = SettingsLayout.RowContentPadding,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        item(key = "author") {
            TitleCard(
                shape = RoundedCornerShape(10.dp, 10.dp, 28.dp, 28.dp),
                title = {
                    CardHeaderRow(
                        iconRes = R.drawable.ic_m3_info_24,
                        title = stringResource(R.string.settings_about_author),
                        iconTint = MaterialTheme.colorScheme.secondary,
                        titleColor = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.titleSmall,
                        iconSize = 18.dp,
                    )
                },
                content = {
                    Text(
                        text = "花开富贵1527\n(hkfg1527)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                contentPadding = SettingsLayout.RowContentPadding,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        item(key = "local-owner-tools") {
            FilledTonalButton(
                onClick = { ownerTools = true },
                modifier = Modifier.fillMaxWidth(),
                label = {
                    InlineIconLabel(
                        iconRes = R.drawable.ic_drawer_settings,
                        label = stringResource(R.string.settings_owner_tools),
                    )
                },
            )
        }
        item(key = "disclaimer") {
            ListHeader { Text(stringResource(R.string.settings_about_disclaimer)) }
        }
        val notices = listOf(
            R.string.settings_about_accuracy,
            R.string.settings_about_privacy,
            R.string.settings_about_risks,
            R.string.settings_about_cost,
            R.string.settings_about_warranty,
        )
        notices.forEachIndexed { index, id ->
            item(key = id) { AboutCard(stringResource(id), index, notices.lastIndex) }
        }
        item(key = "license") {
            ListHeader { Text(stringResource(R.string.settings_about_license)) }
        }
        license.forEachIndexed { index, text ->
            item(key = "mit-$index") { AboutCard(text, index, license.lastIndex) }
        }
    }
}

@Composable
private fun AboutCard(text: String, index: Int, last: Int) {
    val top = if (index == 0) 24.dp else 8.dp
    val bottom = if (index == last) 24.dp else 8.dp
    Card(
        shape = RoundedCornerShape(top, top, bottom, bottom),
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = SettingsLayout.RowContentPadding,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
