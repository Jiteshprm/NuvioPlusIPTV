package com.nuvio.tv.livetv.web

import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Radio on the page: plain sound, and DASH, packed into the stream a browser gets. */
class WebRadioTest {
    @Before fun on() { WebStream.on = true }
    @After fun off() { WebStream.nothing(); WebStream.on = false }

    private fun mp3(n: Int) = ByteArray(417 * n) { at -> when (at % 417) { 0 -> -1; 1 -> 0xFB.toByte(); 2 -> 0x90.toByte(); in 3..35 -> 0; else -> 5 } }
    private fun read(s: InputStream, n: Int) = ByteArray(n).also { b -> var at = 0; while (at < n) { val r = s.read(b, at, n - at); if (r < 0) return b.copyOf(at); at += r } }
    private fun clock(p: ByteArray) = com.nuvio.tv.livetv.player.TsSegmenter.clockAt(p, 6)
    private fun starts(b: ByteArray) = b.toList().chunked(188).map { it.toByteArray() }.filter { it.size == 188 && it[1].toInt() and 0x5F == 0x41 }
    private fun box(name: String, vararg parts: ByteArray): ByteArray { val body = parts.fold(ByteArray(0)) { a, b -> a + b }; return int(body.size + 8) + name.toByteArray() + body }
    private fun int(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

    @Test fun `an MP3 station comes with the last seconds first, and goes on`() {
        val input = WebStream.input(); val b = mp3(600); for (i in b.indices step 1_000) input.read(b.copyOfRange(i, minOf(i + 1_000, b.size)), minOf(1_000, b.size - i))
        assertEquals(TsRelay.Format(null, "mp3"), WebStream.relay.format); assertNull(WebStream.relay.keyframe())
        val s = WebStream.relay.watch(TsRelay.Sound.SENT); val first = starts(read(s, 188 * 600))
        assertTrue("8 to 10 s of 15", (clock(first.last()) - clock(first.first())) / 90_000.0 in 3.0..10.5)
        input.read(b, b.size); assertTrue(starts(read(s, 188 * 300)).isNotEmpty()); s.close()
    }

    @Test fun `as HLS it's in pieces of some seconds`() {
        val input = WebStream.input(); val b = mp3(80); input.read(b, b.size)
        val feeder = Thread { runCatching { while (!Thread.interrupted()) { input.read(b, b.size); Thread.sleep(20) } } }.apply { start() }
        try {
            val list = WebStream.hls.list(TsRelay.Sound.SENT)!!; val lengths = Regex("#EXTINF:([0-9.]+)").findAll(list).map { it.groupValues[1].toDouble() }.toList()
            assertTrue(list, lengths.size >= 2 && lengths.all { it in 1.5..4.5 })
        } finally { feeder.interrupt(); feeder.join(); WebStream.hls.stop() }
    }

    @Test fun `a DASH station's pieces become AAC with a clock that goes on`() {
        val settings = byteArrayOf(0x2B, 0x11, 0x88.toByte(), 0) // HE-AAC, its core at 24 kHz, stereo
        val esds = box("esds", int(0), byteArrayOf(3, 25, 0, 0, 0, 4, 17) + ByteArray(13) + byteArrayOf(5, 4) + settings)
        val first = box("ftyp", ByteArray(8)) + box("moov", box("trak", box("smhd", ByteArray(8)), esds))
        fun piece(n: Int): ByteArray {
            val sizes = (0 until n).map { 100 + it % 7 }
            fun moof(offset: Int) = box("moof", box("traf", box("tfhd", int(0), int(1)), box("trun", int(0x201), int(n), int(offset), sizes.fold(ByteArray(0)) { a, x -> a + int(x) })))
            return moof(moof(0).size + 8) + box("mdat", *sizes.map { ByteArray(it) { 3 } }.toTypedArray())
        }
        // Each comes as an answer of its own.
        val id = WebStream.input().let { it.javaClass.getDeclaredField("id").apply { isAccessible = true }.getLong(it) }
        fun answer(b: ByteArray) = WebStream.Piece(id).apply { read(b, 0, b.size); close() }
        answer(first); repeat(4) { answer(piece(150)) }
        assertEquals(TsRelay.Format(null, "aac"), WebStream.relay.format)
        val s = WebStream.relay.watch(TsRelay.Sound.SENT); val got = starts(read(s, 188 * 100)); s.close()
        assertTrue("One after the other", got.zipWithNext { a, b -> clock(b) - clock(a) }.all { it in 1L..20_000L })
        // With a picture it isn't radio.
        val m = SoundMp4(); assertNull(m.frames(box("moov", box("vmhd", ByteArray(4)), esds))); assertTrue(m.picture); assertNull(m.frames(piece(3)))
        val a = SoundMp4(); a.frames(first); val aac = a.frames(piece(2))!!
        assertEquals(100 + 7 + 101 + 7, aac.size); assertEquals("24 kHz", 6, aac[2].toInt() shr 2 and 15); assertEquals(107, (aac[3].toInt() and 3 shl 11) or (aac[4].toInt() and 255 shl 3) or (aac[5].toInt() and 255 shr 5))
    }

    @Test fun `anything else is left alone`() {
        val list = "#EXTM3U\n#EXTINF:6,\nseg1.ts\n".repeat(400).toByteArray(); WebStream.input().read(list, list.size); assertNull(WebStream.relay.format)
        val noise = java.util.Random(4).let { r -> ByteArray(200_000).also(r::nextBytes) }; WebStream.input().read(noise, noise.size); assertNull(WebStream.relay.format)
    }
}
