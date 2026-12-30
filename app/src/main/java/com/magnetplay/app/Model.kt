package com.magnetplay.app

import java.net.URLEncoder
import java.util.Locale

enum class TaskFilter { ALL, ACTIVE, COMPLETED, PAUSED }
enum class TaskSort { NEWEST, SPEED, PROGRESS, SIZE }

data class FileEntry(
    val index: Int,
    val name: String,
    val relativePath: String,
    val sizeBytes: Long,
    val downloadedBytes: Long,
    val selected: Boolean,
    val isVideo: Boolean
) {
    val progress: Float
        get() = if (sizeBytes > 0L) (downloadedBytes.toFloat() / sizeBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

data class TaskSnapshot(
    val infoHash: String,
    val name: String,
    val magnetUri: String,
    val totalSize: Long,
    val downloadedSize: Long,
    val progress: Float,
    val downloadRate: Long,
    val uploadRate: Long,
    val numSeeds: Int,
    val numPeers: Int,
    val stateLabel: String,
    val isPaused: Boolean,
    val isFinished: Boolean,
    val hasMetadata: Boolean,
    val isSequential: Boolean,
    val errorMsg: String,
    val saveDir: String,
    val primaryVideoIndex: Int,
    val fileCount: Int,
    val speedHistory: List<Long> = emptyList(),
    val addedAt: Long = 0L
)

data class AppSettings(
    val maxConcurrent: Int = 4,
    val downloadLimitKbps: Int = 0, // 0 = unlimited
    val uploadLimitKbps: Int = 0,   // 0 = unlimited
    val connectionsLimit: Int = 200,
    val autoBoostTrackers: Boolean = true,
    val wifiOnly: Boolean = false,
    val autoDetectClipboard: Boolean = true,
    val sequentialByDefault: Boolean = false
)

object MagnetUtils {
    private val HEX40_RE = Regex("^[a-fA-F0-9]{40}$")
    private val BASE32_RE = Regex("^[a-zA-Z2-7]{32}$")
    private val BTIH_RE = Regex("urn:btih:([a-zA-Z0-9]{32,40})", RegexOption.IGNORE_CASE)
    private val MAGNET_FIND_RE = Regex("magnet:\\?[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
    private val VIDEO_EXTS = setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "m4v", "ts", "m2ts", "mpg", "mpeg", "3gp")

    /** Extract all magnet links (or convert bare 40-hex / 32-base32 infohashes) from pasted text. */
    fun extractMagnets(raw: String): List<String> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        val found = LinkedHashSet<String>()

        MAGNET_FIND_RE.findAll(text).forEach { m ->
            val clean = m.value.trimEnd('.', ',', ';', ')', ']', '}')
            if (extractInfoHash(clean) != null) found.add(clean)
        }

        if (found.isEmpty()) {
            text.lines().forEach { line ->
                val token = line.trim()
                when {
                    HEX40_RE.matches(token) -> found.add("magnet:?xt=urn:btih:${token.lowercase(Locale.ROOT)}")
                    BASE32_RE.matches(token) -> found.add("magnet:?xt=urn:btih:${token.uppercase(Locale.ROOT)}")
                }
            }
        }
        return found.toList()
    }

    /** Extract canonical lowercase hex infohash from a magnet URI (converts 32-char Base32 if needed). */
    fun extractInfoHash(magnet: String): String? {
        val m = BTIH_RE.find(magnet.trim()) ?: return null
        val raw = m.groupValues[1]
        return when (raw.length) {
            40 -> raw.lowercase(Locale.ROOT)
            32 -> base32ToHex(raw)
            else -> null
        }
    }

    fun base32ToHex(base32: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val clean = base32.uppercase(Locale.ROOT)
        var buffer = 0
        var bitsLeft = 0
        val out = ByteArray(20)
        var outIdx = 0
        for (ch in clean) {
            val v = alphabet.indexOf(ch)
            if (v < 0) return null
            buffer = (buffer shl 5) or v
            bitsLeft += 5
            if (bitsLeft >= 8) {
                if (outIdx >= out.size) break
                out[outIdx++] = ((buffer shr (bitsLeft - 8)) and 0xFF).toByte()
                bitsLeft -= 8
            }
        }
        if (outIdx < 20) return null
        return out.joinToString("") { "%02x".format(it) }
    }

    /** Append trackers as &tr= params to a magnet URI without duplicating existing trackers. */
    fun appendTrackers(magnetUri: String, trackers: List<String>): String {
        if (trackers.isEmpty()) return magnetUri
        val existingLower = magnetUri.lowercase(Locale.ROOT)
        val sb = StringBuilder(magnetUri)
        for (tr in trackers) {
            val clean = tr.trim()
            if (clean.isEmpty()) continue
            val enc = URLEncoder.encode(clean, "UTF-8")
            if (!existingLower.contains(enc.lowercase(Locale.ROOT)) && !existingLower.contains(clean.lowercase(Locale.ROOT))) {
                sb.append("&tr=").append(enc)
            }
        }
        return sb.toString()
    }

    fun isVideoFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in VIDEO_EXTS
    }

    fun guessMimeType(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "ts", "m2ts" -> "video/mp2t"
            "flv" -> "video/x-flv"
            "wmv" -> "video/x-ms-wmv"
            "3gp" -> "video/3gpp"
            "mpg", "mpeg" -> "video/mpeg"
            else -> "application/octet-stream"
        }
    }

    fun extractDisplayName(magnet: String): String? {
        val raw = Regex("[?&]dn=([^&]+)").find(magnet)?.groupValues?.getOrNull(1) ?: return null
        return try {
            java.net.URLDecoder.decode(raw, "UTF-8").trim().ifBlank { null }
        } catch (_: Exception) {
            raw.trim().ifBlank { null }
        }
    }
}

