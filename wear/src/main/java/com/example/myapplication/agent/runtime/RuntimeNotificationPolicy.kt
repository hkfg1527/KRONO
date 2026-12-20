package com.example.myapplication.agent.runtime

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

internal data class RuntimeNotificationPlan(val keepHost: Boolean, val showTaskCounts: Boolean)

internal fun runtimeNotificationPlan(consoleRequested: Boolean, optedIn: Boolean, canNotify: Boolean,
    running: Int, waiting: Int): RuntimeNotificationPlan {
    val hosting = optedIn && canNotify && (running > 0 || waiting > 0)
    return RuntimeNotificationPlan(keepHost = consoleRequested || hosting, showTaskCounts = hosting)
}

internal fun runtimeNotificationsAvailable(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (!manager.areNotificationsEnabled()) return false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        manager.getNotificationChannel(CONSOLE_NOTIFICATION_CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
    ) return false
    return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}
