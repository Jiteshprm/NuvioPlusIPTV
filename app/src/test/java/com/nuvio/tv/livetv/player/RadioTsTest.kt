package com.nuvio.tv.livetv.player

import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Radio that comes as bare MP3, MP2 or AAC frames, packed for the recorder. */
class RadioTsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val taken = ByteArrayOutputStream()
    private val radio = RadioTs(taken::write)

    /** 128 kbps MP3 at 44.1 kHz: 417 bytes and 26 ms each. */
    private fun mp3(n: Int) = frames(n, 417, 0xFF, 0xFB, 0x90, 0x00)
    private fun aac(n: Int) = frames(n, 300, 0xFF, 0xF1, 0x4C, 0x80, 300 shr 3, (300 and 7 shl 5) or 0x1F, 0xFC)
    // An MP3 frame's layout (32 bytes behind its header) is left empty: no sound, and nothing from the frames before it.
    private fun frames(n: Int, size: Int, vararg head: Int) = (0 until n).map { i -> ByteArray(size) { at -> if (at < head.size) head[at].toByte() else if (at < 36 && size == 417) 0 else ((i + at) % 71).toByte() } }.reduce { a, b -> a + b }
    private fun feed(b: ByteArray, step: Int = 1_000) { for (i in b.indices step step) radio.write(b, i, minOf(step, b.size - i)) }
    private fun packets() = taken.toByteArray().toList().chunked(188).map { it.toByteArray() }
    private fun pid(p: ByteArray) = (p[1].toInt() and 0x1F shl 8) or (p[2].toInt() and 0xFF)
    private fun payload(p: ByteArray) = p.copyOfRange(if (p[3].toInt() and 0x20 != 0) 5 + (p[4].toInt() and 0xFF) else 4, 188)
    /** The sound as a player gets it back: the PES headers off. */
    private fun sound() = packets().filter { pid(it) == 0x100 }.map { p -> payload(p).let { if (p[1].toInt() and 0x40 != 0) it.copyOfRange(14, it.size) else it } }.fold(ByteArray(0)) { a, b -> a + b }

    @Test fun `every sound frame comes out whole and in order, in packets with a steady clock`() {
        val all = mp3(400)
        feed(byteArrayOf(1, 2, 0xFF.toByte(), 3) + all, 777); radio.finish()
        assertTrue(radio.isSound)
        packets().forEach { assertEquals(188, it.size); assertEquals(0x47.toByte(), it[0]) }
        assertArrayEquals(all, sound())
        val clocks = packets().filter { pid(it) == 0x100 && it[1].toInt() and 0x40 != 0 }.map { assertEquals("Can start here, with a clock", 0x50, it[5].toInt()); TsSegmenter.clockAt(it, 6) }
        clocks.zipWithNext { a, b -> near("4 frames each", 4 * 1152 * 90_000L / 44_100, b - a, 1L) }
        val counts = packets().filter { pid(it) == 0x100 }.map { it[3].toInt() and 15 }
        counts.zipWithNext { a, b -> assertEquals((a + 1) and 15, b) }
    }
    private fun near(why: String, a: Long, b: Long, off: Long) = assertTrue("$why: $a, $b", kotlin.math.abs(a - b) <= off)

    @Test fun `the recorder gets pieces with the right length from MP3 and from AAC`() {
        for ((name, all, sec) in listOf(Triple("mp3", mp3(1_000), 1_000 * 1152 / 44_100.0), Triple("aac", aac(1_000), 1_000 * 1024 / 48_000.0))) {
            val dir = temporary.newFolder(name); val segmenter = TsSegmenter(dir); val radio = RadioTs(segmenter::write)
            for (i in all.indices step 4_096) radio.write(all, i, minOf(4_096, all.size - i))
            radio.finish(); segmenter.finish()
            assertEquals(name, sec, segmenter.totalSec, 0.3); assertEquals(0.0, segmenter.missingSec, 0.0)
            assertTrue(dir.listFiles().orEmpty().count { it.name.endsWith(".ts") } >= 4)
            // Its tables open every piece: the kind of sound is right in them.
            val first = File(dir, "seg0.ts").readBytes(); assertEquals(0, pid(first)); assertEquals(0x1000, pid(first.copyOfRange(188, 376)))
            assertEquals(if (name == "mp3") 0x03 else 0x0F, first[188 + 5 + 12].toInt())
        }
    }

    /** A frame with [sound] bytes of sound, the first [back] of them in the frames before it. */
    private fun MutableList<ByteArray>.frame(back: Int, sound: Int) = add(mp3(1).also { f ->
        f[4] = (back shr 1).toByte(); f[5] = ((back and 1) shl 7).toByte()
        // The length of the first of its four parts, 12 bits from the 20th on.
        val bits = sound * 8; f[6] = (bits shr 8 and 0x0F).toByte(); f[7] = bits.toByte()
    })
    private fun quiet(f: ByteArray, back: Int = 0) = f.copyOf().also { it.fill(0, 4, 36); it[4] = (back shr 1).toByte(); it[5] = ((back and 1) shl 7).toByte() }

    @Test fun `a cut in the middle of the stream doesn't pop, and the sound goes on behind it`() {
        val a = ArrayList<ByteArray>(); a.frame(0, 281); repeat(29) { a.frame(100, 381) }
        val whole = a.reduce { x, y -> x + y }
        // Two pieces of it put together at places that don't fit, as when an advert goes in.
        feed(whole.copyOf(417 * 10 + 200) + whole.copyOfRange(417 * 15 + 90, whole.size), 333); radio.finish()
        val got = sound().toList().chunked(417).map { it.toByteArray() }
        // The ten before it; the one that was cut, silent; the first after it needs what's gone, silent as well; the rest.
        assertEquals(10 + 1 + 14, got.size)
        for (i in 0 until 10) assertArrayEquals("$i", a[i], got[i])
        assertArrayEquals(quiet(got[10], 100), got[10]); assertArrayEquals(quiet(a[16]), got[11])
        for (i in 12 until 25) assertArrayEquals("$i", a[i + 5], got[i])
    }

    @Test fun `it begins without a pop when the first frames need what went before`() {
        val a = ArrayList<ByteArray>(); a.frame(300, 300); a.frame(500, 600); a.frame(100, 381); a.frame(100, 381); a.frame(100, 381)
        for (f in a) feed(f); radio.finish()
        assertArrayEquals(quiet(a[0]) + quiet(a[1], 381) + a[2] + a[3] + a[4], sound())
    }

    @Test fun `only the first two are silent when all of them reach far back`() {
        val a = ArrayList<ByteArray>(); repeat(40) { a.frame(500, 381) }
        for (f in a) feed(f); radio.finish()
        assertArrayEquals((listOf(quiet(a[0]), quiet(a[1], 381)) + a.drop(2)).reduce { x, y -> x + y }, sound())
    }

    @Test fun `TS goes through as it is, also when it holds sound frames or starts part way into a packet`() {
        val ts = (0 until 60).map { n -> ByteArray(188) { if (it == 0) 0x47 else if (it in 1..3) 0 else mp3(1)[(it + n) % 417] } }.reduce { a, b -> a + b }.drop(50).toByteArray()
        feed(ts, 333)
        assertFalse(radio.isSound); assertArrayEquals(ts, taken.toByteArray())
    }

    @Test fun `what can't be told goes through after a while`() {
        val odd = ByteArray(80_000) { 7 }
        feed(odd); assertFalse(radio.isSound); assertArrayEquals(odd, taken.toByteArray())
    }

    @Test fun `another connection carries the clock on, and something in between is skipped`() {
        feed(mp3(100)); radio.reconnected(); taken.reset()
        feed(mp3(20).copyOfRange(200, 417 * 20) + "TAG".toByteArray() + ByteArray(125) { 9 } + mp3(20)); radio.finish()
        assertArrayEquals(mp3(20).copyOfRange(417, 417 * 20) + mp3(20), sound())
        val first = packets().first { pid(it) == 0x100 }
        assertTrue("Goes on from where it was", TsSegmenter.clockAt(first, 6) - 81_000L in 220_000L..236_000L)
    }
}
