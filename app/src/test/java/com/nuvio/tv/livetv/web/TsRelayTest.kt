package com.nuvio.tv.livetv.web

import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

/** The player's stream, copied for the browsers watching it. */
class TsRelayTest {
    private val video = 0x100
    private val audio = 0x101
    private val other = 0x102
    private var clock = 900_000L

    /** One packet: [first] begins a unit, [key] marks a clean picture, [pcr] carries the clock. */
    private fun packet(pid: Int, first: Boolean = false, key: Boolean = false, pcr: Long? = null, body: ByteArray = ByteArray(0)): ByteArray {
        val p = ByteArray(188) { 0x55 }
        p[0] = 0x47; p[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte(); p[2] = pid.toByte()
        val field = key || pcr != null
        p[3] = (if (field) 0x30 else 0x10).toByte()
        var at = 4
        if (field) {
            p[4] = 7; p[5] = ((if (key) 0x40 else 0) or (if (pcr != null) 0x10 else 0)).toByte()
            val t = pcr ?: 0
            p[6] = (t shr 25).toByte(); p[7] = (t shr 17).toByte(); p[8] = (t shr 9).toByte(); p[9] = (t shr 1).toByte(); p[10] = ((t and 1) shl 7).toByte(); p[11] = 0
            at = 12
        }
        body.copyInto(p, at)
        return p
    }

    private fun section(pid: Int, id: Int, body: ByteArray): ByteArray {
        val length = 5 + body.size + 4
        val s = byteArrayOf(id.toByte(), (0xB0 or (length shr 8)).toByte(), length.toByte(), 0, 1, 0xC1.toByte(), 0, 0) + body
        val crc = TsRelay.crc32(s)
        return packet(pid, first = true, body = byteArrayOf(0) + s + byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte()))
    }
    private fun track(type: Int, pid: Int, info: ByteArray = ByteArray(0)) = byteArrayOf(type.toByte(), (0xE0 or (pid shr 8)).toByte(), pid.toByte(), 0xF0.toByte(), info.size.toByte()) + info
    private fun tables(audioType: Int = 0x0F, info: ByteArray = ByteArray(0), videoPid: Int = video) =
        section(0, 0, byteArrayOf(0, 1, 0xE0.toByte(), 0x20)) +
            section(0x20, 2, byteArrayOf((0xE0 or (videoPid shr 8)).toByte(), videoPid.toByte(), 0xF0.toByte(), 0) + track(0x1B, videoPid) + track(0x06, other, byteArrayOf(0x56, 0)) + track(audioType, audio, info))
    private fun pes(vararg b: Int) = byteArrayOf(0, 0, 1, 0xE0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5, (0x21 or ((clock shr 29).toInt() and 14)).toByte(), (clock shr 22).toByte(),
        ((clock shr 14).toInt() or 1).toByte(), (clock shr 7).toByte(), ((clock shl 1).toInt() or 1).toByte()) + ByteArray(b.size) { b[it].toByte() }

    /** A clean picture and [more] others, each with sound beside it; 40 ms apart. */
    private fun group(more: Int = 4, videoPid: Int = video, marked: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        for (i in 0..more) {
            clock += 3_600
            out.write(packet(videoPid, first = true, key = i == 0 && marked, pcr = clock, body = pes(0, 0, 1, if (i == 0) 0x65 else 0x41)))
            out.write(packet(videoPid)); out.write(packet(audio, first = true, body = pes(0xFF, 0xF1).also { it[3] = 0xC0.toByte() })); out.write(packet(other, first = true))
        }
        return out.toByteArray()
    }
    private fun TsRelay.put(b: ByteArray, from: Long = 1) = feed(from, b, 0, b.size)
    private fun InputStream.packets(n: Int): List<ByteArray> = (0 until n).map { val b = ByteArray(188); var at = 0; while (at < 188) { val r = read(b, at, 188 - at); if (r < 0) return@map null; at += r }; b }.filterNotNull()
    private fun pid(p: ByteArray) = ((p[1].toInt() and 0x1F) shl 8) or (p[2].toInt() and 0xFF)

