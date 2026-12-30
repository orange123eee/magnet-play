package com.magnetplay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelAndRangeTest {

    @Test
    fun extractMagnetsSupportsStandardAndBareHashes() {
        val hexHash = "0123456789abcdef0123456789abcdef01234567"
        val magnet = "magnet:?xt=urn:btih:$hexHash&dn=Test+Movie"
        assertEquals(listOf(magnet), MagnetUtils.extractMagnets("check this $magnet please"))
        assertEquals(hexHash, MagnetUtils.extractInfoHash(magnet))
        assertEquals(listOf("magnet:?xt=urn:btih:$hexHash"), MagnetUtils.extractMagnets(hexHash))
    }

    @Test
    fun base32InfoHashConvertsToCanonicalHex() {
        val base32 = "MFRGGZDFMZTWQ2LKNNWG23TPOBYXE43U"
        val hex = MagnetUtils.base32ToHex(base32)
        assertNotNull(hex)
        assertEquals(40, hex!!.length)
        assertEquals(hex, MagnetUtils.extractInfoHash("magnet:?xt=urn:btih:$base32"))
    }

    @Test
    fun appendTrackersDeduplicatesExisting() {
        val tr1 = "udp://tracker.opentrackr.org:1337/announce"
        val tr2 = "udp://open.stealth.si:80/announce"
        val base = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567"
        val once = MagnetUtils.appendTrackers(base, listOf(tr1, tr2))
        val twice = MagnetUtils.appendTrackers(once, listOf(tr1, tr2))
        assertEquals(once, twice)
        assertTrue(once.contains("&tr="))
    }

    @Test
    fun byteRangeToPiecesCalculatesBoundaries() {
        // File starts at offset 512 KB, piece size 1 MB (1048576 bytes), 10 pieces
        val r = FormatUtils.byteRangeToPieces(
            fileOffsetInTorrent = 524_288L,
            rangeStartInFile = 0L,
            rangeLength = 1_048_576L,
            pieceLength = 1_048_576,
            numPieces = 10
        )
        assertEquals(0..1, r)
    }

    @Test
    fun parseRangeHeaderHandlesOpenSuffixAndInvalidRanges() {
        assertEquals(0L to 99L, LocalStreamServer.parseRangeHeader("bytes=0-99", 1000L))
        assertEquals(500L to 999L, LocalStreamServer.parseRangeHeader("bytes=500-", 1000L))
        assertEquals(900L to 999L, LocalStreamServer.parseRangeHeader("bytes=-100", 1000L))
        assertNull(LocalStreamServer.parseRangeHeader("bytes=1000-1200", 1000L))
        assertNull(LocalStreamServer.parseRangeHeader("bytes=200-100", 1000L))
        assertNull(LocalStreamServer.parseRangeHeader("items=0-10", 1000L))
    }

    @Test
    fun videoAndMimeDetection() {
        assertTrue(MagnetUtils.isVideoFile("sample.MKV"))
        assertEquals("video/mp4", MagnetUtils.guessMimeType("movie.mp4"))
        assertEquals("video/x-matroska", MagnetUtils.guessMimeType("movie.mkv"))
    }

    @Test
    fun naturalCompareSortsEpisodesProperly() {
        val list = listOf("EP10.mp4", "EP2.mp4", "EP1.mp4", "ep3.mkv")
        val sorted = list.sortedWith { a, b -> FormatUtils.naturalCompare(a, b) }
        assertEquals(listOf("EP1.mp4", "EP2.mp4", "ep3.mkv", "EP10.mp4"), sorted)
    }

    @Test
    fun sortAndFilterTasksWorks() {
        val base = TaskSnapshot(
            infoHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            name = "Alpha Movie",
            magnetUri = "",
            totalSize = 100L,
            downloadedSize = 50L,
            progress = 0.5f,
            downloadRate = 1000L,
            uploadRate = 0L,
            numSeeds = 2,
            numPeers = 4,
            stateLabel = "下载中",
            isPaused = false,
            isFinished = false,
            hasMetadata = true,
            isSequential = false,
            errorMsg = "",
            saveDir = "",
            primaryVideoIndex = 0,
            fileCount = 1,
            addedAt = 10L
        )
        val fast = base.copy(
            infoHash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            name = "Beta Show",
            totalSize = 500L,
            progress = 1f,
            downloadRate = 5000L,
            isFinished = true,
            addedAt = 5L
        )
        assertEquals(listOf(fast, base), FormatUtils.sortAndFilterTasks(listOf(base, fast), TaskFilter.ALL, TaskSort.SPEED, ""))
        assertEquals(listOf(base), FormatUtils.sortAndFilterTasks(listOf(base, fast), TaskFilter.ACTIVE, TaskSort.NEWEST, ""))
        assertEquals(listOf(fast), FormatUtils.sortAndFilterTasks(listOf(base, fast), TaskFilter.ALL, TaskSort.NEWEST, "beta"))
    }

    @Test
    fun torrentCacheValidatorRejectsHtmlAndAcceptsBencode() {
        val urls = TorrentCacheResolver.cacheUrlsFor("167ab95ef62d1e8f6662f8d19a4b1c7fd83fa291")
        assertTrue(urls.any { it.contains("167AB95EF62D1E8F6662F8D19A4B1C7FD83FA291.torrent") })
        assertTrue(!TorrentCacheResolver.isValidTorrentBytes("<html>not found</html>".toByteArray()))
        val fake = ("d8:announce10:http://a/e4:info" + "x".repeat(80) + "e").toByteArray()
        assertTrue(TorrentCacheResolver.isValidTorrentBytes(fake))
    }

    @Test
    fun displayNameAndShareRatioHelpers() {
        val m = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Big+Buck+Bunny&tr=udp://a"
        assertEquals("Big Buck Bunny", MagnetUtils.extractDisplayName(m))
        assertNull(MagnetUtils.extractDisplayName("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567"))
        assertEquals("0.00", FormatUtils.shareRatio(100L, 0L))
        assertEquals("1.50", FormatUtils.shareRatio(1500L, 1000L))
    }

    @Test
    fun compactPeerParserExtractsIpv4AndSeeds() {
        val prefix = "d8:completei2e10:incompletei1e5:peers12:".toByteArray(Charsets.ISO_8859_1)
        val p1 = byteArrayOf(101, 66, 197.toByte(), 143.toByte(), 0xC3.toByte(), 0x50.toByte()) // 101.66.197.143:50000
        val p2 = byteArrayOf(113, 1, 99, 247.toByte(), 0x3A.toByte(), 0x98.toByte()) // 113.1.99.247:15000
        val data = prefix + p1 + p2 + byteArrayOf('e'.code.toByte())
        assertEquals(2, HttpTrackerBooster.extractBencodeInt(data, "complete"))
        val peers = HttpTrackerBooster.parseCompactPeers(data)
        assertEquals(listOf("101.66.197.143" to 50000, "113.1.99.247" to 15000), peers)
    }

    @Test
    fun filtersCloudflareAndPrivateIps() {
        assertTrue(HttpTrackerBooster.isBogusOrProxyIp("172.69.134.85"))
        assertTrue(HttpTrackerBooster.isBogusOrProxyIp("::ffff:172.70.214.96"))
        assertTrue(HttpTrackerBooster.isBogusOrProxyIp("104.21.1.2"))
        assertTrue(HttpTrackerBooster.isBogusOrProxyIp("192.168.1.5"))
        assertTrue(!HttpTrackerBooster.isBogusOrProxyIp("101.66.197.143"))
        assertTrue(!HttpTrackerBooster.isBogusOrProxyIp("113.1.99.247"))
    }
}
