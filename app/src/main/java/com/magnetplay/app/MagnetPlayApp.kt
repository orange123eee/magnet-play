package com.magnetplay.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class MagnetPlayApp : Application() {

    lateinit var repo: TaskRepository
        private set

    lateinit var engine: TorrentEngine
        private set

    lateinit var streamServer: LocalStreamServer
        private set

    lateinit var updater: AppUpdater
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannels()
        repo = TaskRepository(this)
        engine = TorrentEngine(this, repo)
        streamServer = LocalStreamServer(engine)
        updater = AppUpdater(this)
        engine.startAsync()
        streamServer.start()
        TrackerBooster.refreshIfStaleAsync(this) {
            engine.boostTrackers(null)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val dlChannel = NotificationChannel(
                CHANNEL_DOWNLOAD,
                "磁力下载服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "显示后台磁力下载速度与任务状态"
                setShowBadge(false)
            }
            nm.createNotificationChannel(dlChannel)
        }
    }

    override fun onTerminate() {
        streamServer.stop()
        engine.shutdown()
        super.onTerminate()
    }

    companion object {
        const val CHANNEL_DOWNLOAD = "magnetplay_download"

        @Volatile
        lateinit var instance: MagnetPlayApp
            private set
    }
}