    @Test fun `tells what the stream is made of`() {
        fun of(type: Int, info: ByteArray = ByteArray(0)) = TsRelay().run { put(tables(type, info)); format }
        assertNull(TsRelay().format)
        assertEquals(TsRelay.Format("h264", "aac"), of(0x0F))
        assertEquals("ac3", of(0x81)?.audio)
        assertEquals("ac3", of(0x06, byteArrayOf(0x0A, 1, 0, 0x6A, 1, 0))?.audio)
        assertEquals("eac3", of(0x06, byteArrayOf(0x7A, 0))?.audio)
        val layers = TsRelay().apply { put(tables(0x03)) }
        assertEquals("mp3", layers.format?.audio)
        layers.put(packet(audio, first = true, body = pes(0xFF, 0xFC)))
        assertEquals("mp2", layers.format?.audio)
    }

    @Test fun `a channel of a receiver, whose list has every channel of its frequency, goes by the table that's in the stream`() {
        // As RTP 2 comes: the list begins with the network's own entry and RTP 1, and only RTP 2's table follows.
        fun list(vararg pids: Int) = section(0, 0, byteArrayOf(0, 0, 0xE0.toByte(), 0x10) + pids.flatMapIndexed { i, p -> listOf(4, (0x4D + i).toByte(), (0xE0 or (p shr 8)).toByte(), p.toByte()) }.toByteArray())
        fun table(pid: Int, picture: Int?, sound: Int) = section(pid, 2, byteArrayOf((0xE0 or ((picture ?: sound) shr 8)).toByte(), (picture ?: sound).toByte(), 0xF0.toByte(), 0) + (picture?.let { track(0x1B, it) } ?: ByteArray(0)) + track(0x11, sound))
        val r = TsRelay(); r.put(list(0x110, 0x210, 0x310)); assertNull(r.format)
        r.put(table(0x210, video, audio)); assertEquals(TsRelay.Format("h264", "aac"), r.format)
        val v = r.watch(TsRelay.Sound.SENT); r.put(group()); r.put(list(0x110, 0x210, 0x310)); r.put(group(1))
        assertEquals(listOf(0, 0x1000, video, video, audio), v.packets(5).map(::pid)); assertEquals("Its list coming again changes nothing", 1, r.watching)
        // All of them in the stream: the first with a picture, and it stays that one. A radio station isn't it.
        val all = TsRelay(); all.put(list(0x110, 0x210, 0x310)); all.put(table(0x310, null, 0x301)); assertNull(all.format)
        all.put(table(0x210, video, audio)); val w = all.watch(TsRelay.Sound.SENT); all.put(group()); all.put(table(0x110, 0x111, 0x112)); all.put(group(1)); assertEquals(1, all.watching); w.close()
        // Its table moves elsewhere: from there on that one.
        all.put(list(0x410)); all.put(table(0x410, 0x222, 0x223)); all.put(group(videoPid = 0x222)); assertNotNull(all.keyframe()); assertEquals(0x222, pid(all.watch(TsRelay.Sound.SENT).also { all.put(group(videoPid = 0x222)) }.packets(3)[2]))
    }

    @Test fun `a viewer starts with the tables and a clean picture, on one video and one sound track`() {
        val r = TsRelay()
        r.put(tables()); r.put(group())
        val v = r.watch(TsRelay.Sound.SENT)
        r.put(group(2))
        val got = v.packets(2 + 3 * 3)
        assertEquals(listOf(0, 0x1000, video, video, audio), got.take(5).map(::pid))
        assertEquals(setOf(0, 0x1000, video, audio), got.mapTo(HashSet(), ::pid))
        assertTrue(got[2][5].toInt() and 0x40 != 0)
        for (t in got.take(2)) { val s = t.copyOfRange(5, 5 + 3 + (((t[6].toInt() and 0xF) shl 8) or (t[7].toInt() and 0xFF))); assertEquals("A table's checksum comes out at 0", 0, TsRelay.crc32(s)) }
    }

    @Test fun `someone who comes later gets the last clean picture on, at once`() {
        val r = TsRelay(); r.put(tables())
        val first = r.watch(TsRelay.Sound.SENT); r.put(group(1)); assertEquals(1, r.watching)
        val second = r.watch(TsRelay.Sound.SENT)
        assertEquals(listOf(0, 0x1000, video, video, audio, video, video, audio), second.packets(8).map(::pid))
        first.close(); second.close(); assertEquals(0, r.watching)
    }

