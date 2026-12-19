package com.example.myapplication.presentation.ui.settings

import android.Manifest
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.example.myapplication.R

/** Call from a user toggle. Disabling never requires permission. */
@Composable
internal fun rememberBackgroundTaskNotifications(onChanged: (Boolean) -> Unit): (Boolean) -> Unit {
    val context = LocalContext.current
    val permission = Manifest.permission.POST_NOTIFICATIONS
    fun onPermissionResult(granted: Boolean) {
        onChanged(granted)
        if (!granted) Toast.makeText(context, R.string.settings_background_denied, Toast.LENGTH_LONG).show()
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(), ::onPermissionResult
    )
    return { enabled ->
        when {
            !enabled -> onChanged(false)
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> {
                val manager = context.getSystemService(NotificationManager::class.java)
                onPermissionResult(manager?.areNotificationsEnabled() == true)
            }
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED -> onChanged(true)
            else -> launcher.launch(permission)
        }
    }
}
