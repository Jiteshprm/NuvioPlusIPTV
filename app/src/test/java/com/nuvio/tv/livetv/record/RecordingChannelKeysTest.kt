package com.nuvio.tv.livetv.record

import com.nuvio.tv.livetv.model.ChannelPlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The recording mark in the channel lists: only on channels that are really being recorded. */
class RecordingChannelKeysTest {
    private fun rec(channel: String, status: RecordingStatus = RecordingStatus.RECORDING, sec: Double = 5.0, bytes: Long = 1_000L) =
        LiveTvRecording(
            id = channel + status, channelKey = channel, channelName = channel, channelLogo = null, title = "Show",
            startedAtMs = 1L, stopAtMs = 2L, status = status, durationSec = sec, sizeBytes = bytes, dir = "/r"
        )

    @Test fun `a channel is marked while it records`() {
        val keys = recordingChannelKeys(listOf(rec("a"), rec("b", RecordingStatus.DONE), rec("c", RecordingStatus.FAILED)))
        assertEquals(setOf("a"), keys)
        assertTrue(keys.isRecordingChannel("a"))
        assertFalse(keys.isRecordingChannel("b"))
    }

    @Test fun `not while it is still trying to connect`() =
        assertTrue(recordingChannelKeys(listOf(rec("a", sec = 0.0, bytes = 0L))).isEmpty())

    @Test fun `copies of the channel are marked too, whichever of them was recorded`() {
        val copy = ChannelPlacement.keyFor("a", "group")
        assertTrue(recordingChannelKeys(listOf(rec("a"))).isRecordingChannel(copy))
        assertTrue(recordingChannelKeys(listOf(rec(copy))).isRecordingChannel("a"))
        assertFalse(recordingChannelKeys(listOf(rec("a"))).isRecordingChannel("ab"))
    }

    @Test fun `progress alone changes nothing, so the lists are not redrawn`() =
        assertEquals(recordingChannelKeys(listOf(rec("a", sec = 5.0))), recordingChannelKeys(listOf(rec("a", sec = 900.0, bytes = 9_000_000L))))
}
