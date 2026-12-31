package com.nuvio.tv.livetv.web

import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.ceil

/**
 * The live stream as HLS, for a browser's own player and for phones: the copy cut into short pieces at clean pictures,
 * the last few kept in memory. It's made while somebody asks for it and stops by itself soon after.
 */
internal class WebHls(private val watch: (TsRelay.Sound) -> InputStream, private val minPiece: Double = 2.0, private val idleMs: Long = 30_000) {

    private class Piece(val id: Int, val bytes: ByteArray, val seconds: Double, val fresh: Boolean)

    private val shows = HashMap<TsRelay.Sound, Show>()
    private var made = 0

    /** The list of pieces, waiting for the first ones; null when nothing came. */
    fun list(sound: TsRelay.Sound): String? {
        val show = synchronized(shows) { shows[sound]?.takeIf { it.alive } ?: Show(sound, ++made).also { shows[sound] = it; it.start() } }
        return show.list()
    }

    fun piece(show: Int, id: Int): ByteArray? = synchronized(shows) { shows.values.firstOrNull { it.number == show } }?.piece(id)

    fun stop() = synchronized(shows) { shows.values.forEach { it.close() }; shows.clear() }

    private inner class Show(sound: TsRelay.Sound, val number: Int) {
        private val input = watch(sound)
        private val pieces = ArrayDeque<Piece>()
        private var next = 0
        /** Breaks among the pieces already dropped. */
        private var breaks = 0
        private var longest = 4
        @Volatile private var askedAt = System.nanoTime()
        @Volatile var alive = true
            private set

        fun start() = Thread({ try { cut() } catch (_: java.io.IOException) { } finally { close() } }, "WebHls").apply { isDaemon = true }.start()

        fun close() { alive = false; runCatching { input.close() }; synchronized(this) { (this as Object).notifyAll() } }

        @Synchronized fun piece(id: Int): ByteArray? { askedAt = System.nanoTime(); return pieces.firstOrNull { it.id == id }?.bytes }

        @Synchronized fun list(): String? {
            askedAt = System.nanoTime()
            val from = System.nanoTime()
            fun waited() = (System.nanoTime() - from) / 1_000_000
            while (alive && pieces.size < 2 && waited() < (if (pieces.isEmpty()) 20_000 else 8_000)) (this as Object).wait(500)
            askedAt = System.nanoTime()
            if (pieces.isEmpty()) return null
            return buildString {
                append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:$longest\n#EXT-X-MEDIA-SEQUENCE:${pieces.first().id}\n#EXT-X-DISCONTINUITY-SEQUENCE:$breaks\n")
                pieces.forEach { p ->
                    if (p.fresh) append("#EXT-X-DISCONTINUITY\n")
                    append("#EXTINF:${"%.3f".format(java.util.Locale.US, p.seconds)},\nhls/$number/${p.id}.ts\n")
                }
            }
        }

        /** Every clean picture comes with the tables before it, so a piece can start at any of them. */
        private fun cut() {
            val p = ByteArray(TsRelay.PACKET)
            var piece = ByteArrayOutputStream(1 shl 20)
            var pat: ByteArray? = null
            var version = -1
            var fresh = false
            var first = -1L
            var last = 0L
            var pictures = 0
            var sound = true
            fun seconds() = if (pictures < 2) 0.04 else (last / 90_000.0) * pictures / (pictures - 1)
            while (alive) {
                var n = 0
                while (n < p.size) { val r = input.read(p, n, p.size - n); if (r < 0) return; n += r }
                if ((System.nanoTime() - askedAt) / 1_000_000 > idleMs) return
                val pid = ((p[1].toInt() and 0x1F) shl 8) or (p[2].toInt() and 0xFF)
                if (pid == 0) { pat = p.copyOf(); continue }
                if (pat != null) {
                    // The program's own table: its version goes up when what follows is something else.
                    val v = (p[10].toInt() shr 1) and 0x1F
                    val changed = version >= 0 && v != version
                    if (changed || seconds() >= minPiece) {
                        if (pictures > 0) add(piece.toByteArray(), seconds(), fresh)
                        piece = ByteArrayOutputStream(1 shl 20)
                        first = -1; last = 0; pictures = 0; fresh = changed
                    }
                    version = v
                    piece.write(pat); pat = null
                } else timeOf(p, sound)?.let { t ->
                    // Its pictures are what counts. Without any (radio), its sound does.
                    if (isPicture(p)) sound = false
                    if (first < 0) first = t
                    // Pictures can come in another order than they're shown, and the clock starts over now and then.
                    val d = (t - first) and MASK
                    if (d < MASK / 2) last = maxOf(last, d)
                    pictures++
                }
                piece.write(p)
            }
        }

        private fun unitAt(p: ByteArray): Int? = when ((p[3].toInt() shr 4) and 3) { 1 -> 4; 3 -> 5 + (p[4].toInt() and 0xFF); else -> null }
        private fun isPicture(p: ByteArray): Boolean = unitAt(p)?.let { p[it + 3].toInt() and 0xF0 == 0xE0 } == true

        private fun timeOf(p: ByteArray, sound: Boolean): Long? {
            if (p[1].toInt() and 0x40 == 0) return null
            val at = unitAt(p) ?: return null
            if (at + 14 > p.size || p[at].toInt() != 0 || p[at + 1].toInt() != 0 || p[at + 2].toInt() != 1) return null
            if (p[at + 3].toInt() and 0xF0 != 0xE0 && !(sound && p[at + 3].toInt() and 0xE0 == 0xC0) || p[at + 7].toInt() and 0x80 == 0) return null
            return ((p[at + 9].toLong() shr 1) and 7 shl 30) or ((p[at + 10].toLong() and 0xFF) shl 22) or ((p[at + 11].toLong() and 0xFE) shl 14) or
                ((p[at + 12].toLong() and 0xFF) shl 7) or ((p[at + 13].toLong() and 0xFE) shr 1)
        }

        @Synchronized private fun add(bytes: ByteArray, seconds: Double, fresh: Boolean) {
            pieces += Piece(next++, bytes, seconds, fresh)
            longest = maxOf(longest, ceil(seconds).toInt())
            while (pieces.size > KEEP || (pieces.size > 3 && pieces.sumOf { it.bytes.size } > MAX_BYTES)) if (pieces.removeFirst().fresh) breaks++
            (this as Object).notifyAll()
        }
    }

    private companion object { const val KEEP = 7; const val MAX_BYTES = 40 shl 20; const val MASK = (1L shl 33) - 1 }
}
