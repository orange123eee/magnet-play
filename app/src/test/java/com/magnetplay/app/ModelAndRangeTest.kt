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
}
