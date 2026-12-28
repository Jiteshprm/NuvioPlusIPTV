package com.nuvio.tv.livetv.web

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Around the decoder and encoder, which only a device has: frames out of packets, two channels, packets out of frames. */
class WebSoundTest {
    private fun floats(vararg f: Float) = ByteBuffer.allocate(f.size * 4).order(ByteOrder.nativeOrder()).apply { f.forEach(::putFloat); flip() }
    private fun stereo(channels: Int, vararg f: Float) = WebSound.stereo(floats(*f), channels).let { b -> ByteBuffer.wrap(b).order(ByteOrder.nativeOrder()).asShortBuffer().let { s -> List(s.remaining()) { s.get(it) / 32767f } } }

    @Test fun `any number of channels becomes two`() {
        assertEquals(listOf(0.5f, 0.5f), stereo(1, 0.5f).map { Math.round(it * 100) / 100f })
        assertEquals(listOf(0.25f, -0.25f), stereo(2, 0.25f, -0.25f).map { Math.round(it * 100) / 100f })
        // Speech, in the centre, comes out of both; the bass channel is left out; what's behind stays on its side.
        assertEquals(listOf(0.27f, 0.27f), stereo(6, 0f, 0f, 0.5f, 1f, 0f, 0f).map { Math.round(it * 100) / 100f })
        assertEquals(listOf(0.27f, 0f), stereo(6, 0f, 0f, 0f, 0f, 0.5f, 0f).map { Math.round(it * 100) / 100f })
        assertEquals(listOf(0f, 0.27f), stereo(5, 0f, 0f, 0f, 0f, 0.5f).map { Math.round(it * 100) / 100f })
        assertEquals("Too loud isn't wrapped around", listOf(1f, 1f), stereo(6, 1f, 1f, 1f, 1f, 1f, 1f).map { Math.round(it * 100) / 100f })
    }

    @Test fun `frames that go into packets come out as they were, with their times`() {
        // MPEG layer 2, 192 kbit/s, 48 kHz: 576 bytes a frame, 24 ms.
        val frames = List(6) { n -> ByteArray(576) { (it * 7 + n).toByte() }.also { it[0] = -1; it[1] = 0xFD.toByte(); it[2] = 0xA4.toByte(); it[3] = 0 } }
        val start = (1L shl 33) - 3_000
        var data = ByteArray(0); frames.forEach { data += it }
        val t = start
        var pes = byteArrayOf(0, 0, 1, 0xC0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5, (0x21 or ((t shr 29).toInt() and 14)).toByte(), (t shr 22).toByte(), ((t shr 14).toInt() or 1).toByte(), (t shr 7).toByte(), ((t shl 1).toInt() or 1).toByte()) + data
        val out = SoundFrames("mp2"); val got = ArrayList<SoundFrames.Frame>(); var first = true
        while (pes.isNotEmpty()) {
            val n = minOf(184, pes.size); val fill = 184 - n
            got += out.add(byteArrayOf(0x47, if (first) 0x41 else 1, 1, if (fill > 0) 0x30 else 0x10) + (if (fill > 0) byteArrayOf((fill - 1).toByte()) + ByteArray(fill - 1) else ByteArray(0)) + pes.copyOf(n))
            pes = pes.copyOfRange(n, pes.size); first = false
        }
        // The last one waits for what follows it.
        assertEquals(5, got.size)
        got.forEachIndexed { i, f -> assertArrayEquals(frames[i], f.bytes); assertEquals((start + i * 2_160) and ((1L shl 33) - 1), f.time) }
    }

    @Test fun `a time with every frame, each ending where its packet does`() {
        val out = SoundFrames("mp2"); val got = ArrayList<Long>()
        for (n in 0L..5L) {
            val t = 90_000 + n * 5_000
            val data = byteArrayOf(0, 0, 1, 0xC0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5, 0x21, (t shr 22).toByte(), ((t shr 14).toInt() or 1).toByte(), (t shr 7).toByte(), ((t shl 1).toInt() or 1).toByte()) +
                ByteArray(576).also { it[0] = -1; it[1] = 0xFD.toByte(); it[2] = 0xA4.toByte() }
            for (from in data.indices step 184) {
                val part = data.copyOfRange(from, minOf(from + 184, data.size)); val fill = 184 - part.size
                got += out.add(byteArrayOf(0x47, if (from == 0) 0x41 else 1, 1, if (fill > 0) 0x30 else 0x10) + (if (fill > 0) byteArrayOf((fill - 1).toByte()) + ByteArray(fill - 1) else ByteArray(0)) + part).map { it.time }
            }
        }
        assertEquals((0L..4L).map { 90_000 + it * 5_000 }, got)
    }

    @Test fun `an AAC frame fits its packets`() {
        for (size in listOf(1, 150, 161, 162, 163, 164, 400)) {
            val b = SoundPackets.aac(ByteArray(size) { 9 }, 48_000, 1234, 0x101, 14)
            assertEquals(0, b.size % 188)
            var payload = ByteArray(0)
            for (i in b.indices step 188) {
                assertEquals(0x47, b[i].toInt()); assertEquals((14 + i / 188) and 15, b[i + 3].toInt() and 15)
                payload += b.copyOfRange(i + 4 + if (b[i + 3].toInt() and 0x20 != 0) 1 + (b[i + 4].toInt() and 0xFF) else 0, i + 188)
            }
            assertEquals(14 + 7 + size, payload.size)
            assertEquals("The size in its header", size + 7, ((payload[17].toInt() and 3) shl 11) or ((payload[18].toInt() and 0xFF) shl 3) or ((payload[19].toInt() and 0xFF) shr 5))
        }
    }
}
