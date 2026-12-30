package com.nuvio.tv.livetv.web

import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** While the TV plays a recording, what was on before it is no longer what's on. */
class WebStreamLocalTest {
    @get:Rule val folder = TemporaryFolder()
    @After fun off() { WebStream.nothing(); WebStream.on = false }

    private fun table(pid: Int, bytes: IntArray) = ByteArray(188) { -1 }.also { p ->
        p[0] = 0x47; p[1] = (0x40 or (pid shr 8)).toByte(); p[2] = pid.toByte(); p[3] = 0x10; p[4] = 0; bytes.forEachIndexed { i, b -> p[5 + i] = b.toByte() }
    }
    /** The tables of a channel with H.264 on 256, and a few packets of it. */
    private val channel = table(0, intArrayOf(0, 0xB0, 13, 0, 1, 0xC1, 0, 0, 0, 1, 0xF0, 0, 0, 0, 0, 0)) +
        table(4096, intArrayOf(2, 0xB0, 18, 0, 1, 0xC1, 0, 0, 0xE1, 0, 0xF0, 0, 0x1B, 0xE1, 0, 0xF0, 0, 0, 0, 0, 0)) + ByteArray(188 * 4) { i -> if (i % 188 == 0) 0x47 else if (i % 188 == 1) 0x1F else -1 }

    @Test fun `the channel before it isn't offered, however late its last bytes come`() {
        WebStream.on = true
        val live = WebStream.input(); live.read(channel, channel.size); assertNotNull("A channel is on", WebStream.relay.format)
        WebStream.playsFile(folder.newFile("index.m3u8")) { 0L }
        assertNull(WebStream.relay.format); assertNotNull(WebStream.local)
        live.read(channel, channel.size); assertNull("Its connection was still closing", WebStream.relay.format)
        val next = WebStream.input(); next.read(channel, channel.size); assertNotNull(WebStream.relay.format); assertNull(WebStream.local)
        WebStream.nothing(); assertNull(WebStream.relay.format)
    }

    @Test fun `the piece that's playing gives the picture`() {
        val list = folder.newFile("index.m3u8").apply { writeText("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n#EXTINF:4,\nb.ts\n#EXT-X-ENDLIST\n") }
        val a = folder.newFile("a.ts"); val b = folder.newFile("b.ts")
        assertEquals(a, WebStream.pieceAt(list, 0)); assertEquals(a, WebStream.pieceAt(list, 5_900)); assertEquals(b, WebStream.pieceAt(list, 6_100)); assertEquals(b, WebStream.pieceAt(list, 60_000))
        b.delete(); assertNull(WebStream.pieceAt(list, 6_100))
    }
}
