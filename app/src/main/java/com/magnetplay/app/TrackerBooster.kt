package com.magnetplay.app

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Live-verified public BitTorrent trackers (HTTP/HTTPS + UDP) + automatic daily refresh
 * prioritizing China-reachable mirrors (cf.trackerslist.com / trackerslist.com).
 *
 * Including reachable HTTP/HTTPS trackers is critical on networks where UDP trackers
 * are blocked, throttled, or dropped by ISP/NAT/proxy.
 */
object TrackerBooster {
    private const val PREFS = "magnetplay_trackers"
    private const val KEY_LIST = "cached_trackers"
    private const val KEY_UPDATED = "updated_at"
    private const val REFRESH_INTERVAL_MS = 24L * 60 * 60 * 1000
    private val bgExec = Executors.newSingleThreadExecutor()

    private val REFRESH_URLS = listOf(
        "https://cf.trackerslist.com/best.txt",
        "https://trackerslist.com/best.txt",
        "https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_best.txt",
        "https://cdn.jsdelivr.net/gh/ngosang/trackerslist@master/trackers_best.txt"
    )

    val BUILTIN_BEST = listOf(
        // HTTP/HTTPS trackers (verified reachable even when UDP is blocked/throttled)
        "http://tracker.opentrackr.org:1337/announce",
        "http://tracker.dler.org:6969/announce",
        "http://tracker2.dler.org:80/announce",
        "http://tracker.dler.com:6969/announce",
        "http://static.nyap2p.com:8080/announce",
        "http://bt1.archive.org:6969/announce",
        "http://bt2.archive.org:6969/announce",
        "http://1337.abcvg.info:80/announce",
        "https://1337.abcvg.info:443/announce",
        "http://tracker.23794.top:6969/announce",
        "http://tracker.internetwarriors.net:1337/announce",
        "http://tracker.mywaifu.best:6969/announce",
        "https://t1.hloli.org:443/announce",
        "https://track3r.site:443/announce",
        "https://tracker.aburaya.live:443/announce",
        "https://tracker.jdx3.org:443/announce",
        "https://tracker.foreverpirates.co:443/announce",
        "https://tracker.pmman.tech:443/announce",
        "https://t.213891.xyz:443/announce",
        "https://tracker.7471.top:443/announce",
        "https://tracker.vectahosting.eu:443/announce",
        // Popular UDP trackers (fast when ISP/network allows UDP)
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "udp://explodie.org:6969/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://tracker.bittor.pw:1337/announce",
        "udp://tracker.cyberia.is:6969/announce",
        "udp://tracker.tiny-vps.com:6969/announce",
        "udp://movies.zsw.ca:6969/announce"
    )

    fun getTrackers(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cached = prefs.getString(KEY_LIST, "").orEmpty()
            .lines()
            .map { it.trim() }
            .filter {
                it.startsWith("http://") || it.startsWith("https://") ||
                    it.startsWith("udp://") || it.startsWith("wss://")
            }
        // Keep HTTP/HTTPS + cached fresh trackers ahead of UDP fallback list
        return (cached + BUILTIN_BEST).distinct()
    }

    /** Silently refresh online trackers once every 24h on app launch. */
    fun refreshIfStaleAsync(context: Context, onUpdated: ((Int) -> Unit)? = null) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_UPDATED, 0L)
        if (System.currentTimeMillis() - last < REFRESH_INTERVAL_MS && prefs.getString(KEY_LIST, "").orEmpty().isNotBlank()) {
            return
        }
        bgExec.execute {
            try {
                val count = refreshOnline(appCtx)
                onUpdated?.invoke(count)
            } catch (_: Exception) {
            }
        }
    }

    /** Download fresh best trackers list; returns number of trackers saved. */
    fun refreshOnline(context: Context): Int {
        var lastErr: Exception? = null
        for (url in REFRESH_URLS) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 7000
                    readTimeout = 7000
                    setRequestProperty("User-Agent", "MagnetPlay/${BuildConfig.VERSION_NAME}")
                }
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                    val parsed = body.lines()
                        .map { it.trim() }
                        .filter {
                            it.startsWith("http://") || it.startsWith("https://") ||
                                it.startsWith("udp://") || it.startsWith("wss://")
                        }
                        .distinct()
                        .sortedBy { if (it.startsWith("http")) 0 else 1 }
                        .take(90)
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
