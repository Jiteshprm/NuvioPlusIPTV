package com.nuvio.tv.livetv.ui

/**
 * Skipping through a recording with Left / Right: the first OK after it settles on the spot, and only another
 * one opens the play bar. Until then Left / Right go on skipping; on the open bar they move between its buttons.
 */
internal class SkipConfirm {
    private var waiting = false

    fun skipped() { waiting = true }

    /** True when this OK only settles on the spot. */
    fun takeOk(): Boolean = waiting.also { waiting = false }

    /** What the skip brought up on screen is gone: OK opens the bar again. */
    fun forget() { waiting = false }
}
