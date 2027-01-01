package com.nuvio.tv.livetv.player

/**
 * Radio streams are often nothing but sound frames, one after the other (MP3 or AAC), and [TsSegmenter] can only cut
 * MPEG-TS. This stands before it: TS goes through as it is, and plain sound is packed into TS, unchanged, with a clock
 * counted from its own frames.
 *
 * A station can cut its stream in the middle of a frame (where an advert goes in), and a recording begins in the middle of
 * it. An MP3 frame keeps part of its sound in the ones before it, so what's left of the two sides doesn't fit together and
 * comes out as a loud pop. Those frames are kept, for their time and for what the next ones need, but made silent.
 */
internal class RadioTs(private val out: (ByteArray, Int, Int) -> Unit) {
    private enum class Kind { UNKNOWN, AS_IT_IS, SOUND }
    /** [side]: where the layout of an MP3 frame's sound begins in it, and [sideSize] its length; 0 for other sound. */
    private class Frame(val size: Int, val samples: Int, val rate: Int, val streamType: Int, val mark: Int, val side: Int = 0, val sideSize: Int = 0)

    private var kind = Kind.UNKNOWN
    private var buf = ByteArray(16 * 1024)
    private var from = 0
    private var to = 0

    /** What every frame of this stream has in common; anything else is skipped as something in between. */
    private var mark = 0
    private var streamType = 0
    private var rate = 0
    /** Samples packed so far, which is the clock. */
    private var samples = 0L
    private var clockBefore = 0L
    /** How much sound the MP3 frames so far had room for, from where on all of that is there, and up to where it's used. */
    private var room = 0L
    private var intact = 0L
    private var used = 0L
    private val pes = java.io.ByteArrayOutputStream()
    private var pesSamples = 0
    private var pesCount = 0L
    private var tablesCount = 0
    private var soundCount = 0
    private val packet = ByteArray(PACKET)

    /** True once it's known to be plain sound. */
    val isSound: Boolean get() = kind == Kind.SOUND

    fun write(bytes: ByteArray, off: Int, len: Int) {
        if (kind == Kind.AS_IT_IS) { out(bytes, off, len); return }
        keep(bytes, off, len)
        if (kind == Kind.UNKNOWN) decide()
        if (kind == Kind.SOUND) pack()
    }

    /** Another connection comes next: what's half in is dropped, and the clock carries on. */
    fun reconnected() {
        finish()
        from = 0; to = 0; intact = room; used = room
        // The other end can send something else now (another copy of the channel).
        kind = Kind.UNKNOWN
    }

    /** The end: what's still waiting for a full packet, or for the frame after it, goes out. */
    fun finish() {
        if (kind != Kind.SOUND) return
        frameAt(from)?.takeIf { it.mark == mark && from + it.size <= to }?.let(::take)
        flush()
    }

    private fun keep(bytes: ByteArray, off: Int, len: Int) {
        if (to + len > buf.size) {
            val need = to - from + len
            val next = if (need > buf.size) ByteArray(maxOf(need, buf.size * 2)) else buf
            System.arraycopy(buf, from, next, 0, to - from)
            to -= from; from = 0; buf = next
        }
        System.arraycopy(bytes, off, buf, to, len); to += len
    }

    private fun decide() {
        val had = to - from
        if (had < PACKET * 4) return
        // The packets of a TS can hold sound frames too, so that's looked for first.
        val ts = (0 until PACKET).any { i -> (0..2).all { buf[from + i + it * PACKET] == SYNC } }
        val first = if (ts) null else firstOfThree()
        when {
            first != null -> {
                val f = checkNotNull(frameAt(first))
                if (f.rate != rate && rate > 0) { clockBefore += clockOf(samples); samples = 0 }
                kind = Kind.SOUND; from = first; mark = f.mark; streamType = f.streamType; rate = f.rate
            }
            ts || had >= LOOK_AT_MOST -> { kind = Kind.AS_IT_IS; out(buf, from, had); from = 0; to = 0 }
        }
    }

