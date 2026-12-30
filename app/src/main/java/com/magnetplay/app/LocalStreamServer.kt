package com.magnetplay.app

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure Kotlin loopback HTTP/1.1 Range server (127.0.0.1:<port>/stream/<infoHash>/<fileIndex>).
 * Serves HTTP 206 Partial Content straight from libtorrent's active file while prioritizing
 * playback pieces + lookahead window for smooth seeking & online streaming.
 */
class LocalStreamServer(private val engine: TorrentEngine) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val running = AtomicBoolean(false)

    @Volatile
    var port: Int = 0
        private set

    fun start(): Int {
        if (running.get() && port > 0) return port
        synchronized(this) {
            if (running.get() && port > 0) return port
            val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            running.set(true)
            pool.execute { acceptLoop(ss) }
            return port
        }
    }

    fun streamUrlFor(infoHash: String, fileIndex: Int): String {
        val p = start()
        return "http://127.0.0.1:$p/stream/${infoHash.lowercase()}/$fileIndex"
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val sock = try {
                ss.accept()
            } catch (_: Exception) {
                if (!running.get()) break
                continue
            }
            pool.execute { handleClient(sock) }
        }
    }

    private fun handleClient(sock: Socket) {
        val cancelled = AtomicBoolean(false)
        try {
            sock.soTimeout = 30_000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            val headers = HashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            val m = STREAM_PATH_RE.matchEntire(path)
            if (m == null) {
                sendSimple(sock, 404, "Not Found")
                return
            }
            val hash = m.groupValues[1]
            val fileIdx = m.groupValues[2].toIntOrNull() ?: -1
            val sf = engine.getStreamFileHandle(hash, fileIdx) ?: engine.prepareStream(hash, fileIdx)
            if (sf == null || sf.sizeBytes <= 0L) {
                sendSimple(sock, 404, "Stream unavailable")
                return
            }

            val total = sf.sizeBytes
            val mime = MagnetUtils.guessMimeType(sf.fileName)
            val rangeHdr = headers["range"]
            var start = 0L
            var end = total - 1L
            var isPartial = false

            if (!rangeHdr.isNullOrBlank()) {
                val parsed = parseRangeHeader(rangeHdr, total)
                if (parsed == null) {
                    val out = BufferedOutputStream(sock.getOutputStream())
                    val resp = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$total\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(resp.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    return
                }
                start = parsed.first
                end = parsed.second
                isPartial = true
            }

            val contentLen = (end - start) + 1L
            val out = BufferedOutputStream(sock.getOutputStream(), 65536)
            val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
            val hdrSb = StringBuilder()
            hdrSb.append(statusLine).append("\r\n")
            hdrSb.append("Content-Type: ").append(mime).append("\r\n")
            hdrSb.append("Accept-Ranges: bytes\r\n")
            hdrSb.append("Content-Length: ").append(contentLen).append("\r\n")
            if (isPartial) {
                hdrSb.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(total).append("\r\n")
            }
            hdrSb.append("Cache-Control: no-store\r\n")
            hdrSb.append("Connection: close\r\n\r\n")
            out.write(hdrSb.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()

            if (method == "HEAD") return

            var pos = start
            val buf = ByteArray(64 * 1024)
            var raf: RandomAccessFile? = null
            try {
                while (pos <= end && running.get() && !sock.isClosed) {
                    val toRead = minOf(buf.size.toLong(), (end - pos) + 1L)
                    val ready = engine.awaitByteRange(sf, pos, toRead, { cancelled.get() || !running.get() || sock.isClosed })
                    if (!ready) break
                    if (raf == null) {
                        if (!sf.file.exists()) continue
                        raf = RandomAccessFile(sf.file, "r")
                    }
                    raf.seek(pos)
                    val n = raf.read(buf, 0, toRead.toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    out.flush()
                    pos += n
                }
            } finally {
                try {
                    raf?.close()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
            cancelled.set(true)
        } finally {
            cancelled.set(true)
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun sendSimple(sock: Socket, code: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $code $text\r\nContent-Type: text/plain\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        sock.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
        sock.getOutputStream().write(bytes)
        sock.getOutputStream().flush()
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        pool.shutdownNow()
    }

    companion object {
        private val STREAM_PATH_RE = Regex("^/stream/([a-fA-F0-9]{40})/(\\d+)$")

        fun parseRangeHeader(header: String, totalSize: Long): Pair<Long, Long>? {
            if (totalSize <= 0L) return null
            val m = Regex("^bytes=(\\d*)-(\\d*)$", RegexOption.IGNORE_CASE).matchEntire(header.trim()) ?: return null
            val sStr = m.groupValues[1]
            val eStr = m.groupValues[2]
            if (sStr.isEmpty() && eStr.isEmpty()) return null
            return if (sStr.isEmpty()) {
                val suffix = eStr.toLongOrNull() ?: return null
                if (suffix <= 0L) return null
                val start = (totalSize - suffix).coerceAtLeast(0L)
                Pair(start, totalSize - 1L)
            } else {
                val start = sStr.toLongOrNull() ?: return null
                if (start >= totalSize) return null
                val end = if (eStr.isEmpty()) totalSize - 1L else (eStr.toLongOrNull() ?: return null).coerceAtMost(totalSize - 1L)
                if (end < start) return null
                Pair(start, end)
            }
        }
    }
}
