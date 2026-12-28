package com.example.myapplication.presentation.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.example.myapplication.R
import com.example.myapplication.agent.runtime.runtimeNotificationsAvailable

/** Call from a user toggle. Disabling never requires permission. */
@Composable
internal fun rememberBackgroundTaskNotifications(onChanged: (Boolean) -> Unit): (Boolean) -> Unit {
    val context = LocalContext.current
    val permission = Manifest.permission.POST_NOTIFICATIONS
    fun onPermissionResult(granted: Boolean) {
        val enabled = granted && runtimeNotificationsAvailable(context)
        onChanged(enabled)
        if (!enabled) Toast.makeText(context, R.string.settings_background_denied, Toast.LENGTH_LONG).show()
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(), ::onPermissionResult
    )
    return { enabled ->
        when {
            !enabled -> onChanged(false)
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> {
                onPermissionResult(runtimeNotificationsAvailable(context))
            }
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED -> onPermissionResult(true)
            else -> launcher.launch(permission)
        }
    }
}
