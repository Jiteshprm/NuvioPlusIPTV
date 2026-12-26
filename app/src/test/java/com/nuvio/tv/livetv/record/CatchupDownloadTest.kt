package com.nuvio.tv.livetv.record

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** How far a past show being saved from catch-up is, from the scheduler's and the recorder's lists. */
class CatchupDownloadTest {
    private val now = 1_000_000_000L
    private val start = now - 5 * 3_600_000L
    private val download = CatchupDownload("Drama", "Channel", "p|1", start, "Provider", before = setOf("old"))
    private val channel = ChannelSnapshot("p|1", "p", "Channel", null, "u", emptyMap(), null, null)

    private fun set(attempts: Int = 0, nextTryMs: Long = 0, at: Long = start) =
        RecordingSchedule("s1", channel, "Drama", null, null, at, at + 3_600_000L, true, attempts = attempts, nextTryMs = nextTryMs)
    private fun rec(id: String, status: RecordingStatus, problem: String? = null) = LiveTvRecording(
        id = id, channelKey = "p|1", channelName = "Channel", channelLogo = null, title = "Drama", programStartMs = start, programStopMs = start + 3_600_000L,
        startedAtMs = now, stopAtMs = now + 1, status = status, problem = problem, dir = "/$id", fromCatchup = true
    )
    private fun state(schedules: List<RecordingSchedule>, vararg recordings: LiveTvRecording) = download.stateIn(schedules, recordings.toList(), now)

    @Test fun `it waits, runs and is saved`() {
        assertEquals(CatchupDownload.State.Waiting, state(listOf(set())))
        // Another download of the provider first: looked at again in a minute.
        assertEquals(CatchupDownload.State.Waiting, state(listOf(set(nextTryMs = now + 60_000))))
        val running = rec("new", RecordingStatus.RECORDING)
        assertEquals(CatchupDownload.State.Running(running), state(emptyList(), running))
        assertEquals(CatchupDownload.State.Saved("new", null), state(emptyList(), rec("new", RecordingStatus.DONE)))
        assertNull("Between the lists", state(emptyList()))
    }

    @Test fun `a failure says when it's tried again, or why it isn't`() {
        assertEquals(CatchupDownload.State.Failed(null, now + 1_800_000), state(listOf(set(attempts = 1, nextTryMs = now + 1_800_000))))
        assertEquals("No connection doesn't use up a try", CatchupDownload.State.Failed(null, now + 1_800_000), state(listOf(set(nextTryMs = now + 1_800_000))))
        assertEquals(CatchupDownload.State.Failed("Drive full", null), state(emptyList(), rec("new", RecordingStatus.FAILED, "Drive full")))
    }

    @Test fun `other recordings aren't mistaken for it`() {
        assertNull("An older one of the same show", state(emptyList(), rec("old", RecordingStatus.DONE)))
        assertNull(state(emptyList(), rec("new", RecordingStatus.DONE).copy(channelKey = "p|2")))
        assertNull(state(emptyList(), rec("new", RecordingStatus.DONE).copy(programStartMs = start + 1)))
        assertNull("Recorded live", state(emptyList(), rec("new", RecordingStatus.DONE).copy(fromCatchup = false)))
        assertNull(state(listOf(set(at = start + 3_600_000L))))
    }
}
