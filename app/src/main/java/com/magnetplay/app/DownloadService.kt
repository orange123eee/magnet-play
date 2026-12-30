package com.magnetplay.app

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * Foreground data-sync service keeping libtorrent alive in background with live speed notification
 * and quick Pause All / Resume All / Stop controls.
 * Hardened against Android 14/15/OEM foreground-service policy exceptions so it never crashes the app.
 */
class DownloadService : Service(), TorrentEngine.Listener {

    private var latestSnaps: List<TaskSnapshot> = emptyList()
    private var latestDl: Long = 0L
    private var latestUl: Long = 0L
    private var latestDht: Long = 0L
    private var foregroundStarted: Boolean = false

    override fun onCreate() {
        super.onCreate()
        try {
            MagnetPlayApp.instance.engine.addListener(this)
            foregroundStarted = startForegroundSafe(buildNotification())
            if (!foregroundStarted) {
                stopSelf()
            }
        } catch (_: Throwable) {
            foregroundStarted = false
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundStarted) {
            foregroundStarted = startForegroundSafe(buildNotification())
            if (!foregroundStarted) {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        when (intent?.action) {
            ACTION_PAUSE_ALL -> MagnetPlayApp.instance.engine.pauseAll()
            ACTION_RESUME_ALL -> MagnetPlayApp.instance.engine.resumeAll()
            ACTION_STOP -> {
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Throwable) {
                }
                stopSelf()
                return START_NOT_STICKY
            }
        }
        updateNotification()
        return START_STICKY
    }

    override fun onSnapshotsUpdated(list: List<TaskSnapshot>, totalDl: Long, totalUl: Long, dht: Long) {
        latestSnaps = list
        latestDl = totalDl
        latestUl = totalUl
        latestDht = dht
        if (foregroundStarted) updateNotification()
    }

    override fun onEventToast(message: String) = Unit

    private fun startForegroundSafe(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            true
        } catch (_: Throwable) {
            // Fallback without type on older/quirky OEM ROMs
            try {
                startForeground(NOTIF_ID, notification)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    private fun updateNotification() {
        try {
            if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return
            NotificationManagerCompat.from(this).notify(NOTIF_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification(): Notification {
        val activeCount = latestSnaps.count { !it.isPaused && !it.isFinished }
        val pausedCount = latestSnaps.count { it.isPaused && !it.isFinished }
        val title = if (activeCount > 0) {
            "↓ ${FormatUtils.speed(latestDl)}  ·  ↑ ${FormatUtils.speed(latestUl)}"
        } else {
            "极速磁力播 · 后台待命"
        }
        val text = when {
            activeCount > 0 -> "$activeCount 个任务下载中 · DHT $latestDht 节点"
            pausedCount > 0 -> "$pausedCount 个任务已暂停 · 点击继续"
            else -> "暂无活跃下载任务"
        }

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseResumeAction = if (activeCount > 0) {
            NotificationCompat.Action(
                android.R.drawable.ic_media_pause,
                "全部暂停",
                servicePendingIntent(ACTION_PAUSE_ALL, 1)
            )
        } else {
            NotificationCompat.Action(
                android.R.drawable.ic_media_play,
                "全部继续",
                servicePendingIntent(ACTION_RESUME_ALL, 2)
            )
        }
        val stopAction = NotificationCompat.Action(
            android.R.drawable.ic_menu_close_clear_cancel,
            "关闭服务",
            servicePendingIntent(ACTION_STOP, 3)
        )

        return NotificationCompat.Builder(this, MagnetPlayApp.CHANNEL_DOWNLOAD)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(pauseResumeAction)
            .addAction(stopAction)
            .build()
    }

    private fun servicePendingIntent(action: String, reqCode: Int): PendingIntent {
        val i = Intent(this, DownloadService::class.java).setAction(action)
        return PendingIntent.getService(
            this, reqCode, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    override fun onDestroy() {
        try {
            MagnetPlayApp.instance.engine.removeListener(this)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIF_ID = 2101
        const val ACTION_START = "com.magnetplay.app.ACTION_START"
        const val ACTION_PAUSE_ALL = "com.magnetplay.app.ACTION_PAUSE_ALL"
        const val ACTION_RESUME_ALL = "com.magnetplay.app.ACTION_RESUME_ALL"
        const val ACTION_STOP = "com.magnetplay.app.ACTION_STOP"

        fun ensureRunning(context: Context) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !NotificationManagerCompat.from(context).areNotificationsEnabled()
                ) {
                    // Don't risk OEM FGS crash when notification permission is denied
                    return
                }
                val intent = Intent(context, DownloadService::class.java).setAction(ACTION_START)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Throwable) {
            }
        }
    }
}
