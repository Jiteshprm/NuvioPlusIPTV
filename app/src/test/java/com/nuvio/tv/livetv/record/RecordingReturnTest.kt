package com.nuvio.tv.livetv.record

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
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

    private val running = listOf(rec("r3", "Three", 3), rec("r2", "Two", 2), rec("r1", "One", 1))

    @Test fun `back from one of the first strips goes to it at once`() = runTest {
        assertEquals("r3", stripOf("r3", MutableStateFlow(activeRecordingsShown(running, 2)))?.id)
        assertEquals(0L, currentTime)
    }

    @Test fun `back from a third strip waits until the picked number of them is read`() = runTest {
        val shown = MutableStateFlow(activeRecordingsShown(running, 2))
        launch { kotlinx.coroutines.delay(150); shown.value = activeRecordingsShown(running, 0) }
        assertEquals("r1", stripOf("r1", shown)?.id)
        assertEquals(150L, currentTime)
    }

    @Test fun `one that has no strip is not waited for forever`() = runTest {
        assertNull(stripOf("r1", MutableStateFlow(activeRecordingsShown(running, 2))))
        assertEquals(500L, currentTime)
    }
}
