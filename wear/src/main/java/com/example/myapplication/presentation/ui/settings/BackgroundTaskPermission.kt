package com.example.myapplication.presentation.ui.settings

import androidx.compose.runtime.Composable

/** Only request permission when the user opts in. Dismissal never enables background work. */
@Composable
internal fun rememberBackgroundTaskToggle(store: SettingsStore, onChanged: () -> Unit): (Boolean) -> Unit {
    return rememberBackgroundTaskNotifications { enabled ->
        store.applyToggle(SettingsKey.BACKGROUND_TASKS, enabled)
        onChanged()
    }
}
