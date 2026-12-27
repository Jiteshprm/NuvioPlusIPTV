package com.nuvio.tv.livetv.player

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A catch-up show sent in minute-long slices, cut mid-packet, is saved in short clean pieces. */
class HlsRecutterTest {
    @get:Rule val temporary = TemporaryFolder()
    private val hz = 90_000L

    /** [seconds] of a channel: a clock every 0.1 s, a picture to start from every second. [from]: where its clock is. */
    private fun show(seconds: Int, from: Long = 1000 * hz): ByteArray = ByteArrayOutputStream().also { out ->
        for (tenth in 0 until seconds * 10) {
            if (tenth % 10 == 0) { out.write(pat()); out.write(pmt()) }
            out.write(clock((from + tenth * hz / 10) and ((1L shl 33) - 1), clean = tenth % 10 == 0))
            repeat(4) { out.write(packet(256).also { p -> p[100] = tenth.toByte(); p[101] = it.toByte() }) }
        }
    }.toByteArray()

    /** Saves [slices] the way a recording does; a null slice never arrives. Null when the pieces were left as they are. */
    private fun save(dir: File, slices: List<ByteArray?>, dur: Double, breaks: Set<Int> = emptySet()): HlsRecutter? {
        val track = HlsPieces.Track("http://fixture.test/show.m3u8", dir, "", emptyMap()) { url, _ ->
            object : HttpURLConnection(URL(url)) {
                val slice = slices[url.substringAfterLast('/').substringBefore('.').toInt()]
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getInputStream() = ByteArrayInputStream(slice ?: throw IOException("gone"))
                override fun getContentLengthLong() = slice?.size?.toLong() ?: -1L
            }
        }
        val media = HlsPieces.Media(60, slices.indices.map { HlsPieces.Piece(it.toLong(), dur, "$it.ts", it in breaks) }, null, true, false)
        var recut: HlsRecutter? = null
        track.saveNew(media, onPiece = {
            if (track.saved.size == 1) recut = HlsRecutter.forShow(media, track.saved.first(), dir)
            recut?.add(track, dir)
        }, startAt = { 0 })
        recut?.finish()
        return recut
    }

    private fun slices(all: ByteArray, size: Int) = (all.indices step size).map { all.copyOfRange(it, minOf(it + size, all.size)) }
    private fun durations(dir: File) = File(dir, "index.m3u8").readLines().filter { it.startsWith("#EXTINF:") }.map { it.substringAfter(':').substringBefore(',').toDouble() }
    private fun pieces(dir: File) = File(dir, "index.m3u8").readLines().filter { it.isNotEmpty() && !it.startsWith("#") }.map { File(dir, it) }
    /** The picture's packets, which must all be there once and in order (the tables are repeated in each piece). */
    private fun picture(b: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        for (i in b.indices step 188) { assertEquals(0x47.toByte(), b[i]); if (b[i + 2] == 0.toByte() && b[i + 1].toInt() and 0x1F == 1) out.write(b, i, 188) }
    }.toByteArray()

    @Test fun `minute slices cut anywhere become short pieces, with nothing lost`() {
        val dir = temporary.newFolder()
        val all = show(190)
        // Not a multiple of a packet, and the first one begins inside one, as the provider's do.
        val sent = all.copyOfRange(112, all.size)
        assertNotNull(save(dir, slices(sent, 60 * 10 * 5 * 188 + 77), 60.0))
        val lengths = durations(dir)
        assertTrue("$lengths", lengths.all { it <= 7.1 })
        assertEquals(190.0, lengths.sum(), 1.0)
        val saved = pieces(dir)
        assertTrue(saved.all { it.length() % 188 == 0L && it.inputStream().use { s -> s.read() } == 0x47 })
        // From the first whole tables on: nothing before them can be shown.
        assertArrayEquals(picture(all.copyOfRange(188 * 52, all.size)), picture(ByteArrayOutputStream().also { o -> saved.forEach { o.write(it.readBytes()) } }.toByteArray()))
        val list = File(dir, "index.m3u8").readText()
        assertFalse(list.contains("DISCONTINUITY")); assertTrue(list.trimEnd().endsWith("#EXT-X-ENDLIST"))
        assertEquals("The provider's slices are gone", saved.map { it.name }.toSet() + "index.m3u8", dir.list()!!.toSet())
    }

