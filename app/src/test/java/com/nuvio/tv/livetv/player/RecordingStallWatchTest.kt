package com.nuvio.tv.livetv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When a recording that isn't moving is opened again. */
class RecordingStallWatchTest {
    private var now = 1_000_000L

    /** Looks every two seconds at a player stuck at [at]; how long until it's called frozen, or null within [upToMs]. */
    private fun RecordingStallWatch.stuckFor(at: Long, upToMs: Long = 200_000): Long? {
        val began = now
        while (now - began <= upToMs) { if (frozen(at, now)) return now - began; now += 2_000 }
        return null
    }
    private fun RecordingStallWatch.play(from: Long, ms: Long) { for (t in 0..ms step 2_000) { frozen(from + t, now); now += 2_000 } }

    @Test fun `ten seconds without moving is frozen, skipped or not, in short pieces`() {
        val watch = RecordingStallWatch().apply { longestPieceSec = 6.0 }
        watch.play(0, 20_000)
        assertEquals(8_000L, watch.stuckFor(20_000))
        watch.reset(); watch.play(0, 20_000)
        assertEquals(10_000L, watch.stuckFor(500_000))
    }

    @Test fun `in long pieces a skip gets time to be reached, and playing on doesn't`() {
        val watch = RecordingStallWatch().apply { longestPieceSec = 60.0 }
        watch.play(0, 20_000)
        assertEquals("Forward", 70_000L, watch.stuckFor(500_000))
        watch.reset(); watch.play(500_000, 20_000)
        assertEquals("Back", 70_000L, watch.stuckFor(30_000))
        watch.reset(); watch.play(500_000, 20_000)
        assertEquals("Stopped while playing", 8_000L, watch.stuckFor(520_000))
        watch.reset()
        assertEquals("Opened part way in", 70_000L, watch.stuckFor(500_000))
        watch.reset()
        assertEquals("Opened at the start", 10_000L, watch.stuckFor(0))
    }

    @Test fun `it isn't frozen when it gets there within that time`() {
        val watch = RecordingStallWatch().apply { longestPieceSec = 60.0 }
        watch.play(0, 20_000)
        assertNull(watch.stuckFor(500_000, upToMs = 40_000))
        watch.play(500_500, 20_000)
        assertEquals("Then as usual", 8_000L, watch.stuckFor(520_500))
    }
}