object FormatUtils {
    fun bytes(b: Long): String {
        val v = b.coerceAtLeast(0L).toDouble()
        return when {
            v < 1024 -> "${v.toLong()} B"
            v < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", v / 1024.0)
            v < 1024 * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", v / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", v / (1024.0 * 1024.0 * 1024.0))
        }
    }

    fun speed(bps: Long): String = "${bytes(bps)}/s"

    fun shareRatio(uploadedBytes: Long, downloadedBytes: Long): String {
        if (downloadedBytes <= 0L) return "0.00"
        val r = uploadedBytes.toDouble() / downloadedBytes.toDouble()
        return String.format(Locale.US, "%.2f", r.coerceAtLeast(0.0))
    }

    fun eta(remainingBytes: Long, rateBps: Long): String {
        if (remainingBytes <= 0L) return "已完成"
        if (rateBps <= 1024L) return "计算中"
        val sec = remainingBytes / rateBps
        if (sec > 86400L * 7) return "> 7 天"
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return when {
            h > 24 -> "${h / 24}天${h % 24}时"
            h > 0 -> String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            else -> String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    fun duration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    /** Compute inclusive piece range [firstPiece, lastPiece] covering a byte slice inside a file. */
    fun byteRangeToPieces(
        fileOffsetInTorrent: Long,
        rangeStartInFile: Long,
        rangeLength: Long,
        pieceLength: Int,
        numPieces: Int
    ): IntRange {
        if (pieceLength <= 0 || numPieces <= 0 || rangeLength <= 0L) return IntRange.EMPTY
        val absStart = fileOffsetInTorrent + rangeStartInFile.coerceAtLeast(0L)
        val absEnd = absStart + rangeLength - 1L
        val first = (absStart / pieceLength).toInt().coerceIn(0, numPieces - 1)
        val last = (absEnd / pieceLength).toInt().coerceIn(first, numPieces - 1)
        return first..last
    }

    private val NAT_CHUNK_RE = Regex("(\\d+|\\D+)")

    /** Natural alphanumeric comparator so "EP2.mp4" sorts before "EP10.mp4". */
    fun naturalCompare(a: String, b: String): Int {
        val ca = NAT_CHUNK_RE.findAll(a.lowercase(Locale.ROOT)).map { it.value }.toList()
        val cb = NAT_CHUNK_RE.findAll(b.lowercase(Locale.ROOT)).map { it.value }.toList()
        val n = minOf(ca.size, cb.size)
        for (i in 0 until n) {
            val xa = ca[i]
            val xb = cb[i]
            if (xa == xb) continue
            val na = xa.toLongOrNull()
            val nb = xb.toLongOrNull()
            val cmp = if (na != null && nb != null) na.compareTo(nb) else xa.compareTo(xb)
            if (cmp != 0) return cmp
        }
        return ca.size.compareTo(cb.size)
    }

    fun sortAndFilterTasks(
        items: List<TaskSnapshot>,
        filter: TaskFilter,
        sort: TaskSort,
        query: String
    ): List<TaskSnapshot> {
        val q = query.trim().lowercase(Locale.ROOT)
        val filtered = items.filter { item ->
            val matchFilter = when (filter) {
                TaskFilter.ALL -> true
                TaskFilter.ACTIVE -> !item.isPaused && !item.isFinished
                TaskFilter.COMPLETED -> item.isFinished
                TaskFilter.PAUSED -> item.isPaused && !item.isFinished
            }
            val matchQuery = q.isEmpty() ||
                item.name.lowercase(Locale.ROOT).contains(q) ||
                item.infoHash.lowercase(Locale.ROOT).contains(q)
            matchFilter && matchQuery
        }
        return when (sort) {
            TaskSort.NEWEST -> filtered.sortedByDescending { it.addedAt }
            TaskSort.SPEED -> filtered.sortedWith(compareByDescending<TaskSnapshot> { it.downloadRate }.thenByDescending { it.addedAt })
            TaskSort.PROGRESS -> filtered.sortedWith(compareByDescending<TaskSnapshot> { it.progress }.thenByDescending { it.addedAt })
            TaskSort.SIZE -> filtered.sortedWith(compareByDescending<TaskSnapshot> { it.totalSize }.thenByDescending { it.addedAt })
        }
    }
}
