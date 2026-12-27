package com.nuvio.tv.livetv.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** OK after skipping in a recording. */
class SkipConfirmTest {
    private val confirm = SkipConfirm()

    @Test fun `the first OK settles on the spot, the second opens the bar`() {
        assertFalse("Nothing skipped", confirm.takeOk())
        confirm.skipped(); confirm.skipped()
        assertTrue(confirm.takeOk())
        assertFalse(confirm.takeOk())
    }

    @Test fun `skipping and OK can go on as often as wanted`() {
        repeat(5) { confirm.skipped(); assertTrue(confirm.takeOk()) }
        assertFalse(confirm.takeOk())
    }

    @Test fun `long after a skip, OK opens the bar`() {
        confirm.skipped(); confirm.forget()
        assertFalse(confirm.takeOk())
    }
}