    @Test fun `without its sound the stream doesn't mention it either`() {
        val r = TsRelay(); r.put(tables(0x81))
        val v = r.watch(TsRelay.Sound.NONE); r.put(group(3)); r.put(group(1))
        val got = v.packets(2 + 8)
        assertFalse(got.any { pid(it) == audio })
        assertEquals("Only the video in the table", 13 + 5, got[1][7].toInt() and 0xFF)
    }

    @Test fun `another channel, other tracks or a jump in the clock end the stream`() {
        fun ends(change: TsRelay.() -> Unit): Boolean { val r = TsRelay(); r.put(tables()); val v = r.watch(TsRelay.Sound.SENT); r.put(group(1)); v.packets(8); r.change(); r.put(ByteArray(0)); return v.read() == -1 && r.watching == 0 }
        assertTrue(ends { put(tables() + group(), from = 2) })
        assertTrue(ends { put(tables(videoPid = 0x111)) })
        assertTrue(ends { clock += 90_000 * 60; put(group()) })
        assertTrue(ends { clock -= 90_000 * 60; put(group()) })
        assertTrue(ends { reset() })
        val r = TsRelay(); r.put(tables(), from = 5); r.put(tables(0x81), from = 4)
        assertEquals("An older stream still coming in is ignored", "aac", r.format?.audio)
    }

    @Test fun `someone waiting for a channel gets the next one that comes`() {
        val r = TsRelay(); val v = r.watch(TsRelay.Sound.SENT)
        r.put(tables(), from = 3); r.reset(); r.put(tables(0x81), from = 4); r.put(group(1), from = 4)
        assertEquals(listOf(0, 0x1000, video), v.packets(3).map(::pid)); assertEquals(1, r.watching)
    }

    @Test fun `the clock starting over is not a jump`() {
        clock = (1L shl 33) - 5_000
        val r = TsRelay(); r.put(tables()); val v = r.watch(TsRelay.Sound.SENT)
        r.put(group(4))
        assertEquals(2 + 15, v.packets(2 + 15).size); assertEquals(1, r.watching)
    }

    @Test fun `clean pictures are found without being marked`() {
        val r = TsRelay(); r.put(tables()); val v = r.watch(TsRelay.Sound.SENT)
        r.put(group(marked = false))
        assertEquals(listOf(0, 0x1000, video), v.packets(3).map(::pid))
    }

    @Test fun `any sizes of pieces, and a start in the middle of a packet`() {
        val all = ByteArray(77) { 0x11 } + tables() + group() + group()
        val whole = TsRelay().run { val v = watch(TsRelay.Sound.SENT); put(all); v.packets(2 + 15 + 2 + 15) }
        val pieces = TsRelay().run { val v = watch(TsRelay.Sound.SENT); var i = 0; while (i < all.size) { val n = minOf(1 + i % 397, all.size - i); feed(1, all, i, n); i += n }; v.packets(2 + 15 + 2 + 15) }
        assertEquals(34, whole.size); whole.zip(pieces).forEach { (a, b) -> assertArrayEquals(a, b) }
    }

    @Test fun `a slow viewer skips ahead to a clean picture and the player isn't held up`() {
        val r = TsRelay(maxQueue = 188 * 40); r.put(tables()); val v = r.watch(TsRelay.Sound.SENT)
        repeat(50) { r.put(group()) }
        val got = v.packets(5)
        assertEquals(listOf(0, 0x1000, video), got.take(3).map(::pid))
        assertTrue(got[2][5].toInt() and 0x40 != 0)
    }

    @Test fun `keeps a clean picture for a still`() {
        val r = TsRelay(); r.put(tables()); assertNull(r.keyframe())
        r.put(group()); r.put(group())
        val still = r.keyframe()!!
        assertEquals(0, still.size % 188)
        val pids = (still.indices step 188).map { pid(still.copyOfRange(it, it + 188)) }
        assertEquals(listOf(0, 0x1000, video), pids.take(3)); assertFalse(audio in pids)
        r.reset(); assertNull(r.keyframe())
    }

    @Test fun `someone who follows gets the next channel, with new tables`() {
        val r = TsRelay(); r.put(tables()); val v = r.watch(TsRelay.Sound.SENT, follow = true)
        r.put(group(1)); val before = v.packets(8)
        r.put(tables(0x81) + group(1), from = 2)
        val after = v.packets(8)
        assertEquals(1, r.watching); assertEquals(listOf(0, 0x1000, video), after.take(3).map(::pid))
        assertEquals("The tables say they're new", 1, ((after[1][10].toInt() shr 1) and 31) - ((before[1][10].toInt() shr 1) and 31))
    }

