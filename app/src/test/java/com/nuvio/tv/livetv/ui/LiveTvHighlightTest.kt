package com.nuvio.tv.livetv.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The channel that is selected again when you come back to Live TV from another menu. */
class LiveTvHighlightTest {
    private val inGroup = LiveTvHighlight(1, "a25", "a")

    @Test fun `kept for the group it was in`() = assertTrue(inGroup.valid(1, "a"))

    @Test fun `not once another group is on screen, or for another profile`() {
        assertFalse(inGroup.valid(1, "b"))
        assertFalse(inGroup.valid(1, null))
        assertFalse(inGroup.valid(2, "a"))
    }

    @Test fun `a channel watched full screen counts in any group`() {
        val watched = inGroup.copy(group = null)
        assertTrue(watched.valid(1, "b"))
        assertFalse(watched.valid(2, "b"))
    }
}