    @Test fun `the stream's clock starting over changes nothing`() {
        val dir = temporary.newFolder()
        save(dir, slices(show(120, from = (1L shl 33) - 45 * hz), 60 * 10 * 5 * 188 + 9), 60.0)
        assertEquals(120.0, durations(dir).sum(), 1.0)
        assertTrue(durations(dir).all { it <= 7.1 })
        assertFalse(File(dir, "index.m3u8").readText().contains("DISCONTINUITY"))
    }

    @Test fun `a slice that never came, a provider's mark and a jump in the clock are breaks`() {
        val s = slices(show(180), 188 * (52 * 60))
        fun breaks(dir: File) = File(dir, "index.m3u8").readLines().count { it == "#EXT-X-DISCONTINUITY" }
        val lost = temporary.newFolder().also { save(it, listOf(s[0], null, s[2]), 60.0) }
        assertEquals(1, breaks(lost)); assertEquals(120.0, durations(lost).sum(), 1.5)
        val marked = temporary.newFolder().also { save(it, s, 60.0, breaks = setOf(1)) }
        assertEquals(1, breaks(marked))
        val jumped = temporary.newFolder().also { save(it, listOf(show(60), show(60, from = 5 * hz)), 60.0) }
        assertEquals(1, breaks(jumped)); assertEquals(120.0, durations(jumped).sum(), 1.5)
    }

    @Test fun `pieces that are fine, or can't be cut, stay as they were sent`() {
        val tidy = temporary.newFolder()
        assertNull(save(tidy, slices(show(20), 188 * 52 * 10), 10.0))
        assertArrayEquals(arrayOf("seg0.ts", "seg1.ts"), tidy.list()!!.sortedArray())
        assertNotNull("Short, but cut mid-packet: it couldn't be joined", save(temporary.newFolder(), slices(show(20).copyOfRange(50, 188 * 52 * 20), 188 * 52 * 10), 10.0))
        val unknown = ByteArray(188 * 400) { 7 }
        assertNull(save(temporary.newFolder(), listOf(unknown), 60.0))
        val scrambled = show(60).also { b -> for (i in b.indices step 188) if (b[i + 1].toInt() and 0x1F == 1) b[i + 3] = (b[i + 3].toInt() or 0x80).toByte() }
        assertNull(save(temporary.newFolder(), listOf(scrambled), 60.0))
        val clockless = ByteArrayOutputStream().also { o -> repeat(50) { o.write(pat()); o.write(pmt()); o.write(packet(256)) } }.toByteArray()
        assertNull(save(temporary.newFolder(), listOf(clockless), 60.0))
    }

    @Test fun `the longest piece is read from a playlist, through a master too`() {
        val dir = temporary.newFolder()
        val media = File(dir, "video.m3u8").apply { writeText("#EXTM3U\n#EXTINF:6.0,\na.ts\n#EXTINF:60.000,\nb.ts\n") }
        assertEquals(60.0, HlsPieces.longestSec(media), 0.0)
        val master = File(dir, "index.m3u8").apply { writeText("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nvideo.m3u8\n") }
        assertEquals(60.0, HlsPieces.longestSec(master), 0.0)
        assertEquals(0.0, HlsPieces.longestSec(File(dir, "none.m3u8")), 0.0)
    }

    private fun clock(ticks: Long, clean: Boolean) = packet(256).also {
        it[3] = 0x30; it[4] = 7; it[5] = (0x10 or if (clean) 0x40 else 0).toByte()
        it[6] = (ticks shr 25).toByte(); it[7] = (ticks shr 17).toByte()
        it[8] = (ticks shr 9).toByte(); it[9] = (ticks shr 1).toByte()
        it[10] = (((ticks and 1) shl 7) or 0x7e).toByte(); it[11] = 0
    }
    private fun packet(pid: Int, start: Boolean = false) = ByteArray(188) { 0xff.toByte() }.also {
        it[0] = 0x47; it[1] = ((pid shr 8) or if (start) 0x40 else 0).toByte(); it[2] = pid.toByte(); it[3] = 0x10
    }
    private fun pat() = packet(0, true).also {
        it[4] = 0; it[5] = 0; it[6] = 0xb0.toByte(); it[7] = 13
        it[13] = 0; it[14] = 1; it[15] = 0xe0.toByte(); it[16] = 100
    }
    private fun pmt() = packet(100, true).also { it[4] = 0; it[5] = 2; it[13] = 0xe1.toByte(); it[14] = 0 }
}
