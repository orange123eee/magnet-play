package com.magnetplay.app

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL

/**
 * Curated fast public BitTorrent trackers + optional online refresh from ngosang/trackerslist.
 * Injecting live trackers dramatically speeds up magnet metadata resolution and peer discovery.
 */
object TrackerBooster {
    private const val PREFS = "magnetplay_trackers"
    private const val KEY_LIST = "cached_trackers"
    private const val KEY_UPDATED = "updated_at"

    private val REFRESH_URLS = listOf(
        "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_best.txt",
        "https://cdn.jsdelivr.net/gh/ngosang/trackerslist@master/trackers_best.txt",
        "https://trackerslist.com/best.txt"
    )

    val BUILTIN_BEST = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "udp://tracker.tiny-vps.com:6969/announce",
        "udp://explodie.org:6969/announce",
        "udp://uploads.gamecoast.net:6969/announce",
        "udp://tracker.moeking.me:6969/announce",
        "udp://tracker1.bt.moack.co.kr:80/announce",
        "udp://opentracker.i2p.rocks:6969/announce",
        "udp://movies.zsw.ca:6969/announce",
        "udp://tracker.cyberia.is:6969/announce",
        "https://tracker.tamersunion.org:443/announce",
        "https://tracker.gbitt.info:443/announce",
        "http://tracker.openbittorrent.com:80/announce",
        "http://tracker.opentrackr.org:1337/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://tracker.bittor.pw:1337/announce"
    )

    fun getTrackers(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cached = prefs.getString(KEY_LIST, "").orEmpty()
            .lines()
            .map { it.trim() }
            .filter { it.startsWith("udp://") || it.startsWith("http://") || it.startsWith("https://") || it.startsWith("wss://") }
        return (cached + BUILTIN_BEST).distinct()
    }

    /** Download fresh best trackers list; returns number of trackers saved. */
    fun refreshOnline(context: Context): Int {
        var lastErr: Exception? = null
        for (url in REFRESH_URLS) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "MagnetPlay/${BuildConfig.VERSION_NAME}")
                }
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                    val parsed = body.lines()
                        .map { it.trim() }
                        .filter {
                            it.startsWith("udp://") || it.startsWith("http://") ||
                                it.startsWith("https://") || it.startsWith("wss://")
                        }
                        .distinct()
                        .take(80)
                    if (parsed.size >= 5) {
                        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .edit()
                            .putString(KEY_LIST, parsed.joinToString("\n"))
                            .putLong(KEY_UPDATED, System.currentTimeMillis())
                            .apply()
                        return parsed.size
                    }
                }
            } catch (e: Exception) {
                lastErr = e
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }
        throw lastErr ?: RuntimeException("暂无法连接 Tracker 更新源")
    }
}
