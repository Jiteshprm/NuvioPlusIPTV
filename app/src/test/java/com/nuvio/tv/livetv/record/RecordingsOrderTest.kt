package com.nuvio.tv.livetv.record

import com.nuvio.tv.livetv.model.LiveTvSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Recordings Order (Settings, Recordings tab): how a show's folder lists its recordings. */
class RecordingsOrderTest {
    private fun rec(id: String, at: Long, episode: String? = null, title: String = "News") = LiveTvRecording(
        id = id, channelKey = "c", channelName = "Channel", channelLogo = null, title = title, episode = episode,
        startedAtMs = at, stopAtMs = at + 1, status = RecordingStatus.DONE, dir = "/$id"
    )

    private fun folder(vararg recs: LiveTvRecording) =
        // The recorder hands them over newest first.
        groupRecorded(recs.sortedByDescending { it.startedAtMs }).filterIsInstance<RecordedShow>().single()

    @Test fun `ascending is the default`() = assertFalse(LiveTvSettings().recordingsDescending)

    @Test fun `ascending lists oldest first, exactly as before`() {
        val show = folder(rec("b", 2), rec("a", 1), rec("c", 3))
        assertEquals(show.episodes, show.listed(descending = false))
        assertEquals(listOf("a", "b", "c"), show.listed(descending = false).map { it.id })
    }

    @Test fun `descending lists newest first`() {
        val show = folder(rec("b", 2), rec("a", 1), rec("c", 3))
        assertEquals(listOf("c", "b", "a"), show.listed(descending = true).map { it.id })
    }

    @Test fun `numbered episodes go by season and episode, not by when they were recorded`() {
        val show = folder(rec("s2e1", 1, "S2 E1"), rec("s1e2", 2, "S1 E2"), rec("s1e1", 3, "S1 E1"))
        assertEquals(listOf("s2e1", "s1e2", "s1e1"), show.listed(descending = true).map { it.id })
    }

    @Test fun `watching order stays oldest first whichever way they are listed`() {
        val show = folder(rec("b", 2), rec("a", 1), rec("c", 3))
        show.listed(descending = true)
        assertEquals(listOf("a", "b", "c"), show.episodes.map { it.id })
    }
}
