package com.nuvio.tv.livetv.player

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Feeds that start over, or leave video out, part way through a show. */
class StreamClockTest {
    @get:Rule val temporary = TemporaryFolder()
    private val hz = 90_000L

    private fun show(seconds: Int, from: Long): ByteArray = ByteArrayOutputStream().also { out ->
        for (tenth in 0 until seconds * 10) {
            if (tenth % 10 == 0) { out.write(pat()); out.write(pmt()) }
            out.write(clock((from + tenth * hz / 10) and ((1L shl 33) - 1), tenth % 10 == 0))
            repeat(4) { out.write(packet(256)) }
        }
    }.toByteArray()

    private fun TsSegmenter.feed(b: ByteArray) = b.indices.step(1000).forEach { write(b, it, minOf(1000, b.size - it)) }
    private fun lengths(s: TsSegmenter) = s.playlist.readLines().filter { it.startsWith("#EXTINF:") }.map { it.substringAfter(':').substringBefore(',').toDouble() }
    private fun breaks(f: File) = f.readLines().count { it == "#EXT-X-DISCONTINUITY" }

    @Test fun `a feed that starts over five times in a minute, as one did in an advert break`() {
        val said = ArrayList<String>()
        val s = TsSegmenter(temporary.newFolder(), onJump = said::add)
        s.feed(show(40, 9_500 * hz)); listOf(10, 11, 12, 24).forEach { s.feed(show(it, 1_400_000L)) }; s.feed(show(60, 1_400_000L)); s.finish()
        assertEquals("A break at each", 5, breaks(s.playlist)); assertEquals(5, said.size)
        assertTrue(said[0], said[0].startsWith("at 0:00:3") && said[0].contains("started over"))
        assertEquals("All of it is there, by its own length", 157.0, lengths(s).sum(), 1.0)
        assertTrue("${lengths(s)}", lengths(s).all { it <= 7.1 }); assertEquals(0.0, s.missingSec, 0.0); assertEquals(s.totalSec, s.coveredSec, 0.0)
    }

    @Test fun `video left out is counted, and only a long gap needs a break`() {
        val s = TsSegmenter(temporary.newFolder())
        s.feed(show(30, 0)); s.feed(show(30, 34 * hz)); s.feed(show(30, 84 * hz)); s.finish()
        assertEquals(1, breaks(s.playlist)); assertEquals(24.2, s.missingSec, 0.05)
        assertEquals("The short one is in its piece's length, the long one isn't", 94.0, s.totalSec, 0.5); assertEquals(114.0, s.coveredSec, 0.5)
    }

    @Test fun `small steps back and the clock's own wrap are nothing`() {
        val s = TsSegmenter(temporary.newFolder(), mediaClock = true)
        s.feed(show(20, (1L shl 33) - 10 * hz)); s.feed(show(20, 10 * hz - 20_000)); s.finish()
        assertEquals(0, breaks(s.playlist)); assertEquals(0.0, s.missingSec, 0.0); assertEquals(39.8, lengths(s).sum(), 0.5)
        assertEquals(-5L, StreamClock.signedStep(3, (1L shl 33) - 2)); assertEquals(5L, StreamClock.signedStep((1L shl 33) - 2, 3))
    }

    @Test fun `what's missing between two connections counts when the clock carries on`() {
        val on = TsSegmenter(temporary.newFolder()); on.feed(show(20, 0)); on.reconnected(); on.feed(show(20, 26 * hz)); on.finish()
        assertEquals(6.1, on.missingSec, 0.05); assertEquals(1, breaks(on.playlist)); assertEquals(on.totalSec + 6.1, on.coveredSec, 0.05)
        val said = ArrayList<String>()
        val over = TsSegmenter(temporary.newFolder(), onJump = said::add); over.feed(show(20, 900 * hz)); over.reconnected(); over.feed(show(20, 0)); over.finish()
        assertEquals(0.0, over.missingSec, 0.0); assertEquals(1, breaks(over.playlist)); assertTrue("Known already", said.isEmpty())
    }

    @Test fun `a clock that hardly ever comes can't tell what's missing`() {
        val c = StreamClock(); (0..20).forEach { assertFalse(c.step(it * 18 * hz)) }
        assertEquals(0.0, c.missingSec, 0.0); assertEquals(0.0, c.cutOutSec, 0.0)
    }

    @Test fun `breaks the provider's list left out are marked`() {
        val parts = listOf(show(6, 500 * hz), show(6, 506 * hz), show(6, 0), show(6, 6 * hz), show(6, 14 * hz))
        val dir = temporary.newFolder()
        fun track(clock: StreamClock?) = HlsPieces.Track("http://fixture.test/show.m3u8", dir, "", emptyMap()) { url, _ ->
            object : HttpURLConnection(URL(url)) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getInputStream() = ByteArrayInputStream(parts[url.substringAfterLast('/').substringBefore('.').toInt()])
            }
        }.also { it.clock = clock }
        val media = HlsPieces.Media(6, parts.indices.map { HlsPieces.Piece(it.toLong(), 6.0, "$it.ts", false) }, null, true, false)
        val clock = StreamClock()
        val t = track(clock).also { it.saveNew(media, startAt = { 0 }) }
        assertEquals(listOf(false, false, true, false, false), t.saved.map { it.disc }); assertEquals(2.1, clock.missingSec, 0.05)
        assertTrue("The pause buffer is as it was", track(null).also { it.saveNew(media, startAt = { 0 }) }.saved.none { it.disc })
    }

    private fun clock(ticks: Long, clean: Boolean) = packet(256).also {
        it[3] = 0x30; it[4] = 7; it[5] = (0x10 or if (clean) 0x40 else 0).toByte()
        it[6] = (ticks shr 25).toByte(); it[7] = (ticks shr 17).toByte(); it[8] = (ticks shr 9).toByte(); it[9] = (ticks shr 1).toByte()
        it[10] = (((ticks and 1) shl 7) or 0x7e).toByte(); it[11] = 0
    }
    private fun packet(pid: Int, start: Boolean = false) = ByteArray(188) { 0xff.toByte() }.also {
        it[0] = 0x47; it[1] = ((pid shr 8) or if (start) 0x40 else 0).toByte(); it[2] = pid.toByte(); it[3] = 0x10
    }
    private fun pat() = packet(0, true).also {
        it[4] = 0; it[5] = 0; it[6] = 0xb0.toByte(); it[7] = 13; it[13] = 0; it[14] = 1; it[15] = 0xe0.toByte(); it[16] = 100
    }
    private fun pmt() = packet(100, true).also { it[4] = 0; it[5] = 2; it[13] = 0xe1.toByte(); it[14] = 0 }
}
