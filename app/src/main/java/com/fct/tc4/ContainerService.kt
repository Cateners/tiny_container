// ContainerService.kt -- This file is part of tiny_container.
//
// Copyright (C) 2026 Caten Hu
//
// Tiny Container is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published
// by the Free Software Foundation, either version 3 of the License,
// or any later version.
//
// Tiny Container is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty
// of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
// See the GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program.  If not, see http://www.gnu.org/licenses/.

package com.fct.tc4

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.fct.tc4.ui.main.MainActivity
import com.fct.tc4.ui.misc.ConfigManager
import com.fct.tc4.ui.page.Signal9Activity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * 容器前台服务：在容器启动/运行期间保持进程存活并显示常驻通知。
 */
class ContainerService : Service() {
    companion object {
        private const val TAG = "ContainerService"
        private const val ACTION_START = "com.fct.tc4.action.START_CONTAINER"
        private const val EXTRA_CODE = "container_code"

        private const val CHANNEL_ID = "container_status"
        private const val FOREGROUND_NOTIFICATION_ID = 1001
        private const val SIGNAL9_NOTIFICATION_ID = 1002
        private const val REQ_CONTENT = 1
        private const val REQ_STOP = 2
        private const val REQ_SIGNAL9 = 3

        fun start(context: Context, code: String) {
            val intent = Intent(context, ContainerService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CODE, code)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun canPostNotifications(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            return NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

        fun showSignal9Notification(context: Context) {
            if (!canPostNotifications(context)) return
            ensureChannel(context)
            val intent = Intent(context, Signal9Activity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                REQ_SIGNAL9,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(context.getString(R.string.tc4_notification_signal9_title))
                .setContentText(context.getString(R.string.tc4_notification_signal9_text))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .build()
            NotificationManagerCompat.from(context).notify(SIGNAL9_NOTIFICATION_ID, notification)
        }

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.tc4_notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.tc4_notification_channel_desc)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var isForeground = false

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        serviceScope.launch {
            ContainerManager.runState.drop(1).collect { state ->
                when (state) {
                    is ContainerRunState.Starting -> {
                        if (isForeground) {
                            updateNotification(state.name, starting = true)
                        } else {
                            enterForeground(state.name, starting = true)
                        }
                    }
                    is ContainerRunState.Running -> {
                        if (isForeground) {
                            updateNotification(state.name, starting = false)
                        } else {
                            enterForeground(state.name, starting = false)
                        }
                    }
                    ContainerRunState.Idle -> {
                        if (isForeground) {
                            ServiceCompat.stopForeground(this@ContainerService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                            isForeground = false
                        }
                        stopSelf()
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            return START_NOT_STICKY
        }
        val code = intent.getStringExtra(EXTRA_CODE)
        if (code.isNullOrEmpty()) {
            return START_NOT_STICKY
        }

        val currentCode = ContainerManager.activeCode
        if (currentCode != null && currentCode != code) {
            return START_NOT_STICKY
        }

        val name = resolveName(code)
        val starting = ContainerManager.runState.value !is ContainerRunState.Running
        if (!enterForeground(name, starting)) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        val accepted = ContainerManager.start(code)
        if (!accepted && ContainerManager.activeCode == null) {
            if (isForeground) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                isForeground = false
            }
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceScope.cancel()
        if (isForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isForeground = false
        }
        super.onDestroy()
    }

    private fun resolveName(code: String): String {
        val config = ConfigManager.load(code)
        return (config?.get("name") as? String)?.ifBlank { null } ?: code
    }

    private fun enterForeground(name: String, starting: Boolean): Boolean {
        val notification = buildNotification(name, starting)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        return try {
            ServiceCompat.startForeground(this, FOREGROUND_NOTIFICATION_ID, notification, type)
            isForeground = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            false
        }
    }

    private fun updateNotification(name: String, starting: Boolean) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(FOREGROUND_NOTIFICATION_ID, buildNotification(name, starting))
        } catch (e: Exception) {
            Log.w(TAG, "update notification failed", e)
        }
    }

    private fun buildNotification(name: String, starting: Boolean) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(
                getString(
                    if (starting) R.string.tc4_notification_starting_title
                    else R.string.tc4_notification_running_title,
                    name
                )
            )
            .setContentText(getString(R.string.tc4_notification_running_text))
            .setContentIntent(launcherPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.tc4_notification_stop_action), stopPendingIntent())
            .build()

    private fun launcherPendingIntent(): PendingIntent {
        // 模拟桌面图标切回任务：优先恢复已有任务与顶层 Activity
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setClass(this@ContainerService, MainActivity::class.java)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        return PendingIntent.getActivity(
            this,
            REQ_CONTENT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun stopPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_STOP_CONTAINER_CONFIRM
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            this,
            REQ_STOP,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
