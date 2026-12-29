package com.nuvio.tv.livetv.player

import java.io.File

/**
 * Cuts a catch-up show that a provider sends in long or untidy HLS pieces into pieces like a live recording's:
 * about six seconds, each starting on a clean spot with its own tables. Some providers slice a show by the minute,
 * wherever that falls. Skipping into such a piece means decoding it from its beginning, up to a minute of
 * video, and as the slices begin in the middle of a packet they were never joined into one file.
 *
 * The pieces are read back to back, so a packet split between two of them comes out whole.
 */
internal class HlsRecutter private constructor(dir: File, onJump: (String) -> Unit) {
    private val segmenter = TsSegmenter(dir, namePrefix = "cut", mediaClock = true, onJump = onJump)
    private var missed = 0

    /** Seconds in the pieces made so far. */
    val totalSec: Double get() = segmenter.totalSec
    /** Seconds of video the provider left out. */
    val missingSec: Double get() = segmenter.missingSec

    /**
     * Adds a piece [track] has just saved, and removes it. After a break (the provider's own mark, a lost
     * connection, or a piece that never came) the next piece starts afresh.
     */
    fun add(track: HlsPieces.Track, dir: File) {
        val piece = track.saved.last()
        if (piece.disc || track.missed != missed) segmenter.reconnected()
        missed = track.missed
        val file = File(dir, piece.name)
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                segmenter.write(buf, 0, n)
            }
        }
        file.delete()
    }

    /** No more to come: the last piece is closed and the playlist marked finished. */
    fun finish() = segmenter.finish()

    companion object {
        /** Longer than this, skipping into a piece is noticeably slow. */
        const val LONG_SEC = 12.0
        private const val PACKET = 188
        private const val CHECKED_BYTES = 8 * 1024 * 1024

        /**
         * A recutter for a show whose first piece ([piece], in [dir]) needs it, or null when its pieces are fine as
         * they are or can't be cut: not plain TS, scrambled, no tables or no clock to measure by. Shows with
         * the provider's own ad marks keep their pieces, since the marks go by them.
         */
        fun forShow(media: HlsPieces.Media, piece: HlsPieces.Track.Saved, dir: File, onJump: (String) -> Unit = {}): HlsRecutter? {
            if (media.mapUri != null || media.encrypted || media.pieces.any { it.commercial }) return null
            val file = File(dir, piece.name)
            val head = file.inputStream().use { input ->
                val buf = ByteArray(minOf(file.length(), CHECKED_BYTES.toLong()).toInt())
                var got = 0
                while (got < buf.size) { val n = input.read(buf, got, buf.size - got); if (n < 0) break; got += n }
                buf.copyOf(got)
            }
            val tidy = head.isNotEmpty() && head[0] == 0x47.toByte() && file.length() % PACKET == 0L
            if (tidy && piece.dur <= LONG_SEC) return null
            return if (measurable(head)) HlsRecutter(dir, onJump) else null
        }

        /** Plain TS with a program table and a clock that runs. */
        internal fun measurable(b: ByteArray): Boolean {
            val start = (0 until PACKET).firstOrNull { at -> (0 until 5).all { b.getOrNull(at + it * PACKET) == 0x47.toByte() } } ?: return false
            var tables = false
            var clockPid = -1
            var first = -1L
            var last = -1L
            var i = start
            while (i + PACKET <= b.size) {
                if (b[i] != 0x47.toByte()) return false
                val pid = ((b[i + 1].toInt() and 0x1F) shl 8) or (b[i + 2].toInt() and 0xFF)
                val control = b[i + 3].toInt() and 0xFF
                if (pid != 0x1FFF && control and 0xC0 != 0) return false // scrambled
                if (pid == 0) tables = true
                if (control and 0x20 != 0 && (b[i + 4].toInt() and 0xFF) >= 7 && b[i + 5].toInt() and 0x10 != 0 && (clockPid < 0 || pid == clockPid)) {
                    clockPid = pid
                    last = TsSegmenter.clockAt(b, i + 6)
                    if (first < 0) first = last
                }
                i += PACKET
            }
            return tables && first >= 0 && TsSegmenter.clockStep(first, last) in 1 until 10 * 60 * 90_000L
        }
    }
}
