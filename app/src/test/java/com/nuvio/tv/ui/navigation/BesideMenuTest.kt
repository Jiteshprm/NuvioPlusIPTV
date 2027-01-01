package com.nuvio.tv.ui.navigation

import com.nuvio.tv.MenuPages
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BesideMenuTest {
    @Test fun `a page knows from its first frame whether the menu is beside it`() {
        assertTrue(BesideMenu("live").now(MenuPages("live", setOf("live", "sports")))); assertFalse(BesideMenu("recordings").now(MenuPages("recordings", setOf("live"))))
    }

    @Test fun `a page on its way out stays as it was`() {
        val live = BesideMenu("live"); val recordings = BesideMenu("recordings")
        live.now(MenuPages("live", setOf("live"))); assertTrue(live.now(MenuPages("recordings", setOf("live")))); assertTrue(live.now(MenuPages("player", emptySet())))
        // Recordings counts as a menu page again as soon as it isn't the page on the screen.
        recordings.now(MenuPages("recordings", setOf("live"))); assertFalse(recordings.now(MenuPages("live", setOf("live", "recordings"))))
    }

    @Test fun `on the screen it follows the menu`() {
        val p = BesideMenu("recordings"); assertFalse(p.now(MenuPages("recordings", setOf("live")))); assertTrue(p.now(MenuPages("recordings", setOf("recordings"))))
    }
}
