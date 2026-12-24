package com.nuvio.tv.livetv.record

import com.nuvio.tv.ui.navigation.Screen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the Recordings page is told when the player closes. */
class RecordingsReturnTest {
    @After fun clear() = RecordingsReturn.clear()

    @Test fun `the last one played and the show's page it was picked on`() {
        RecordingsReturn.picked("show:news")
        assertNull("Still playing", RecordingsReturn.recordingId)
        // Went on to the next episode before Back.
        RecordingsReturn.closed("n2", Screen.Recordings.route)
        assertEquals("n2", RecordingsReturn.recordingId)
        assertEquals("show:news", RecordingsReturn.showKey)
    }

    @Test fun `opened from a Home row card too`() {
        RecordingsReturn.closed("n1", Screen.RecordingsOpened.route)
        assertEquals("n1", RecordingsReturn.recordingId)
    }

    @Test fun `going back to another page leaves nothing for a later visit`() {
        RecordingsReturn.closed("n1", Screen.Calendar.route)
        assertNull(RecordingsReturn.recordingId)
    }

    @Test fun `a new pick forgets the last return`() {
        RecordingsReturn.closed("n1", Screen.Recordings.route)
        RecordingsReturn.picked(null)
        assertNull(RecordingsReturn.recordingId)
        assertNull(RecordingsReturn.showKey)
    }
}
