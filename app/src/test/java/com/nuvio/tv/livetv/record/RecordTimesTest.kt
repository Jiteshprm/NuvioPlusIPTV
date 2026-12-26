package com.nuvio.tv.livetv.record

import com.nuvio.tv.livetv.model.CatchupInfo
import com.nuvio.tv.livetv.model.EpgProgram
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.record.TimesRequest.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The start and end picked before recording or playing: five-minute steps, inside what the provider keeps. */
class RecordTimesTest {
    private val min = 60_000L
    private val hour = 60 * min
    /** A round five minutes, so the steps below are easy to read. */
    private val now = 1_790_000_100_000L - Math.floorMod(1_790_000_100_000L, 5 * min)
    private val channel = LiveChannel("1", "p", "P", "Channel", null, null, null, "g", "G", 1, "u", catchup = CatchupInfo("default", null, 2))
    private fun range(kind: Kind, start: Long, stop: Long) = TimeRange.of(TimesRequest(channel, null, kind, start, stop), now)

    @Test fun `steps go to round five minutes, both ways`() {
        val r = range(Kind.RECORD_BETWEEN, now - 5 * hour + 20_000, now - 4 * hour + 20_000)
        assertEquals("Untouched, a guide's odd seconds stay", now - 5 * hour + 20_000, r.startMs)
        assertEquals(now - 5 * hour + 5 * min, r.stepStart(1).startMs)
        assertEquals(now - 5 * hour, r.stepStart(-1).startMs)
        assertEquals(now - 5 * hour - 5 * min, r.stepStart(-1).stepStart(-1).startMs)
        assertEquals(now - 4 * hour + 5 * min, r.stepStop(1).stopMs)
        assertEquals("Only one end moves", r.stopMs, r.stepStart(1).stopMs)
    }

    @Test fun `start and end never cross, and a stretch is at most eight hours`() {
        var r = range(Kind.PLAY_BETWEEN, now - 20 * hour, now - 19 * hour)
        repeat(40) { r = r.stepStart(1) }
        assertEquals(r.stopMs - 5 * min, r.startMs)
        repeat(40) { r = r.stepStop(-1) }
        assertEquals(r.startMs + 5 * min, r.stopMs)
        repeat(200) { r = r.stepStop(1) }
        assertEquals(8 * hour, r.stopMs - r.startMs)
        repeat(3) { r = r.stepStart(-1) }
        assertEquals(8 * hour, r.stopMs - r.startMs)
    }

    @Test fun `between is only in the past, and only what the provider keeps`() {
        for (kind in listOf(Kind.PLAY_BETWEEN, Kind.RECORD_BETWEEN)) {
            var r = range(kind, now - 30 * min, now + 30 * min)
            assertEquals("A show on now: what has aired of it", now, r.stopMs)
            assertEquals(now, r.stepStop(1).stopMs)
            assertEquals(r, r.stepDay(1))
            assertEquals(now - 30 * min - 24 * hour, r.stepDay(-1).startMs)
            r = r.stepDay(-1)
            assertEquals("Two days are kept", r, r.stepDay(-1))
            repeat(400) { r = r.stepStop(-1).stepStart(-1) }
            assertTrue(r.startMs >= now - 48 * hour)
        }
    }

    @Test fun `a show that may run over can be recorded past now, and one on now only to a later end`() {
        val over = range(Kind.SAVE, now - hour, now - min)
        assertEquals(now + 5 * min, over.stepStop(1).stepStop(1).stopMs)
        val live = range(Kind.NOW, now, now + hour)
        assertEquals(now, live.startMs)
        assertEquals(now + hour + 5 * min, live.stepStop(1).stopMs)
        var r = live
        repeat(30) { r = r.stepStop(-1) }
        assertEquals(now + 5 * min, r.stopMs)
        assertEquals("Nearly over already", now + 5 * min, range(Kind.NOW, now, now + min).stopMs)
    }

    @Test fun `it's the show's recording while it touches it, else one of its own`() {
        val show = EpgProgram(now - 2 * hour, now - hour, "Drama")
        assertEquals(show.startMs, PickedTimes("Drama", show.startMs - 10 * min, show.stopMs + 10 * min).listedStartMs(show))
        assertEquals(show.startMs, PickedTimes("Drama", show.stopMs - min, now).listedStartMs(show))
        val after = PickedTimes("Mine", show.stopMs, now)
        assertFalse(after.overlaps(show))
        assertEquals(show.stopMs, after.listedStartMs(show))
    }
}
