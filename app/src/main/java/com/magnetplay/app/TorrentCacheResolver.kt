package com.magnetplay.app

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

data class DiagProbeResult(
    val name: String,
    val ok: Boolean,
    val latencyMs: Long,
    val detail: String
)

/**
 * Public .torrent metadata cache fallback + live network reachability diagnostics.
 * Helps resolve older/rare bare magnet links when DHT peers are sparse or slow,
 * and shows users in plain Chinese whether their network reaches trackers & caches.
 */
object TorrentCacheResolver {

    private val probePool = Executors.newCachedThreadPool()

    fun cacheUrlsFor(infoHash: String): List<String> {
        val upper = infoHash.trim().uppercase(Locale.ROOT)
        val lower = infoHash.trim().lowercase(Locale.ROOT)
        return listOf(
            "https://itorrents.org/torrent/$upper.torrent",
            "https://torrage.info/download.php?h=$lower"
        )
    }

    /** Basic sanity check confirming bytes look like a bencoded torrent dictionary. */
    fun isValidTorrentBytes(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size < 64) return false
        if (bytes[0] != 'd'.code.toByte()) return false
        // Check for standard "info" dictionary key inside first 8KB
        val sampleLen = minOf(bytes.size, 8192)
        val head = String(bytes, 0, sampleLen, Charsets.ISO_8859_1)
        return head.contains("4:info")
    }

    /** Try fetching a cached .torrent file for a bare magnet infoHash (fast timeout, best-effort). */
    fun tryFetchTorrentBytes(infoHash: String, timeoutMs: Int = 5500): ByteArray? {
        for (url in cacheUrlsFor(infoHash)) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0 MagnetPlay/${BuildConfig.VERSION_NAME}")
                }
                if (conn.responseCode in 200..299) {
                    val data = conn.inputStream.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        var total = 0
                        while (total < 10 * 1024 * 1024) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            total += n
                        }
                        out.toByteArray()
                    }
                    if (isValidTorrentBytes(data)) return data
                }
            } catch (_: Exception) {
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    /** Run parallel HTTP reachability checks against tracker mirror, live trackers, and torrent cache. */
    fun runNetworkDiagnostics(context: Context): List<DiagProbeResult> {
        val targets = listOf(
            "Tracker 更新镜像 (cf.trackerslist)" to "https://cf.trackerslist.com/best.txt",
            "HTTP Tracker (opentrackr)" to "http://tracker.opentrackr.org:1337/scrape",
            "HTTP Tracker (dler.org)" to "http://tracker.dler.org:6969/scrape",
            "种子缓存站 (itorrents.org)" to "https://itorrents.org/"
        )
        val tasks = targets.map { (label, url) ->
            Callable {
                val t0 = System.currentTimeMillis()
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5000
                        readTimeout = 5000
                        requestMethod = "GET"
                        setRequestProperty("User-Agent", "MagnetPlay/${BuildConfig.VERSION_NAME}")
                    }
                    val code = conn.responseCode
                    val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    val ok = code in 200..399
                    DiagProbeResult(label, ok, ms, if (ok) "连通正常 (HTTP $code)" else "异常 (HTTP $code)")
                } catch (e: Exception) {
                    val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                    DiagProbeResult(label, false, ms, "不可达 (${e.javaClass.simpleName})")
                } finally {
                    try {
                        conn?.disconnect()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return try {
            val futures = probePool.invokeAll(tasks)
            val results = futures.map { it.get() }.toMutableList()
            val trackers = TrackerBooster.getTrackers(context)
            val httpCount = trackers.count { it.startsWith("http") }
            val udpCount = trackers.count { it.startsWith("udp") }
            results.add(
                0,
                DiagProbeResult(
                    name = "本地 Tracker 列表",
                    ok = trackers.isNotEmpty(),
                    latencyMs = 0L,
                    detail = "共 ${trackers.size} 条（HTTP/S $httpCount · UDP $udpCount）"
                )
            )
            results
        } catch (_: Exception) {
            emptyList()
        }
    }
}
