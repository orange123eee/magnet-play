package com.magnetplay.app

import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

data class TrackerPeerResult(
    val peers: List<Pair<String, Int>>,
    val filteredFakeCount: Int,
    val okTrackers: Int,
    val totalTrackers: Int,
    val totalSeeds: Int,
    val lastError: String
)

/**
 * Pure Kotlin parallel HTTP/HTTPS BitTorrent tracker announcer using Android's native HttpURLConnection.
 *
 * Why this matters on Android:
 * - Uses Android's Conscrypt TLS stack & system CA certs (bypasses libtorrent static OpenSSL cert failures)
 * - Uses Android's system DNS & VPN/proxy routing
 * - Parses compact IPv4 ("5:peers") and IPv6 ("6:peers6") responses and feeds live endpoints directly
 *   into libtorrent via TorrentHandle.connectPeer(TcpEndpoint).
 */
object HttpTrackerBooster {

    private val pool = Executors.newFixedThreadPool(8)

    fun announceForPeers(infoHashHex: String, trackers: List<String>, timeoutMs: Int = 5000): TrackerPeerResult {
        val cleanHex = infoHashHex.trim().lowercase(Locale.ROOT)
        if (cleanHex.length != 40) {
            return TrackerPeerResult(emptyList(), 0, 0, 0, 0, "invalid hash")
        }
        val httpTrackers = trackers
            .map { it.trim() }
            .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
            .distinct()
            .take(18)
        if (httpTrackers.isEmpty()) {
            return TrackerPeerResult(emptyList(), 0, 0, 0, 0, "no http trackers")
        }

        val infoHashBytes = ByteArray(20) { i -> cleanHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        val encodedHash = buildString {
            for (b in infoHashBytes) {
                val v = b.toInt() and 0xFF
                if ((v in 'a'.code..'z'.code) || (v in 'A'.code..'Z'.code) || (v in '0'.code..'9'.code) ||
                    v == '-'.code || v == '_'.code || v == '.'.code || v == '~'.code
                ) {
                    append(v.toChar())
                } else {
                    append('%')
                    append("%02X".format(v))
                }
            }
        }
        val peerId = "-MP1015-" + cleanHex.take(12)

        data class OneResult(val ok: Boolean, val seeds: Int, val peers: List<Pair<String, Int>>, val err: String)

        val tasks = httpTrackers.map { tr ->
            Callable {
                var conn: HttpURLConnection? = null
                try {
                    val sep = if (tr.contains('?')) "&" else "?"
                    val urlStr = "$tr${sep}info_hash=$encodedHash&peer_id=${URLEncoder.encode(peerId, "UTF-8")}" +
                        "&port=6881&uploaded=0&downloaded=0&left=1&compact=1&numwant=50"
                    conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        connectTimeout = timeoutMs
                        readTimeout = timeoutMs
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "qBittorrent/4.6.5")
                    }
                    if (conn.responseCode !in 200..299) {
                        return@Callable OneResult(false, 0, emptyList(), "HTTP ${conn.responseCode}")
                    }
                    val body = conn.inputStream.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        var total = 0
                        while (total < 64 * 1024) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            total += n
                        }
                        out.toByteArray()
                    }
                    if (body.isEmpty() || body[0] != 'd'.code.toByte()) {
                        return@Callable OneResult(false, 0, emptyList(), "non-bencode")
                    }
                    val seeds = extractBencodeInt(body, "complete") ?: 0
                    val peers = parseCompactPeers(body)
                    OneResult(true, seeds, peers, "")
                } catch (e: Throwable) {
                    OneResult(false, 0, emptyList(), e.javaClass.simpleName)
                } finally {
                    try {
                        conn?.disconnect()
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        val allPeers = LinkedHashSet<Pair<String, Int>>()
        var okCount = 0
        var maxSeeds = 0
        var lastErr = ""
        try {
            val futures = pool.invokeAll(tasks)
            for (f in futures) {
                val r = try {
                    f.get()
                } catch (t: Throwable) {
                    OneResult(false, 0, emptyList(), t.javaClass.simpleName)
                }
                if (r.ok) {
                    okCount++
                    if (r.seeds > maxSeeds) maxSeeds = r.seeds
                    allPeers.addAll(r.peers)
                } else if (r.err.isNotBlank()) {
                    lastErr = r.err
                }
            }
        } catch (t: Throwable) {
            lastErr = t.javaClass.simpleName
        }

        val realPeers = allPeers.filterNot { (ip, _) -> isBogusOrProxyIp(ip) }
        val filteredFake = allPeers.size - realPeers.size
        return TrackerPeerResult(
            peers = realPeers,
            filteredFakeCount = filteredFake,
            okTrackers = okCount,
            totalTrackers = httpTrackers.size,
            totalSeeds = maxSeeds,
            lastError = lastErr
        )
    }

    /** Filter out private/loopback/Cloudflare reverse-proxy IPs that trackers behind CF mistakenly echo as peers. */
    fun isBogusOrProxyIp(ip: String): Boolean {
        val clean = ip.removePrefix("::ffff:").lowercase(Locale.ROOT)
        val parts = clean.split('.')
        if (parts.size != 4) return false // IPv6 left intact
        val a = parts[0].toIntOrNull() ?: return true
        val b = parts[1].toIntOrNull() ?: return true
        return when {
            a == 0 || a == 10 || a == 127 || a >= 224 -> true
            a == 192 && b == 168 -> true
            a == 172 && b in 16..31 -> true
            // Cloudflare proxy IPv4 ranges (172.64.0.0/13, 104.16.0.0/12, 162.158.0.0/15, 198.41.128.0/17)
            a == 172 && b in 64..71 -> true
            a == 104 && b in 16..31 -> true
            a == 162 && (b == 158 || b == 159) -> true
            else -> false
        }
    }

    fun extractBencodeInt(data: ByteArray, key: String): Int? {
        val marker = "${key.length}:$key".toByteArray(Charsets.ISO_8859_1) + byteArrayOf('i'.code.toByte())
        val idx = indexOfBytes(data, marker, 0)
        if (idx < 0) return null
        val start = idx + marker.size
        val end = indexOfByte(data, 'e'.code.toByte(), start)
        if (end <= start) return null
        return String(data, start, end - start, Charsets.ISO_8859_1).toIntOrNull()
    }

    /** Parse both compact IPv4 ("5:peers<len>:<6*N>") and IPv6 ("6:peers6<len>:<18*N>") from tracker response. */
    fun parseCompactPeers(data: ByteArray): List<Pair<String, Int>> {
        val out = ArrayList<Pair<String, Int>>()
        // IPv4: 6 bytes per peer
        parseCompactField(data, "5:peers".toByteArray(Charsets.ISO_8859_1), 6)?.let { blob ->
            var i = 0
            while (i + 6 <= blob.size) {
                val ip = "${blob[i].toInt() and 0xFF}.${blob[i + 1].toInt() and 0xFF}." +
                    "${blob[i + 2].toInt() and 0xFF}.${blob[i + 3].toInt() and 0xFF}"
                val port = ((blob[i + 4].toInt() and 0xFF) shl 8) or (blob[i + 5].toInt() and 0xFF)
                if (port in 1..65535 && !ip.startsWith("0.")) {
                    out.add(ip to port)
                }
                i += 6
            }
        }
        // IPv6: 18 bytes per peer (skip IPv4-mapped Cloudflare proxy if needed, convert cleanly otherwise)
        parseCompactField(data, "6:peers6".toByteArray(Charsets.ISO_8859_1), 18)?.let { blob ->
            var i = 0
            while (i + 18 <= blob.size) {
                val addrBytes = blob.copyOfRange(i, i + 16)
                val port = ((blob[i + 16].toInt() and 0xFF) shl 8) or (blob[i + 17].toInt() and 0xFF)
                if (port in 1..65535) {
                    try {
                        val ip = InetAddress.getByAddress(addrBytes).hostAddress
                        if (!ip.isNullOrBlank()) out.add(ip to port)
                    } catch (_: Throwable) {
                    }
                }
                i += 18
            }
        }
        return out
    }

    private fun parseCompactField(data: ByteArray, keyMarker: ByteArray, entrySize: Int): ByteArray? {
        var searchFrom = 0
        while (searchFrom < data.size) {
            val idx = indexOfBytes(data, keyMarker, searchFrom)
            if (idx < 0) return null
            val afterKey = idx + keyMarker.size
            // Ensure "5:peers" isn't matching the prefix of "6:peers6" or similar
            if (afterKey < data.size && data[afterKey] in '0'.code.toByte()..'9'.code.toByte()) {
                val colon = indexOfByte(data, ':'.code.toByte(), afterKey)
                if (colon > afterKey && colon - afterKey <= 6) {
                    val lenStr = String(data, afterKey, colon - afterKey, Charsets.ISO_8859_1)
                    val len = lenStr.toIntOrNull()
                    if (len != null && len >= entrySize && colon + 1 + len <= data.size) {
                        return data.copyOfRange(colon + 1, colon + 1 + len)
                    }
                }
            }
            searchFrom = afterKey
        }
        return null
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        if (needle.isEmpty()) return from
        val max = haystack.size - needle.size
        var i = from
        while (i <= max) {
            var match = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) return i
            i++
        }
        return -1
    }

    private fun indexOfByte(haystack: ByteArray, b: Byte, from: Int): Int {
        for (i in from until haystack.size) {
            if (haystack[i] == b) return i
        }
        return -1
    }
}
