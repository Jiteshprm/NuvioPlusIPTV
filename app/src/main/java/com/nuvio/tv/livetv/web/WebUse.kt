package com.nuvio.tv.livetv.web

import android.os.SystemClock

/**
 * When somebody last used the web page: a press, a key, scrolling, or its own player running. The page says so with each
 * of its looks at the TV; one that's only left open doesn't count.
 */
internal object WebUse {
    @Volatile private var lastMs = Long.MIN_VALUE

    /** Used [idleSec] ago. */
    fun seen(idleSec: Long, nowMs: Long = SystemClock.elapsedRealtime()) {
        if (idleSec < 0) return
        val at = nowMs - minOf(idleSec, 86_400L) * 1_000
        synchronized(this) { if (at > lastMs) lastMs = at }
    }

    /** Within the last few looks of the page. */
    fun now(nowMs: Long = SystemClock.elapsedRealtime()): Boolean = lastMs != Long.MIN_VALUE && nowMs - lastMs < RECENT_MS

    fun forget() { lastMs = Long.MIN_VALUE }

    private const val RECENT_MS = 15_000L
}
