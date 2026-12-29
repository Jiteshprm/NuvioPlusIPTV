package com.nuvio.tv.livetv.player

import androidx.media3.common.Player
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The window a player draws in, made anew. A video chip counts the pictures still held in the old one as in use: on an
 * Amlogic box, a channel restarted a few times on the same window left its deinterlacer with none to spare, and then no
 * channel came up at all. A new window lets go of them.
 */
internal object LiveSurfaceReset {
    class Round(val number: Int, private val player: WeakReference<Player>?) {
        fun of(p: Player?): Int = if (p != null && player?.get() === p) number else 0
    }

    private val _round = MutableStateFlow(Round(0, null))
    val round: StateFlow<Round> = _round

    /** Main thread. */
    fun again(player: Player) { _round.value = Round(_round.value.number + 1, WeakReference(player)) }
}

/** What to do about a picture that's stuck: start it clean once, then try another copy of the channel, then leave it be. */
internal class StuckPicture(private val forgetAfterMs: Long = 60_000L) {
    enum class Next { RESTART, BACKUP, LEAVE }

    private var channel: String? = null
    private var tries = 0
    private var at = 0L

    /** [sure]: no picture at all. Otherwise it could be a channel that shows one still picture, and that isn't left for another. */
    fun next(key: String, nowMs: Long, sure: Boolean): Next {
        if (key != channel || nowMs - at > forgetAfterMs) { channel = key; tries = 0 }
        at = nowMs
        if (tries == 0) { tries = 1; return Next.RESTART }
        if (tries > 1 || !sure) return Next.LEAVE
        tries = 2
        return Next.BACKUP
    }

    /** A clean start didn't last: the next step is another copy. */
    fun startedCleanBefore(key: String, nowMs: Long) {
        if (key != channel || nowMs - at > forgetAfterMs) { channel = key; tries = 1; at = nowMs }
    }

    /** The picture moves: the next time counts as the first. */
    fun moving() { channel = null }
}

/** A channel that comes in, but whose first picture never comes out of the decoder. */
internal class FirstPictureWatch {
    private var sinceMs = 0L

    /** [fed]: how many pictures the decoder was given without one coming out; 0 when none is waited for. */
    fun stuck(fed: Int, waitMs: Long, nowMs: Long): Boolean {
        if (fed < ENOUGH) { sinceMs = 0L; return false }
        if (sinceMs == 0L) { sinceMs = nowMs; return false }
        if (nowMs - sinceMs < waitMs) return false
        sinceMs = 0L
        return true
    }

    private companion object { const val ENOUGH = 8 }
}

/**
 * A picture that moved and then stands still while the sound goes on. The player doesn't notice: it goes by the sound.
 * Seen on an Amlogic box whose deinterlacer had no room left, a second or two into an interlaced channel.
 */
internal class FrozenPictureWatch {
    private var last = -1
    private var sinceMs = 0L
    private var moved = false

    /** [shown]: how many pictures came out of the decoder so far; below 0 while nothing plays. Asked once a second. */
    fun frozen(shown: Int, nowMs: Long): Boolean {
        if (shown < 0 || last < 0 || shown < last) { last = shown; sinceMs = nowMs; moved = false; return false }
        if (shown != last) {
            // Some radio channels have a picture now and then: only one that really moved can freeze.
            if (shown - last >= MOVES) moved = true
            last = shown; sinceMs = nowMs
            return false
        }
        if (!moved || nowMs - sinceMs < WAIT_MS) return false
        last = -1
        return true
    }

    private companion object { const val MOVES = 5; const val WAIT_MS = 6_000L }
}
