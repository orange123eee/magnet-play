package com.magnetplay.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class SavedTaskMeta(
    val infoHash: String,
    val magnetUri: String,
    val name: String,
    val saveDir: String,
    val addedAt: Long,
    val isPaused: Boolean,
    val isSequential: Boolean,
    val torrentFilePath: String = ""
)

/** Persistent JSON storage for tasks, resume files, playback positions, and app settings. */
class TaskRepository(context: Context) {
    private val appContext = context.applicationContext
    private val tasksFile = File(appContext.filesDir, "tasks.json")
    private val metaDir = File(appContext.filesDir, "torrents").apply { mkdirs() }
    private val settingsPrefs = appContext.getSharedPreferences("magnetplay_settings", Context.MODE_PRIVATE)
    private val posPrefs = appContext.getSharedPreferences("magnetplay_positions", Context.MODE_PRIVATE)
    private val lock = Any()

    fun torrentFileFor(infoHash: String): File = File(metaDir, "${infoHash.lowercase()}.torrent")
    fun resumeFileFor(infoHash: String): File = File(metaDir, "${infoHash.lowercase()}.resume")

    fun loadTasks(): List<SavedTaskMeta> = synchronized(lock) {
        if (!tasksFile.isFile) return emptyList()
        return try {
            val arr = JSONArray(tasksFile.readText(Charsets.UTF_8))
            val out = ArrayList<SavedTaskMeta>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val hash = o.optString("infoHash", "").lowercase().trim()
                if (hash.isBlank()) continue
                out.add(
                    SavedTaskMeta(
                        infoHash = hash,
                        magnetUri = o.optString("magnetUri", ""),
                        name = o.optString("name", hash.take(10)),
                        saveDir = o.optString("saveDir", ""),
                        addedAt = o.optLong("addedAt", System.currentTimeMillis()),
                        isPaused = o.optBoolean("isPaused", false),
                        isSequential = o.optBoolean("isSequential", false),
                        torrentFilePath = o.optString("torrentFilePath", "")
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveTasks(tasks: List<SavedTaskMeta>) = synchronized(lock) {
        val arr = JSONArray()
        for (t in tasks) {
            arr.put(
                JSONObject().apply {
                    put("infoHash", t.infoHash)
                    put("magnetUri", t.magnetUri)
                    put("name", t.name)
                    put("saveDir", t.saveDir)
                    put("addedAt", t.addedAt)
                    put("isPaused", t.isPaused)
                    put("isSequential", t.isSequential)
                    put("torrentFilePath", t.torrentFilePath)
                }
            )
        }
        val tmp = File(tasksFile.parentFile, ".tasks.json.tmp")
        tmp.writeText(arr.toString(2), Charsets.UTF_8)
        if (!tmp.renameTo(tasksFile)) {
            try {
                tmp.copyTo(tasksFile, overwrite = true)
            } finally {
                tmp.delete()
            }
        }
    }

    fun deleteMetaFiles(infoHash: String) {
        try {
            torrentFileFor(infoHash).delete()
        } catch (_: Exception) {
        }
        try {
            resumeFileFor(infoHash).delete()
        } catch (_: Exception) {
        }
    }

    fun loadSettings(): AppSettings {
        return AppSettings(
            maxConcurrent = settingsPrefs.getInt("maxConcurrent", 4).coerceIn(1, 8),
            downloadLimitKbps = settingsPrefs.getInt("downloadLimitKbps", 0).coerceAtLeast(0),
            uploadLimitKbps = settingsPrefs.getInt("uploadLimitKbps", 0).coerceAtLeast(0),
            connectionsLimit = settingsPrefs.getInt("connectionsLimit", 200).coerceIn(40, 500),
            autoBoostTrackers = settingsPrefs.getBoolean("autoBoostTrackers", true),
            wifiOnly = settingsPrefs.getBoolean("wifiOnly", false),
            autoDetectClipboard = settingsPrefs.getBoolean("autoDetectClipboard", true),
            sequentialByDefault = settingsPrefs.getBoolean("sequentialByDefault", false)
        )
    }

    fun saveSettings(s: AppSettings) {
        settingsPrefs.edit()
            .putInt("maxConcurrent", s.maxConcurrent.coerceIn(1, 8))
            .putInt("downloadLimitKbps", s.downloadLimitKbps.coerceAtLeast(0))
            .putInt("uploadLimitKbps", s.uploadLimitKbps.coerceAtLeast(0))
            .putInt("connectionsLimit", s.connectionsLimit.coerceIn(40, 500))
            .putBoolean("autoBoostTrackers", s.autoBoostTrackers)
            .putBoolean("wifiOnly", s.wifiOnly)
            .putBoolean("autoDetectClipboard", s.autoDetectClipboard)
            .putBoolean("sequentialByDefault", s.sequentialByDefault)
            .apply()
    }

    fun savePlaybackPosition(infoHash: String, fileIndex: Int, positionMs: Long) {
        if (positionMs < 3000L) return
        posPrefs.edit().putLong("${infoHash.lowercase()}:$fileIndex", positionMs).apply()
    }

    fun loadPlaybackPosition(infoHash: String, fileIndex: Int): Long {
        return posPrefs.getLong("${infoHash.lowercase()}:$fileIndex", 0L)
    }

    fun savePlaybackSpeed(speed: Float) {
        settingsPrefs.edit().putFloat("playbackSpeed", speed.coerceIn(0.5f, 3.0f)).apply()
    }

    fun loadPlaybackSpeed(): Float {
        return settingsPrefs.getFloat("playbackSpeed", 1.0f).coerceIn(0.5f, 3.0f)
    }

    fun saveAspectMode(modeIdx: Int) {
        settingsPrefs.edit().putInt("aspectMode", modeIdx.coerceIn(0, 2)).apply()
    }

    fun loadAspectMode(): Int {
        return settingsPrefs.getInt("aspectMode", 0).coerceIn(0, 2)
    }
}
