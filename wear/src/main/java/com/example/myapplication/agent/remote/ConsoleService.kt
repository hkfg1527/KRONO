package com.example.myapplication.agent.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.example.myapplication.agent.SettingsChangeBus
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.profile.DeviceGuardMonitor
import com.example.myapplication.agent.profile.DeviceGuardState
import com.example.myapplication.agent.profile.ThermalPressure
import com.example.myapplication.agent.runtime.CONSOLE_NOTIFICATION_CHANNEL_ID
import com.example.myapplication.agent.runtime.RuntimeNotificationText
import com.example.myapplication.agent.runtime.runtimeNotificationPlan
import com.example.myapplication.agent.runtime.runtimeNotificationsAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 网页控制台与后台任务的共享宿主前台服务：复用单条常驻通知同时展示端口与活跃/待审批任务数，
 * 避免在圆表上叠出多条常驻通知。
 */
class ConsoleService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var consoleRequested = false
    private var server: ConsoleServer? = null
    private var guardMonitor: DeviceGuardMonitor? = null
    private val dependencies by lazy { RuntimeDependencies.from(applicationContext) }
    private var latestStartId = 0
    private var notificationReceiverRegistered = false
    private val notificationChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (latestStartId <= 0) return
            val now = dependencies.runtime.state.value
            refreshNotification(now.runningTaskCount, now.waitingApprovalCount, latestStartId)
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, buildNotification("KRONO", "启动中"))
        val monitor = DeviceGuardMonitor(applicationContext).also {
            guardMonitor = it
            it.start()
            guardUpdates.value = it.state.value
        }
        serviceScope.launch {
            monitor.state.collect { guard ->
                val previous = guardUpdates.value
                guardUpdates.value = guard
                val thermalChanged = isThermalProtectionActive(previous?.thermalPressure) !=
                    isThermalProtectionActive(guard.thermalPressure)
                if (thermalChanged && latestStartId > 0) {
                    val now = dependencies.runtime.state.value
                    refreshNotification(now.runningTaskCount, now.waitingApprovalCount, latestStartId)
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val filter = IntentFilter(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED).apply {
                addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(notificationChanges, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(notificationChanges, filter)
            }
            notificationReceiverRegistered = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Task hosting never constructs or binds a ConsoleServer. Only its existing
        // explicit launch path can request the LAN listener.
        if (intent?.action == ACTION_STOP_CONSOLE) {
            // Only close the LAN listener. The runtime may still need the foreground host.
            setUserStopped(prefs(applicationContext), true)
            server?.stop()
            server = null
            consoleRequested = false
        } else if (intent?.action == ACTION_START_CONSOLE && !consoleRequested) {
            setUserStopped(prefs(applicationContext), false)
            server = ConsoleServer.create(applicationContext).also { it.start() }
            consoleRequested = server?.isRunning == true
        }
        latestStartId = startId
        val startSnapshot = dependencies.runtime.state.value
        refreshNotification(startSnapshot.runningTaskCount, startSnapshot.waitingApprovalCount, startId)
        observeRuntimeTasks()
        return if (consoleRequested) START_REDELIVER_INTENT else START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        guardMonitor?.stop()
        guardMonitor = null
        guardUpdates.value = null
        if (notificationReceiverRegistered) unregisterReceiver(notificationChanges)
        server?.let { runCatching { it.stop() } }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private var observer: kotlinx.coroutines.Job? = null

    private fun observeRuntimeTasks() {
        if (observer?.isActive == true) return
        observer = serviceScope.launch {
            combine(dependencies.runtime.state, SettingsChangeBus.revision) { snapshot, _ ->
                Triple(snapshot.runningTaskCount, snapshot.waitingApprovalCount,
                    dependencies.preferences.backgroundTasksEnabled)
            }.distinctUntilChanged().collect { (running, waiting, _) ->
                refreshNotification(running, waiting, latestStartId)
            }
        }
    }

    private fun refreshNotification(running: Int, waiting: Int, startId: Int) {
        val plan = runtimeNotificationPlan(consoleRequested, dependencies.preferences.backgroundTasksEnabled,
            runtimeNotificationsAvailable(this), running, waiting)
        if (!plan.keepHost) {
            stopSelfResult(startId)
            return
        }
        val includeTasks = plan.showTaskCounts
        val baseContent = RuntimeNotificationText.content(
            server?.port ?: -1, running, waiting, includeTasks, consoleRequested
        )
        val content = if (isThermalProtectionActive(guardUpdates.value?.thermalPressure)) {
            "过温保护中 · $baseContent"
        } else {
            baseContent
        }
        val manager = getSystemService(NotificationManager::class.java)
        runCatching { manager?.notify(NOTIFICATION_ID, buildNotification(
            title = RuntimeNotificationText.title(running, waiting, includeTasks, consoleRequested),
            content = content
        )) }.onFailure { Log.w(TAG, "更新控制台状态通知失败：" + it.javaClass.simpleName) }
    }

    private fun isThermalProtectionActive(pressure: ThermalPressure?): Boolean =
        pressure == ThermalPressure.SEVERE || pressure == ThermalPressure.CRITICAL

    private fun buildNotification(title: String, content: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CONSOLE_NOTIFICATION_CHANNEL_ID,
                "KRONO 运行状态",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "保持手机浏览器可以访问手表上的控制台并展示后台任务状态" }
            manager?.createNotificationChannel(channel)
        }
        val openRuntime = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            Intent(this, com.example.myapplication.presentation.MainActivity::class.java).apply {
                action = ACTION_OPEN_RUNTIME
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CONSOLE_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(openRuntime)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 4711
        private const val TAG = "ConsoleService"
        private const val ACTION_STOP_CONSOLE = "krono.action.STOP_CONSOLE"
        private const val ACTION_START_CONSOLE = "krono.action.START_CONSOLE"
        private const val ACTION_HOST_TASKS = "krono.action.HOST_TASKS"
        private const val ACTION_OPEN_RUNTIME = "krono.action.OPEN_RUNTIME"
        internal const val PREFS_NAME = ConsoleTokenStore.PREFS_NAME
        internal const val KEY_USER_STOPPED = "console_user_stopped"

        private val guardUpdates = MutableStateFlow<DeviceGuardState?>(null)
        internal val guardState = guardUpdates.asStateFlow()

        internal fun prefs(context: Context): SharedPreferences =
            (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        internal fun isUserStopped(prefs: SharedPreferences): Boolean =
            prefs.getBoolean(KEY_USER_STOPPED, false)

        internal fun setUserStopped(prefs: SharedPreferences, stopped: Boolean) {
            prefs.edit().putBoolean(KEY_USER_STOPPED, stopped).apply()
        }

        fun shouldAutoStart(context: Context): Boolean = !isUserStopped(prefs(context))

        fun currentGuardState(): DeviceGuardState? = guardUpdates.value

        fun start(context: Context) {
            setUserStopped(prefs(context), false)
            launch(context, ACTION_START_CONSOLE)
        }

        fun hostTasks(context: Context) {
            launch(context, ACTION_HOST_TASKS)
        }

        private fun launch(context: Context, action: String) {
            val intent = Intent(context, ConsoleService::class.java).setAction(action)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "启动控制台前台服务失败：" + e.javaClass.simpleName)
            }
        }

        fun stop(context: Context) {
            setUserStopped(prefs(context), true)
            launch(context, ACTION_STOP_CONSOLE)
        }
    }
}
