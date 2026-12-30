package com.magnetplay.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class UpdateInfo(
    val versionName: String,
    val versionCode: Int,
    val apkUrl: String,
    val apkSha256: String,
    val notes: String,
    val hasUpdate: Boolean
)

/** Checks GitHub Release update.json and performs SHA-256 verified in-app APK upgrade. */
class AppUpdater(private val context: Context) {

    fun check(): UpdateInfo {
        var conn: HttpURLConnection? = null
        try {
            val url = URL("$UPDATE_MANIFEST_URL?t=${System.currentTimeMillis()}")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "MagnetPlay/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Cache-Control", "no-cache")
            }
            if (conn.responseCode !in 200..299) {
                throw RuntimeException("HTTP ${conn.responseCode}")
            }
            val obj = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).readText())
            val remoteCode = obj.optInt("version_code", BuildConfig.VERSION_CODE)
            val remoteName = obj.optString("version_name", BuildConfig.VERSION_NAME)
            val apkUrl = obj.optString("apk_url", "")
            val sha = obj.optString("apk_sha256", "").lowercase()
            val notes = obj.optString("notes", "")
            val hasUpdate = remoteCode > BuildConfig.VERSION_CODE && apkUrl.isNotBlank()
            return UpdateInfo(remoteName, remoteCode, apkUrl, sha, notes, hasUpdate)
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    fun downloadAndInstall(
        info: UpdateInfo,
        onProgress: (percent: Int, downloaded: Long, total: Long) -> Unit
    ): Result<Boolean> {
        return try {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val target = File(dir, "MagnetPlay-${info.versionName}.apk")
            val tmp = File(dir, "update.apk.part")
            if (tmp.exists()) tmp.delete()

            val conn = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MagnetPlay/${BuildConfig.VERSION_NAME}")
            }
            if (conn.responseCode !in 200..299) {
                return Result.failure(RuntimeException("下载失败 HTTP ${conn.responseCode}"))
            }
            val total = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        downloaded += n
                        val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else -1
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct, downloaded, total)
                        }
                    }
                }
            }
            conn.disconnect()

            if (info.apkSha256.isNotBlank()) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(info.apkSha256, ignoreCase = true)) {
                    tmp.delete()
                    return Result.failure(RuntimeException("安装包 SHA-256 校验未通过"))
                }
            }

            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(permIntent)
                return Result.success(false)
            }

            val apkUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
            Result.success(true)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        const val UPDATE_MANIFEST_URL =
            "https://github.com/orange123eee/magnet-play/releases/download/latest/update.json"
    }
}
