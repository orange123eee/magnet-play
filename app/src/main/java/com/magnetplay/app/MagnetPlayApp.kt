package com.magnetplay.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
        installCrashLogger()
        createNotificationChannels()
        repo = TaskRepository(this)
        engine = TorrentEngine(this, repo)
        streamServer = LocalStreamServer(engine)
        updater = AppUpdater(this)
        engine.startAsync()
        try {
            streamServer.start()
        } catch (_: Throwable) {
        }
        TrackerBooster.refreshIfStaleAsync(this) {
            engine.boostTrackers(null)
        }
    }

    private fun installCrashLogger() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val header = "MagnetPlay v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n" +
                    "Time: $ts\n" +
                    "Device: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n" +
                    "ABI: ${Build.SUPPORTED_ABIS.joinToString(",")}\n" +
                    "Thread: ${thread.name}\n\n"
                crashLogFile(this).writeText(header + sw.toString().take(12_000), Charsets.UTF_8)
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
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
            } catch (_: Throwable) {
            }
        }
    }

    override fun onTerminate() {
        try {
            streamServer.stop()
        } catch (_: Throwable) {
        }
        try {
            engine.shutdown()
        } catch (_: Throwable) {
        }
        super.onTerminate()
    }

    companion object {
        const val CHANNEL_DOWNLOAD = "magnetplay_download"

        @Volatile
        lateinit var instance: MagnetPlayApp
            private set

        fun crashLogFile(context: android.content.Context): File =
            File(context.filesDir, "last_crash.txt")
    }
}
