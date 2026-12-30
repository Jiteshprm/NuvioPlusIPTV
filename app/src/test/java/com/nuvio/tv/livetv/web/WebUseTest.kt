package com.nuvio.tv.livetv.web

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Whether the web page is in use, or only open. */
class WebUseTest {
    @Before @After fun clean() = WebUse.forget()

    @Test fun `a page that's used counts, one that's only open doesn't`() {
        assertFalse(WebUse.now(1_000_000))
        WebUse.seen(0, 1_000_000); assertTrue(WebUse.now(1_010_000)); assertFalse(WebUse.now(1_016_000))
        // Open since, and asking every two seconds, with nobody there.
        for (s in 2L..600L step 2) WebUse.seen(s, 1_000_000 + s * 1_000)
        assertFalse(WebUse.now(1_600_000))
        WebUse.seen(3, 1_700_000); assertTrue(WebUse.now(1_700_000))
    }

    @Test fun `of two pages the one that's used counts`() {
        WebUse.seen(1, 2_000_000); WebUse.seen(900, 2_001_000); assertTrue(WebUse.now(2_002_000))
        WebUse.seen(-5, 3_000_000); assertFalse(WebUse.now(3_000_000))
    }
}