    private class Making(val codec: String, val pid: Int, val done: (ByteArray) -> Unit) : TsRelay.Converter {
        val got = ArrayList<ByteArray>(); var stopped = false
        override fun put(packet: ByteArray) { got += packet }
        override fun stop() { stopped = true }
    }

    @Test fun `sound a browser can't play is made into AAC, only while someone wants it`() {
        val made = ArrayList<Making>()
        val r = TsRelay(converting = { c, p, d -> Making(c, p, d).also { made += it } })
        r.put(tables(0x81)); val plain = r.watch(TsRelay.Sound.SENT); r.put(group(1)); assertTrue(made.isEmpty())
        val v = r.watch(TsRelay.Sound.AAC)
        assertEquals("ac3", made.single().codec); assertEquals("The sound since the picture it begins at", 2, made[0].got.size)
        r.put(group(1)); assertEquals(4, made[0].got.size)
        made[0].done(packet(audio, first = true, body = byteArrayOf(7)))
        val got = v.packets(2 + 4 + 2 + 4 + 1)
        assertEquals("Its own sound isn't in there", 1, got.count { pid(it) == audio })
        assertEquals("AAC in the table", 0x0F, got[1][5 + 12 + 5].toInt())
        assertTrue(plain.packets(8).count { pid(it) == audio } == 2)
        r.put(tables(0x81) + group(1), from = 2); assertTrue(made[0].stopped); assertEquals(-1, v.read())
        val again = r.watch(TsRelay.Sound.AAC); r.put(group(1), from = 2); assertEquals(2, made.size); again.close(); assertTrue(made[1].stopped)
    }

    @Test fun `AAC is handed over as it is`() {
        val r = TsRelay(converting = { _, _, _ -> error("Nothing to convert") })
        r.put(tables()); val v = r.watch(TsRelay.Sound.AAC); r.put(group(1))
        assertEquals(listOf(0, 0x1000, video, video, audio), v.packets(5).map(::pid))
    }

    @Test fun `HLS pieces start at clean pictures and mark another channel`() {
        val r = TsRelay(); r.put(tables())
        val hls = WebHls({ r.watch(it, follow = true) }, minPiece = 0.15)
        val list = java.util.concurrent.Executors.newSingleThreadExecutor().submit<String?> { hls.list(TsRelay.Sound.SENT) }
        while (r.watching == 0) Thread.sleep(5)
        repeat(4) { r.put(group()) }
        assertTrue(list.get(20, java.util.concurrent.TimeUnit.SECONDS)!!.contains("hls/1/0.ts"))
        r.put(tables() + group() + group(), from = 2)
        val end = System.currentTimeMillis() + 5_000
        var text: String
        do { text = hls.list(TsRelay.Sound.SENT)!!; Thread.sleep(10) } while ("DISCONTINUITY\n" !in text && System.currentTimeMillis() < end)
        assertTrue(text, "#EXT-X-DISCONTINUITY\n#EXTINF:0.200,\n" in text)
        assertTrue(text, "#EXT-X-MEDIA-SEQUENCE:0\n" in text && "#EXTINF:0.200,\nhls/1/0.ts" in text)
        val piece = hls.piece(1, 1)!!
        assertEquals(listOf(0, 0x1000, video), (0..2).map { pid(piece.copyOfRange(it * 188, it * 188 + 188)) })
        assertNull(hls.piece(1, 99)); assertNull(hls.piece(2, 0))
        hls.stop(); val until = System.currentTimeMillis() + 3_000; while (r.watching > 0 && System.currentTimeMillis() < until) Thread.sleep(10); assertEquals(0, r.watching)
    }

    @Test fun `only transport streams count as one`() {
        assertTrue(WebStream.isTransportStream((tables() + group()).copyOf(752)))
        assertTrue(WebStream.isTransportStream((ByteArray(50) + tables() + group()).copyOf(752)))
        assertFalse(WebStream.isTransportStream("#EXTM3U\n#EXTINF:6,\nseg1.ts\n".repeat(40).toByteArray().copyOf(752)))
    }
}
