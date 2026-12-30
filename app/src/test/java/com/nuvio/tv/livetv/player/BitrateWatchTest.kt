package com.nuvio.tv.livetv.player

import org.junit.Assert.*
import org.junit.Test

class BitrateWatchTest {
    @Test fun `what came in, by how long it plays`() {
        val w = BitrateWatch(); w.tick(0, 0); assertNull(w.average())
        // Ten seconds of 8 Mbps come in at once, and then as fast as they play.
        w.read(10_000_000); w.tick(10_000, 0); assertEquals(8_000_000L, w.average())
        repeat(30) { w.read(1_000_000); w.tick(10_000, 1_000) }; assertEquals(8_000_000L, w.average())
        // Nothing comes in for a while: what's waiting gets less, and the average stays.
        repeat(5) { i -> w.tick(9_000L - i * 1_000, 1_000) }; assertEquals(8_000_000L, w.average())
    }

    @Test fun `only about the last minute counts`() {
        val w = BitrateWatch(); w.tick(5_000, 0)
        repeat(60) { w.read(1_000_000); w.tick(5_000, 1_000) }; repeat(60) { w.read(250_000); w.tick(5_000, 1_000) }
        assertEquals(2_000_000L, w.average())
    }

    @Test fun `it starts over after a jump, and with something else`() {
        val w = BitrateWatch(); w.tick(0, 0); w.read(10_000_000); w.tick(20_000, 0); assertNotNull(w.average())
        w.tick(500, 1_000); assertNull(w.average())
        w.read(3_000_000); w.tick(12_500, 0); assertEquals(2_000_000L, w.average()); w.reset(); assertNull(w.average())
    }

    @Test fun `in words`() { assertEquals("8.2 Mbps", BitrateWatch.text(8_213_000)); assertEquals("128 kbps", BitrateWatch.text(128_400)) }
}
