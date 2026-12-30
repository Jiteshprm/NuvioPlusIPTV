package com.nuvio.tv.livetv.record

import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** A recording waiting for Live TV to open and play it. */
class RecordingLaunchTest {
    @After fun nothingLeft() = RecordingLaunch.forget()

    @Test fun `it's played once, and Back goes where it was picked`() {
        RecordingLaunch.open("r1", fromStart = true, returnRoute = "recordings")
        assertTrue(RecordingLaunch.waiting)
        assertEquals("r1", RecordingLaunch.take()?.recordingId); assertNull(RecordingLaunch.take()); assertFalse(RecordingLaunch.waiting)
        assertEquals("recordings", RecordingLaunch.takeReturn()); assertNull(RecordingLaunch.takeReturn())
    }

    @Test fun `a channel opened after it leaves nothing of it`() {
        RecordingLaunch.openLive("r1", "recordings"); RecordingLaunch.forget()
        assertNull(RecordingLaunch.take()); assertNull(RecordingLaunch.takeReturn()); assertNull(RecordingLaunch.takeLive())
    }
}
