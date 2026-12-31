package com.nuvio.tv.ui.navigation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForkPagesTest {
    @Test fun `only the menu's own Live TV pages change without a fade`() {
        assertTrue(betweenForkPages(Screen.LiveTv.route, Screen.Sports.route)); assertTrue(betweenForkPages(Screen.Recordings.route, Screen.LiveTv.route))
        assertFalse(betweenForkPages(Screen.Home.route, Screen.LiveTv.route)); assertFalse(betweenForkPages(Screen.Sports.route, "player/x")); assertFalse(betweenForkPages("", Screen.LiveTv.route))
    }
}
