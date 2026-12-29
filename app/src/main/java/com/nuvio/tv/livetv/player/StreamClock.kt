package com.nuvio.tv.livetv.player

import java.io.File

/**
 * Follows a stream's own clock (PCR) as it's saved. A provider's feed can start over part way through a show, and
 * its clock with it: a player only gets past that with a break marked there. And a feed can leave video out, which
 * shows as the clock moving on by more than what came in.
 */
internal class StreamClock(
    /** Something happened, in words, for the recording's log. */
    private val onJump: (String) -> Unit = {},
) {
    private var last = -1L
    private var joined = false
    private var steady = 0L
    private var gaps = 0
    private var left = 0.0
    private var cut = 0.0

    /** Seconds of video the stream left out. A stream that hardly ever sends its clock can't tell. */
    val missingSec: Double get() = if (steady >= gaps * 10L) left else 0.0

    /** The part of [missingSec] that a break took out of the recording's length. */
    val cutOutSec: Double get() = if (steady >= gaps * 10L) cut else 0.0

    /** Another connection, or a break marked for some other reason, comes next. */
    fun reconnected() { joined = true }

    /** The clock says [pcr] now. True when a break belongs here. */
    fun step(pcr: Long): Boolean {
        val from = last
        last = pcr
        val fresh = joined
        joined = false
        if (from < 0) return false
        val sec = signedStep(from, pcr) / 90_000.0
        if (sec in -STEADY_SEC..STEADY_SEC) { steady++; return false }
        // Some streams send their clock only now and then: going on by seconds is how they are, not a jump.
        val usual = sec > 0 && steady < MANY
        if (sec > 0 && sec <= MOST_MISSING_SEC) {
            gaps++
            left += sec
            val breaks = fresh || (sec > JUMP_SEC && !usual)
            if (breaks) cut += sec
            if (!usual) onJump(String.format(java.util.Locale.US, "%.1f s missing", sec))
            return breaks
        }
        if (usual && !fresh) return false
        if (!fresh) onJump("the feed started over (its clock went ${if (sec < 0) "back" else "on"} ${kotlin.math.abs(sec).toLong()} s)")
        return true
    }

    private var pid = -1

    /**
     * Reads on through [piece], the next one as the provider sent it. True when it doesn't carry on from the
     * piece before. Anything but plain TS is left alone.
     */
    fun follow(piece: File): Boolean {
        var first = true
        var breaks = false
        runCatching {
            piece.inputStream().buffered(256 * 1024).use { input ->
                val p = ByteArray(PACKET)
                while (true) {
                    var got = 0
                    while (got < PACKET) { val n = input.read(p, got, PACKET - got); if (n < 0) return@runCatching; got += n }
                    if (p[0] != 0x47.toByte()) return@runCatching
                    if (p[3].toInt() and 0x20 == 0 || (p[4].toInt() and 0xFF) < 7 || p[5].toInt() and 0x10 == 0) continue
                    val on = ((p[1].toInt() and 0x1F) shl 8) or (p[2].toInt() and 0xFF)
                    if (first) pid = on else if (on != pid) continue
                    val moved = step(TsSegmenter.clockAt(p, 6))
                    if (first) breaks = moved
                    first = false
                }
            }
        }
        return breaks
    }

    companion object {
        private const val PACKET = 188
        private const val STEADY_SEC = 1.0
        private const val MANY = 10
        /** Up to this the player carries on by itself; past it, a break. */
        private const val JUMP_SEC = 10.0
        /** Past this it's a different clock, not missing video. */
        private const val MOST_MISSING_SEC = 120.0

        /** Clock ticks from [from] to [to], back or on; the clock starts over about every 26 hours. */
        fun signedStep(from: Long, to: Long): Long = ((to - from) shl 31) shr 31
    }
}
