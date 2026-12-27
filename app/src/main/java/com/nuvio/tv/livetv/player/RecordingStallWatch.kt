package com.nuvio.tv.livetv.player

/**
 * Whether a recording playing has frozen: no progress for ten seconds while it should be playing. After a skip, or
 * when it's opened part way in, a recording kept in long pieces gets longer: it's shown from the
 * beginning of the piece up to the spot asked for, which can be a minute of video, and opening it again
 * only started that over.
 */
internal class RecordingStallWatch {
    /** The longest piece of the recording playing, in seconds. */
    @Volatile var longestPieceSec = 0.0

    private var from = -1L
    private var stillSince = 0L
    private var checkedAt = 0L
    /** It hasn't played on yet from the spot it was sent to. */
    private var gettingThere = false

    /** Not to be watched just now (paused, stopped, opened again): the next look starts afresh. */
    fun reset() { from = -1L }

    /** Looks at the player's position; true when it has frozen. */
    fun frozen(positionMs: Long, nowMs: Long): Boolean {
        val since = nowMs - checkedAt
        checkedAt = nowMs
        if (from < 0 || positionMs != from) {
            // Further on than playing takes it, or back: it was skipped.
            gettingThere = if (from < 0) positionMs > 0 else positionMs < from || positionMs - from > since + SKIP_MS
            from = positionMs
            stillSince = nowMs
            return false
        }
        return nowMs - stillSince >= limitMs()
    }

    /** True when the last look found it moving. */
    fun moved(nowMs: Long): Boolean = stillSince == nowMs

    private fun limitMs(): Long =
        if (gettingThere && longestPieceSec > HlsRecutter.LONG_SEC) FROZEN_MS + (longestPieceSec * 1000).toLong().coerceAtMost(LONGEST_WAIT_MS)
        else FROZEN_MS

    private companion object {
        const val FROZEN_MS = 10_000L
        const val SKIP_MS = 1_500L
        const val LONGEST_WAIT_MS = 80_000L
    }
}
