package com.nuvio.tv.livetv.web

import org.junit.Assert.*
import org.junit.Test

class WebDriveTest {
    @Test fun `only a fresh answer counts`() {
        val now = 1_798_575_700_000L
        assertEquals(true, WebDrive.asleep("asleep 1798575690", now)); assertEquals(false, WebDrive.asleep("awake 1798575600", now))
        for (text in listOf(null, "", "asleep", "asleep x", "gone 1798575690", "asleep 1798575000", "awake 1798579999")) assertNull(text, WebDrive.asleep(text, now))
    }
}
