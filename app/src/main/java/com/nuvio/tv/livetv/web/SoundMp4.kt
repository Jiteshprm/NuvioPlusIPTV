package com.nuvio.tv.livetv.web

import java.io.ByteArrayOutputStream

/**
 * AAC out of the pieces of a DASH radio channel (fragmented MP4), as the frames with headers that a plain AAC stream has.
 * Only for pieces with nothing but sound in them.
 */
internal class SoundMp4 {
    private class Kind(val rateAt: Int, val channels: Int)
    private var kind: Kind? = null
    /** A piece with a picture came by: this isn't radio. */
    var picture = false
        private set

    /** One whole piece: its frames, or null when there are none in it. The first piece says what the others hold. */
    fun frames(piece: ByteArray): ByteArray? = runCatching { read(piece) }.getOrNull()

    private fun read(b: ByteArray): ByteArray? {
        val out = ByteArrayOutputStream(b.size)
        var at = 0
        while (at + 8 <= b.size) {
            val size = sizeOf(b, at)
            if (size < 8 || at + size > b.size) break
            when (name(b, at)) {
                "moov" -> start(b, at + 8, at + size)
                "moof" -> kind?.let { k -> if (!picture) fragment(b, at, size, k, out) }
            }
            at += size
        }
        return out.takeIf { it.size() > 0 }?.toByteArray()
    }

    private fun start(b: ByteArray, from: Int, to: Int) {
        if (find(b, from, to, "vmhd") >= 0) { picture = true; return }
        val at = find(b, from, to, "esds")
        if (at < 0) return
        // Its description ends with the one of the decoder: tag 5, a length, and the settings themselves.
        var i = at + 12
        val end = at + sizeOf(b, at)
        while (i < end) {
            val tag = b[i++].toInt() and 0xFF
            var length = 0
            do { val x = b[i++].toInt() and 0xFF; length = (length shl 7) or (x and 0x7F) } while (x and 0x80 != 0)
            when (tag) {
                3 -> { val flags = b[i + 2].toInt(); i += 3; if (flags and 0x80 != 0) i += 2; if (flags and 0x40 != 0) i += 1 + (b[i].toInt() and 0xFF); if (flags and 0x20 != 0) i += 2 }
                4 -> i += 13
                5 -> {
                    // The rate is the one of its core: the finer sound on top of it (HE-AAC) finds its own way.
                    val two = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
                    val rateAt = (two shr 7) and 0x0F
                    if (rateAt < 13) kind = Kind(rateAt, (two shr 3) and 0x0F)
                    return
                }
                else -> i += length
            }
        }
    }

    private fun fragment(b: ByteArray, moof: Int, size: Int, k: Kind, out: ByteArrayOutputStream) {
        val head = find(b, moof + 8, moof + size, "tfhd")
        val run = find(b, moof + 8, moof + size, "trun")
        if (head < 0 || run < 0) return
        var usual = 0
        val given = int(b, head + 8) and 0xFFFFFF
        var i = head + 16
        if (given and 1 != 0) i += 8
        if (given and 2 != 0) i += 4
        if (given and 8 != 0) i += 4
        if (given and 0x10 != 0) usual = int(b, i)
        val has = int(b, run + 8) and 0xFFFFFF
        val count = int(b, run + 12)
        i = run + 16
        var at = moof + size + 8
        if (has and 1 != 0) { at = moof + int(b, i); i += 4 }
        if (has and 4 != 0) i += 4
        repeat(count) {
            if (has and 0x100 != 0) i += 4
            val n = if (has and 0x200 != 0) int(b, i).also { i += 4 } else usual
            if (has and 0x400 != 0) i += 4
            if (has and 0x800 != 0) i += 4
            if (n <= 0 || at + n > b.size) return
            val whole = n + 7
            out.write(0xFF); out.write(0xF1); out.write(0x40 or (k.rateAt shl 2) or (k.channels shr 2))
            out.write(((k.channels and 3) shl 6) or (whole shr 11)); out.write(whole shr 3); out.write(((whole and 7) shl 5) or 0x1F); out.write(0xFC)
            out.write(b, at, n)
            at += n
        }
    }

    /** Where the first box called [what] is between two places, also inside others. */
    private fun find(b: ByteArray, from: Int, to: Int, what: String): Int {
        for (i in from + 4..minOf(to, b.size) - 4) if (what.indices.all { b[i + it] == what[it].code.toByte() }) return i - 4
        return -1
    }

    companion object {
        private val FIRST = setOf("ftyp", "styp", "moof", "sidx", "emsg", "prft")

        fun looksLike(b: ByteArray): Boolean = b.size >= 8 && name(b, 0) in FIRST
        private fun name(b: ByteArray, at: Int) = String(b, at + 4, 4, Charsets.ISO_8859_1)
        private fun int(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)
        private fun sizeOf(b: ByteArray, at: Int) = int(b, at)
    }
}
