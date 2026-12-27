package com.nuvio.tv.livetv.record

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Where the highlight goes in Recordings when something is deleted. */
class NextAfterDeletingTest {
    private fun rec(id: String, at: Long) = LiveTvRecording(id, "c", "Channel", null, "Title", startedAtMs = at, stopAtMs = at + 1, dir = "/$id", status = RecordingStatus.DONE)
    private val show = RecordedShow("news", "News", listOf(rec("n1", 1), rec("n2", 2), rec("n3", 3)))
    private val entries = listOf(SingleRecording(rec("a", 9)), show, SingleRecording(rec("b", 8)))
    private fun next(vararg gone: String, descending: Boolean = false) = nextAfterDeleting(entries, gone.toSet(), descending)?.let { it.id to it.episode }

    @Test fun `the next title, or the one before when it was the last`() {
        assertEquals("n1" to false, next("a"))
        assertEquals("n1" to false, next("b"))
        assertEquals("All of a show", "b" to false, next("n1", "n2", "n3"))
        assertEquals("a" to false, nextAfterDeleting(entries.take(1) + entries.drop(2), setOf("b"), false)?.let { it.id to it.episode })
    }

    @Test fun `inside a show, its next episode in the order they are listed`() {
        val order = show.listed(false).map { it.id }
        assertEquals(order[1] to true, next(order[0]))
        assertEquals(order[1] to true, next(order[2]))
        val back = show.listed(true).map { it.id }
        assertEquals(back[2] to true, next(back[1], descending = true))
    }

    @Test fun `nothing when it was the only one, or isn't in the list`() {
        assertNull(nextAfterDeleting(entries.take(1), setOf("a"), false))
        assertNull(next("elsewhere"))
    }
}