    private fun firstOfThree(only: Int = -1): Int? = (if (only >= 0) only..only else from until to - 4).firstOrNull { i ->
        var at = i
        val first = frameAt(i) ?: return@firstOrNull false
        repeat(2) {
            at += (frameAt(at) ?: return@firstOrNull false).size
            if (at + HEADER > to || frameAt(at)?.mark != first.mark) return@firstOrNull false
        }
        true
    }

    private fun pack() {
        while (to - from >= HEADER) {
            val f = frameAt(from)
            if (f == null) { from++; continue }
            if (f.mark != mark) {
                // Sound of another kind from here on, or something that only looks like it.
                if (to - from < f.size * 3 + HEADER) return
                if (firstOfThree(only = from) == null) { from++; continue }
                flush(); pesCount = 0; kind = Kind.UNKNOWN; decide()
                if (kind != Kind.SOUND) return
                continue
            }
            val next = from + f.size
            if (next + HEADER > to) return
            val after = frameAt(next)
            if (after != null && after.mark != mark && to - next < after.size * 3 + HEADER) return
            // A tag can stand between two songs.
            val whole = after != null && (after.mark == mark || firstOfThree(only = next) != null) || TAGS.any { t -> t.indices.all { buf[next + it] == t[it].code.toByte() } }
            if (whole) { take(f); continue }
            // It was cut off, and what comes after the cut is on its way inside it already.
            if (to - from < f.size * 5 + HEADER) return
            val start = from
            val goesOn = (start + 1..start + f.size * 2).firstOrNull { firstOfThree(only = it) != null }
            // (Not when the next one begins where its layout would be.)
            if (f.side > 0 && (goesOn == null || goesOn - start >= f.side + f.sideSize)) { silence(f); add(f) } else { flush(); samples += f.samples; from += f.size }
            intact = room; used = room
            if (goesOn != null) from = goesOn
        }
    }

    /** A whole frame, made silent when what it needs of the ones before it isn't there. */
    private fun take(f: Frame) {
        if (f.side > 0) {
            val sound = soundOf(f)
            val begins = room - backOf(f); val ends = begins + sound; val end = room + f.size - f.side - f.sideSize
            // Something in it doesn't add up: it was cut somewhere, and what it carries for the next one can't be trusted.
            val cut = sound < 0 || ends > end || begins in intact until used
            if (cut || begins < intact) silence(f)
            // The next one's sound begins where this one's ends, also when this one can't be heard: after a frame or two
            // all they need is there again, however far back they reach.
            if (cut) { intact = end; used = end } else used = ends
        }
        add(f)
    }

    private fun add(f: Frame) {
        pes.write(buf, from, f.size); from += f.size
        pesSamples += f.samples
        if (f.side > 0) room += f.size - f.side - f.sideSize
        if (pesSamples * 1000L >= rate * PES_MS || pes.size() > PES_MOST) flush()
    }

    private fun bits(at: Int, first: Int, count: Int): Int {
        var v = 0
        for (i in first until first + count) v = (v shl 1) or ((buf[at + i / 8].toInt() shr (7 - i % 8)) and 1)
        return v
    }

    private fun Frame.one() = streamType == 0x03
    private fun Frame.single() = sideSize == if (one()) 17 else 9

    /** How far back in the frames before it an MP3 frame's sound begins. */
    private fun backOf(f: Frame) = bits(from + f.side, 0, if (f.one()) 9 else 8)

    /** How much sound it has, in bytes; -1 when its layout can't be right. */
    private fun soundOf(f: Frame): Int {
        val ways = if (f.single()) 1 else 2
        var at = if (f.one()) (if (ways == 1) 18 else 20) else 8 + ways
        var all = 0
        repeat(if (f.one()) 2 * ways else ways) {
            if (bits(from + f.side, at + 12, 9) > 288) return -1
            all += bits(from + f.side, at, 12); at += if (f.one()) 59 else 63
        }
        return (all + 7) / 8
    }

