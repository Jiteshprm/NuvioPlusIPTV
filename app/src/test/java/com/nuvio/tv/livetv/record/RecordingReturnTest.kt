package com.nuvio.tv.livetv.record

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Back from playing a recording: finding it again in the list, so the highlight returns to it. */
class RecordingReturnTest {
    private fun rec(id: String, title: String, at: Long = 1L) = LiveTvRecording(
        id = id, channelKey = "c", channelName = "Channel", channelLogo = null, title = title,
        startedAtMs = at, stopAtMs = at + 1, status = RecordingStatus.DONE, dir = "/$id"
    )

    private val entries = groupRecorded(listOf(rec("film", "Film"), rec("n2", "News", 2), rec("n1", "News", 1), rec("match", "Match")))

    @Test fun `a recording on its own is found by itself`() = assertEquals("match", entries.holding("match")?.key)

    @Test fun `an episode is found in its show`() {
        val show = entries.holding("n1") as RecordedShow
        assertEquals(show, entries.holding("n2"))
        assertEquals(listOf("n1", "n2"), show.recordings.map { it.id })
    }

    @Test fun `one that was put in a folder while it played is found in the folder`() {
        assertEquals("n2", groupRecorded(listOf(rec("n2", "News", 2))).holding("n2")?.key)
        assertEquals("show:news", groupRecorded(listOf(rec("n3", "News", 3), rec("n2", "News", 2))).holding("n2")?.key)
    }

    @Test fun `a deleted one is not found, so the page opens at the top as before`() = assertNull(entries.holding("gone"))
}
