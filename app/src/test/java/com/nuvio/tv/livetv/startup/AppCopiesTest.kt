package com.nuvio.tv.livetv.startup

import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** One app on the TV, and a link that isn't overtaken by the last channel. */
class AppCopiesTest {
    private class Screen(var alive: Boolean = true)
    private val open = OpenCopies<Screen> { it.alive }

    @After fun noLink() = OpeningLink.startOver(null)

    @Test fun `the screen under a new one is the one opened last`() {
        val first = Screen(); val second = Screen(); val new = Screen()
        assertNull(open.newest())
        open.add(first); open.add(second)
        assertSame(second, open.newest(but = new))
        open.add(new)
        assertSame(second, open.newest(but = new))
        assertSame(new, open.newest())
    }

    @Test fun `one that is closing takes nothing`() {
        val first = Screen(); val second = Screen()
        open.add(first); open.add(second)
        second.alive = false
        assertSame(first, open.newest())
        open.remove(first)
        assertNull(open.newest())
    }

    @Test fun `a link is in progress until what it points at is on`() {
        val link = "nuvio://livetv/channel/a"
        OpeningLink.asked(link)
        assertTrue(OpeningLink.inProgress(now = 1_000))
        OpeningLink.opened("nuvio://livetv/channel/b", now = 1_000)
        assertTrue("Another link's end isn't this one's", OpeningLink.inProgress(now = 60_000))
        OpeningLink.opened(link, now = 60_000)
        assertTrue("Its page is still coming", OpeningLink.inProgress(now = 60_500))
        assertFalse(OpeningLink.inProgress(now = 62_000))
    }

    @Test fun `opened from its icon, or on the guide, the app starts as always`() {
        for (url in listOf(null, "nuvio://livetv", "nuvio://livetv/", "stremio://detail/movie/tt1")) {
            OpeningLink.startOver(url)
            assertFalse("$url", OpeningLink.inProgress(now = 0))
        }
    }

    @Test fun `a link that never opened doesn't keep the next start waiting`() {
        OpeningLink.asked("nuvio://livetv/recording/rec1")
        OpeningLink.startOver(null)
        assertFalse(OpeningLink.inProgress(now = 0))
    }
}