    /** No sound in this frame. What it carries for the next ones stays, and so does what the ones before it carry for them. */
    private fun silence(f: Frame) {
        val side = from + f.side
        val back = minOf(backOf(f).toLong(), room - intact).toInt()
        buf.fill(0, side, side + f.sideSize)
        // (A player drops everything up to there.)
        if (f.one()) { buf[side] = (back shr 1).toByte(); buf[side + 1] = ((back and 1) shl 7).toByte() } else buf[side] = back.toByte()
        if (f.side == 6) {
            var crc = 0xFFFF
            fun add(b: Byte) { crc = crc xor ((b.toInt() and 0xFF) shl 8); repeat(8) { crc = (if (crc and 0x8000 != 0) (crc shl 1) xor 0x8005 else crc shl 1) and 0xFFFF } }
            add(buf[from + 2]); add(buf[from + 3]); for (i in side until side + f.sideSize) add(buf[i])
            buf[from + 4] = (crc shr 8).toByte(); buf[from + 5] = crc.toByte()
        }
    }

    private fun clockOf(count: Long): Long = count * 90_000L / rate.coerceAtLeast(1)

    /** The frames gathered so far, as one PES packet the player can start at. */
    private fun flush() {
        if (pes.size() == 0) return
        if (pesCount++ % TABLES_EVERY == 0L) { table(0, pat()); table(PMT_PID, pmt()) }
        val sound = pes.toByteArray(); pes.reset()
        val clock = (START + clockBefore + clockOf(samples)) and CLOCK_MASK
        samples += pesSamples; pesSamples = 0
        val head = ByteArray(14)
        head[2] = 1; head[3] = 0xC0.toByte()
        val length = sound.size + 8
        head[4] = (length shr 8).toByte(); head[5] = length.toByte()
        head[6] = 0x84.toByte(); head[7] = 0x80.toByte(); head[8] = 5
        head[9] = (0x21 or ((clock shr 29).toInt() and 0x0E)).toByte()
        head[10] = (clock shr 22).toByte(); head[11] = ((clock shr 14).toInt() or 1).toByte()
        head[12] = (clock shr 7).toByte(); head[13] = ((clock shl 1).toInt() or 1).toByte()
        val whole = head + sound
        var at = 0
        while (at < whole.size) {
            val start = at == 0
            val left = whole.size - at
            // The first packet carries the clock and can be started from; the last one is filled up.
            var field = if (start) 8 else 0
            val room = PACKET - 4 - field
            if (left < room) field += room - left
            val here = PACKET - 4 - field
            packet[0] = SYNC
            packet[1] = ((if (start) 0x40 else 0) or (PID shr 8)).toByte(); packet[2] = PID.toByte()
            packet[3] = ((if (field > 0) 0x30 else 0x10) or (soundCount++ and 0x0F)).toByte()
            if (field > 0) {
                packet[4] = (field - 1).toByte()
                if (field > 1) packet[5] = if (start) 0x50 else 0
                for (i in 6 until 4 + field) packet[i] = 0xFF.toByte()
                if (start) clock((clock - LEAD) and CLOCK_MASK)
            }
            System.arraycopy(whole, at, packet, 4 + field, here)
            out(packet, 0, PACKET)
            at += here
        }
    }

    private fun clock(pcr: Long) {
        packet[6] = (pcr shr 25).toByte(); packet[7] = (pcr shr 17).toByte(); packet[8] = (pcr shr 9).toByte()
        packet[9] = (pcr shr 1).toByte(); packet[10] = (((pcr and 1) shl 7).toInt() or 0x7E).toByte(); packet[11] = 0
    }

    private fun table(pid: Int, section: ByteArray) {
        packet.fill(0xFF.toByte())
        packet[0] = SYNC; packet[1] = (0x40 or (pid shr 8)).toByte(); packet[2] = pid.toByte()
        // Both tables go together, so one count does for the two.
        packet[3] = (0x10 or (tablesCount and 0x0F)).toByte(); packet[4] = 0
        if (pid != 0) tablesCount++
        System.arraycopy(section, 0, packet, 5, section.size)
        out(packet, 0, PACKET)
    }

    private fun pat() = section(0x00, byteArrayOf(0, 1, (0xE0 or (PMT_PID shr 8)).toByte(), PMT_PID.toByte()))
    private fun pmt() = section(0x02, byteArrayOf(
        (0xE0 or (PID shr 8)).toByte(), PID.toByte(), 0xF0.toByte(), 0,
        streamType.toByte(), (0xE0 or (PID shr 8)).toByte(), PID.toByte(), 0xF0.toByte(), 0))

    private fun section(id: Int, body: ByteArray): ByteArray {
        val length = body.size + 9
        val s = byteArrayOf(id.toByte(), (0xB0 or (length shr 8)).toByte(), length.toByte(), 0, 1, 0xC1.toByte(), 0, 0) + body
        var crc = -1
        for (b in s) { crc = crc xor (b.toInt() shl 24); repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 } }
        return s + byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte())
    }

    /** The sound frame whose header is at [i]; null when there's none. */
    private fun frameAt(i: Int): Frame? {
        if (i + HEADER > to || buf[i] != 0xFF.toByte()) return null
        val b1 = buf[i + 1].toInt() and 0xFF; val b2 = buf[i + 2].toInt() and 0xFF; val b3 = buf[i + 3].toInt() and 0xFF
        // AAC with ADTS headers.
        if (b1 and 0xF6 == 0xF0) {
            val rate = AAC_RATES.getOrNull((b2 shr 2) and 0x0F) ?: return null
            val size = ((b3 and 3) shl 11) or ((buf[i + 4].toInt() and 0xFF) shl 3) or ((buf[i + 5].toInt() and 0xFF) shr 5)
            if (size < HEADER) return null
            return Frame(size, 1024 * ((buf[i + 6].toInt() and 3) + 1), rate, 0x0F, (b1 shl 8) or (b2 and 0xFC))
        }
        // MPEG sound, layers I to III.
        if (b1 and 0xE0 != 0xE0) return null
        val version = (b1 shr 3) and 3; val layer = 4 - ((b1 shr 1) and 3)
        val bits = (b2 shr 4) and 0x0F; val rateAt = (b2 shr 2) and 3
        if (version == 1 || layer == 4 || bits == 0 || bits == 15 || rateAt == 3) return null
        val one = version == 3
        val rate = MPEG_RATES[rateAt] shr (when (version) { 3 -> 0; 2 -> 1; else -> 2 })
        val kbps = (if (one) MPEG1_KBPS[layer - 1] else if (layer == 1) MPEG2_L1_KBPS else MPEG2_KBPS)[bits - 1]
        val pad = (b2 shr 1) and 1
        val samples = when { layer == 1 -> 384; layer == 2 || one -> 1152; else -> 576 }
        val size = if (layer == 1) (12_000 * kbps / rate + pad) * 4 else samples / 8 * 1000 * kbps / rate + pad
        if (size < HEADER) return null
        val single = b3 shr 6 == 3
        val side = if (layer != 3) 0 else if (b1 and 1 == 0) 6 else 4
        val sideSize = if (layer != 3) 0 else if (one) (if (single) 17 else 32) else if (single) 9 else 17
        if (size < side + sideSize) return null
        return Frame(size, samples, rate, if (one) 0x03 else 0x04, (b1 and 0xFE shl 8) or (b2 and 0x0C), side, sideSize)
    }

    private companion object {
        const val PACKET = 188
        const val SYNC: Byte = 0x47
        const val HEADER = 7
        const val PID = 0x100
        const val PMT_PID = 0x1000
        /** The longest there is, of any kind. */
        const val MOST_FRAME = 8_191
        /** What comes before or after a song in an MP3 file. */
        val TAGS = listOf("ID3", "TAG")
        const val PES_MS = 100L
        const val PES_MOST = 32 * 1024
        const val TABLES_EVERY = 5L
        /** Not sound by now: it isn't going to be. */
        const val LOOK_AT_MOST = 64 * 1024
        const val START = 90_000L
        /** The clock runs this far ahead of the sound, for the player to have it in time. */
        const val LEAD = 9_000L
        const val CLOCK_MASK = (1L shl 33) - 1
        val MPEG_RATES = intArrayOf(44_100, 48_000, 32_000)
        val AAC_RATES = intArrayOf(96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000, 7_350).toList()
        val MPEG1_KBPS = arrayOf(
            intArrayOf(32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448),
            intArrayOf(32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384),
            intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320))
        val MPEG2_L1_KBPS = intArrayOf(32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256)
        val MPEG2_KBPS = intArrayOf(8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
    }
}
