package com.nuvio.tv.livetv.web

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Hands the transport stream the player is reading on to whoever is watching in a browser. It only copies: the
 * player's bytes come in through [feed] as they arrive, so nothing is opened a second time at the provider.
 *
 *  - A viewer ([watch]) starts on a clean picture, with the stream's tables, and gets one video and one sound track
 *    (a browser can't use the rest). Sound it can't play is left out altogether.
 *  - Another channel, another format or a jump in the stream's clock ends every viewer's stream: a browser's player
 *    can't carry on across those, so the page connects again, which takes a moment.
 *    A player that can carry on (VLC) follows instead: it gets new tables and the next clean picture.
 *  - Sound a browser can't play can be handed over as AAC ([Sound.AAC], see [WebSound]), made only while someone wants it.
 *  - A viewer that doesn't keep up skips ahead to a later clean picture. The player never waits for one.
 *  - A radio channel has no pictures: a viewer can start anywhere, and gets the last seconds first to have some ahead.
 *  - The last clean picture is kept ([keyframe]), for a still when the screen itself can't be copied.
 */
internal class TsRelay(private val maxQueue: Int = 12 shl 20, private val maxGroup: Int = 8 shl 20,
    /** Starts turning a track's packets into AAC ones, or null where that can't be done. */
    private val converting: (codec: String, pid: Int, done: (ByteArray) -> Unit) -> Converter? = { codec, pid, done -> WebSound.start(codec, pid, done) },
) {

    enum class Sound { NONE, SENT, AAC }

    /** Gets the packets of one track, in order; must not block. */
    interface Converter { fun put(packet: ByteArray); fun stop() }

    /** [video]: null for a channel that is only sound. */
    data class Format(val video: String?, val audio: String?)

    private class Track(val pid: Int, val type: Int, val codec: String, val descriptors: ByteArray)

    private var source = 0L
    private val pkt = ByteArray(PACKET)
    private var fill = 0
    private var synced = false

    /** Where the tables of every program it lists are. A receiver sends one channel of several on the same frequency, but still lists them all. */
    private val pmtPids = HashSet<Int>()
    /** The one that's really in the stream, once it has come. */
    private var pmtPid = -1
    private var sectionPid = -1
    private val section = ByteArrayOutputStream()
    private var sectionLength = -1
    private var video: Track? = null
    private var audio: Track? = null
    private var pcrPid = -1
    private var lastPcr = -1L
    /** Layer 2 sound is announced like MP3, but no browser plays it: told apart by its first frame. */
    private var layer = 0

    /** Everything since the last clean picture, while somebody is watching. */
    private var group = ByteArrayOutputStream()
    private var grouping = false
    /** For sound only: the stretches before [group], and when that one began. */
    private val before = ArrayDeque<ByteArray>()
    private var groupPcr = -1L
    /** The clean picture being put together, and how many pictures it has so far. */
    private var building: ByteArrayOutputStream? = null
    private var pictures = 0
    private var still: ByteArray? = null

    private val viewers = ArrayList<Viewer>()
    private var converter: Converter? = null
    private var converterFailed = false

    @get:Synchronized val format: Format?
        get() = if (video == null && audio == null) null else Format(video?.codec, soundCodec())
    private val onlySound get() = video == null && audio != null

    @get:Synchronized val watching: Int get() = viewers.size

    /** One clean picture (and the few after it) with its tables, or null. */
    @Synchronized fun keyframe(): ByteArray? = still

    /** Another stream is being played, or none: what was kept is no longer what's on. */
    @Synchronized fun reset() {
        fill = 0
        synced = false
        pmtPids.clear()
        pmtPid = -1
        sectionLength = -1
        video = null
        audio = null
        pcrPid = -1
        lastPcr = -1L
        layer = 0
        still = null
        building = null
        restart()
    }

    /** What's played doesn't come by here: nothing is on, whatever still arrives of streams before [id]. */
    @Synchronized fun leave(id: Long) { source = maxOf(source, id); reset() }

    /** The bytes that follow don't carry on from the last ones packet by packet (another piece of the same stream). */
    @Synchronized fun newPiece() { fill = 0; synced = false }

    /** What the player has just read. [from] tells streams apart: a newer one takes over, an older one is ignored. */
    @Synchronized fun feed(from: Long, bytes: ByteArray, offset: Int, length: Int) {
        if (from < source) return
        if (from > source) { source = from; reset() }
        var i = offset
        val end = offset + length
        while (i < end) {
            if (!synced) {
                if (bytes[i] != SYNC) { i++; continue }
                synced = true
                fill = 0
            }
            val n = minOf(PACKET - fill, end - i)
            System.arraycopy(bytes, i, pkt, fill, n)
            fill += n
            i += n
            if (fill == PACKET) {
                fill = 0
                if (pkt[0] != SYNC) { synced = false; continue }
                packet(pkt)
            }
        }
        viewers.forEach { it.flush() }
    }

    /** The stream as a browser can play it, from the next clean picture on. Blocks on reading; ends at -1. */
    @Synchronized fun watch(sound: Sound, follow: Boolean = false): InputStream = Viewer(sound, follow).also { v ->
        viewers += v
        if (!grouping || group.size() == 0) return@also
        val packets = before.fold(ByteArray(0)) { all, part -> all + part } + group.toByteArray()
        v.begin(packets)
        // Its sound from there on as well, unless somebody else's is being made already.
        val pid = audio?.pid
        if (v.converted && converter == null) for (i in packets.indices step PACKET) if (pid13(packets, i + 1) == pid) convert(packets.copyOfRange(i, i + PACKET))
    }

    // ------------------------------------------------------------ the stream

    private fun packet(p: ByteArray) {
        val pid = ((p[1].toInt() and 0x1F) shl 8) or (p[2].toInt() and 0xFF)
        val starts = (p[1].toInt() and 0x40) != 0
        val control = (p[3].toInt() shr 4) and 0x3
        val adaptation = if (control >= 2) p[4].toInt() and 0xFF else -1
        val at = when (control) { 1 -> 4; 3 -> 5 + adaptation; else -> PACKET }
        if (pid == 0) { if (starts && at < PACKET) readPat(p, at); return }
        if (if (pmtPid >= 0) pid == pmtPid else pid in pmtPids) { if (at < PACKET) readPmt(pid, p, at, starts); return }
        val v = video
        if (v == null && audio == null) return
        if (pid == pcrPid && adaptation >= 7 && (p[5].toInt() and 0x10) != 0 && jumped(clock(p, 6))) restart()
        val isVideo = v != null && pid == v.pid
        val isAudio = pid == audio?.pid
        if (!isVideo && !isAudio && pid != pcrPid) return
        if (isAudio && starts && layer == 0 && at < PACKET) layer = mpegLayer(p, at)
        val clean = if (onlySound) isAudio && starts && (groupPcr < 0 || ((lastPcr - groupPcr) and CLOCK_MASK) >= SOUND_STRETCH || group.size() > MAX_STRETCH)
            else isVideo && starts && ((adaptation > 0 && (p[5].toInt() and 0x40) != 0) || (at < PACKET && opensClean(p, at, v!!.codec)))
        if (isVideo && starts) picture(clean)
        building?.let { b -> if (!isAudio) { if (b.size() < MAX_STILL) b.write(p, 0, PACKET) else building = null } }
        if (clean) {
            if (onlySound) { if (group.size() > 0) before.addLast(group.toByteArray()); if (before.size > STRETCHES) before.removeFirst(); groupPcr = lastPcr }
            group = ByteArrayOutputStream(if (viewers.isEmpty() || onlySound) 32 else 1 shl 20)
            grouping = viewers.isNotEmpty() || onlySound
        }
        if (grouping) { if (group.size() < maxGroup) group.write(p, 0, PACKET) else { grouping = false; group = ByteArrayOutputStream() } }
        if (viewers.isNotEmpty()) viewers.forEach { it.offer(p, isAudio, clean) }
        if (isAudio && viewers.any { it.converted }) convert(p)
    }

    /** What its codec is called; layer 2 is only known once a frame has come. */
    private fun soundCodec(): String? = audio?.let { if (it.codec == "mp3" && layer == 2) "mp2" else it.codec }

    private fun convert(p: ByteArray) {
        val a = audio ?: return
        if (converter == null && !converterFailed) {
            var mine: Converter? = null
            mine = converting(soundCodec() ?: return, a.pid) { packets -> converted(mine, packets) }
            converter = mine
            converterFailed = mine == null
        }
        converter?.put(p.copyOf())
    }

    @Synchronized private fun converted(from: Converter?, packets: ByteArray) {
        if (from == null || from !== converter) return
        viewers.forEach { it.offerConverted(packets) }
    }

    private fun stopConverting() { converter?.stop(); converter = null; converterFailed = false }

    /** Counts pictures into the still: a decoder gives the first one back once it has seen a few more. */
    private fun picture(clean: Boolean) {
        if (clean) { building = ByteArrayOutputStream(256 * 1024).apply { write(tables(Sound.NONE, 0, 0)) }; pictures = 0 }
        val b = building ?: return
        if (++pictures > STILL_PICTURES) { still = b.toByteArray(); building = null }
    }

    private fun jumped(pcr: Long): Boolean {
        val last = lastPcr
        lastPcr = pcr
        if (last < 0) return false
        val step = (pcr - last) and CLOCK_MASK
        return minOf(step, CLOCK_MASK - step) > MAX_STEP
    }

    /** Ends what viewers have: what comes next doesn't follow from it. */
    private fun restart() {
        grouping = false
        group = ByteArrayOutputStream()
        before.clear()
        groupPcr = -1
        building = null
        stopConverting()
        // Whoever hasn't had anything yet can begin with what comes.
        viewers.filter { it.begun }.forEach { it.changed() }
    }

    private fun readPat(p: ByteArray, at: Int) {
        var i = at + 1 + (p[at].toInt() and 0xFF)
        if (i + 12 > PACKET || p[i].toInt() != 0) return
        val end = minOf(i + 3 + length12(p, i + 1) - 4, PACKET)
        i += 8
        val listed = HashSet<Int>()
        while (i + 4 <= end) {
            val program = ((p[i].toInt() and 0xFF) shl 8) or (p[i + 1].toInt() and 0xFF)
            if (program != 0) listed += pid13(p, i + 2)
            i += 4
        }
        if (listed.isEmpty() || listed == pmtPids) return
        pmtPids.clear()
        pmtPids += listed
        if (pmtPid !in listed) { pmtPid = -1; sectionLength = -1 }
    }

    /** The program's tracks. The table can take more than one packet. */
    private fun readPmt(pid: Int, p: ByteArray, at: Int, starts: Boolean) {
        var i = at
        if (starts) {
            i = at + 1 + (p[at].toInt() and 0xFF)
            if (i + 3 > PACKET || p[i].toInt() != 2) { sectionLength = -1; return }
            section.reset()
            sectionPid = pid
            sectionLength = 3 + length12(p, i + 1)
        } else if (sectionLength < 0 || pid != sectionPid) return
        section.write(p, i, minOf(PACKET - i, sectionLength - section.size()))
        if (section.size() < sectionLength) return
        val s = section.toByteArray()
        sectionLength = -1
        if (s.size < 16) return
        var at2 = 12 + length12(s, 10)
        val tracks = ArrayList<Track>()
        while (at2 + 5 <= s.size - 4) {
            val type = s[at2].toInt() and 0xFF
            val info = length12(s, at2 + 3)
            val descriptors = s.copyOfRange(at2 + 5, minOf(at2 + 5 + info, s.size - 4).coerceAtLeast(at2 + 5))
            codecOf(type, descriptors)?.let { tracks += Track(pid13(s, at2 + 1), type, it, descriptors) }
            at2 += 5 + info
        }
        val v = tracks.firstOrNull { it.codec in VIDEO }
        val a = tracks.firstOrNull { it.codec !in VIDEO }
        // Sound alone only counts as a channel where it's the one there is.
        if (pmtPid < 0) { if (v == null && (a == null || pmtPids.size > 1)) return; pmtPid = pid }
        if (v?.pid == video?.pid && v?.type == video?.type && a?.pid == audio?.pid && a?.codec == audio?.codec) return
        val had = video != null || audio != null
        video = v
        audio = a
        layer = 0
        pcrPid = pid13(s, 8)
        if (had) restart()
    }

    // ------------------------------------------------------------ what a viewer gets

    /** This program's tables with only the tracks a viewer gets. */
    private fun tables(sound: Sound, count: Int, version: Int): ByteArray {
        val v = video
        if (v == null && audio == null) return ByteArray(0)
        val a = when {
            sound == Sound.NONE -> null
            sound == Sound.AAC && soundCodec() != "aac" -> audio?.let { Track(it.pid, 0x0F, "aac", ByteArray(0)) }
            else -> audio
        }
        val pat = byteArrayOf(0, 1, (0xE0 or (PMT_OUT shr 8)).toByte(), PMT_OUT.toByte())
        val body = ByteArrayOutputStream()
        body.write(0xE0 or (pcrPid shr 8)); body.write(pcrPid); body.write(0xF0); body.write(0)
        for (t in listOfNotNull(v, a)) {
            body.write(t.type); body.write(0xE0 or (t.pid shr 8)); body.write(t.pid)
            body.write(0xF0 or (t.descriptors.size shr 8)); body.write(t.descriptors.size); body.write(t.descriptors)
        }
        return table(0, 0, pat, count, version) + table(PMT_OUT, 2, body.toByteArray(), count, version)
    }

    private fun table(pid: Int, id: Int, body: ByteArray, count: Int, version: Int): ByteArray {
        val s = ByteArrayOutputStream()
        val length = 5 + body.size + 4
        s.write(id); s.write(0xB0 or (length shr 8)); s.write(length)
        s.write(0); s.write(1); s.write(0xC1 or ((version and 0x1F) shl 1)); s.write(0); s.write(0)
        s.write(body)
        val crc = crc32(s.toByteArray())
        for (shift in 24 downTo 0 step 8) s.write(crc ushr shift)
        val out = ByteArray(PACKET) { -1 }
        val bytes = s.toByteArray()
        if (bytes.size > PACKET - 5) return ByteArray(0)
        out[0] = SYNC
        out[1] = (0x40 or (pid shr 8)).toByte()
        out[2] = pid.toByte()
        out[3] = (0x10 or (count and 0xF)).toByte()
        out[4] = 0
        bytes.copyInto(out, 5)
        return out
    }

    /** Guarded by the relay, except for its queue, which has a lock of its own: the browser reads at its own pace. */
    private inner class Viewer(private val sound: Sound, private val follow: Boolean) : InputStream() {
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") private val lock = Object()
        private val queue = ArrayDeque<ByteArray>()
        private var queued = 0
        private var headAt = 0
        private var over = false
        private var waiting = true
        private var tablesSent = 0
        /** Goes up when what follows doesn't carry on from what came before, so players read the tables again. */
        private var version = 0
        val begun get() = tablesSent > 0
        /** It wants the sound as AAC, and it isn't that already. */
        val converted get() = sound == Sound.AAC && soundCodec() != "aac"
        private val quiet = if (follow) FOLLOW_SILENCE_MS else SILENCE_MS
        private var chunk = ByteArrayOutputStream(64 * 1024)

        fun begin(packets: ByteArray) {
            waiting = false
            chunk.write(tables(sound, tablesSent++, version))
            val skip = if (sound == Sound.NONE || converted) audio?.pid ?: -1 else -1
            for (i in packets.indices step PACKET) if (skip < 0 || pid13(packets, i + 1) != skip) chunk.write(packets, i, PACKET)
            flush()
        }

        fun offer(p: ByteArray, isAudio: Boolean, clean: Boolean) {
            if (clean) { waiting = false; chunk.write(tables(sound, tablesSent++, version)) }
            if (waiting || (isAudio && (sound == Sound.NONE || converted))) return
            chunk.write(p, 0, PACKET)
        }

        fun offerConverted(packets: ByteArray) {
            if (waiting || !converted) return
            chunk.write(packets)
            flush()
        }

        fun changed() { if (follow) { flush(); waiting = true; version++ } else end() }

        fun flush() {
            if (chunk.size() == 0) return
            val bytes = chunk.toByteArray()
            chunk = ByteArrayOutputStream(64 * 1024)
            synchronized(lock) {
                if (over) return
                if (queued + bytes.size > maxQueue) {
                    // Too far behind: from the next clean picture instead.
                    queue.clear(); queued = 0; headAt = 0
                    waiting = true
                } else { queue.addLast(bytes); queued += bytes.size }
                lock.notifyAll()
            }
        }

        fun end() {
            viewers.remove(this)
            synchronized(lock) { over = true; lock.notifyAll() }
        }

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            synchronized(lock) {
                var waited = 0L
                while (queue.isEmpty()) {
                    if (over || waited >= quiet) return -1
                    val from = System.nanoTime()
                    lock.wait(quiet - waited)
                    waited += (System.nanoTime() - from) / 1_000_000
                }
                val head = queue.first()
                val n = minOf(len, head.size - headAt)
                System.arraycopy(head, headAt, b, off, n)
                headAt += n
                queued -= n
                if (headAt == head.size) { queue.removeFirst(); headAt = 0 }
                return n
            }
        }

        override fun close() = synchronized(this@TsRelay) {
            end()
            if (viewers.none { it.converted }) stopConverting()
        }
    }

    internal companion object {
        const val PACKET = 188
        const val SYNC: Byte = 0x47
        private const val PMT_OUT = 0x1000
        private const val MAX_STILL = 4 shl 20
        private const val STILL_PICTURES = 4
        /** Sound only: a place to begin every two seconds, and the last of these kept for who comes in. */
        private const val SOUND_STRETCH = 2 * 90_000L
        private const val MAX_STRETCH = 256 * 1024
        private const val STRETCHES = 4
        /** Nothing came in for this long: the channel has stopped. */
        private const val SILENCE_MS = 20_000L
        /** Someone who follows waits through a slow channel, or one that's changed a few times. */
        private const val FOLLOW_SILENCE_MS = 120_000L
        private const val CLOCK_MASK = (1L shl 33) - 1
        /** Ticks (90 kHz) between two clock marks that still belong to one stream. */
        private const val MAX_STEP = 5 * 90_000L
        private val VIDEO = setOf("h264", "hevc", "mpeg2")

        private fun pid13(b: ByteArray, at: Int) = ((b[at].toInt() and 0x1F) shl 8) or (b[at + 1].toInt() and 0xFF)
        private fun length12(b: ByteArray, at: Int) = ((b[at].toInt() and 0x0F) shl 8) or (b[at + 1].toInt() and 0xFF)

        private fun clock(b: ByteArray, at: Int): Long =
            ((b[at].toLong() and 0xFF) shl 25) or ((b[at + 1].toLong() and 0xFF) shl 17) or ((b[at + 2].toLong() and 0xFF) shl 9) or
                ((b[at + 3].toLong() and 0xFF) shl 1) or ((b[at + 4].toLong() and 0x80) shr 7)

        private fun codecOf(type: Int, descriptors: ByteArray): String? = when (type) {
            0x01, 0x02 -> "mpeg2"
            0x1B -> "h264"
            0x24 -> "hevc"
            0x03, 0x04 -> "mp3"
            0x0F, 0x11 -> "aac"
            0x81 -> "ac3"
            0x87 -> "eac3"
            0x06 -> tags(descriptors).let { if (0x6A in it) "ac3" else if (0x7A in it) "eac3" else null }
            else -> null
        }

        private fun tags(d: ByteArray): Set<Int> {
            val out = HashSet<Int>()
            var i = 0
            while (i + 2 <= d.size) { out += d[i].toInt() and 0xFF; i += 2 + (d[i + 1].toInt() and 0xFF) }
            return out
        }

        /** Where the track's own bytes begin in a packet that starts one of its units. */
        private fun payload(p: ByteArray, at: Int): Int =
            if (at + 9 <= PACKET && p[at].toInt() == 0 && p[at + 1].toInt() == 0 && p[at + 2].toInt() == 1) at + 9 + (p[at + 8].toInt() and 0xFF) else PACKET

        /** A picture that can be shown without the ones before it, going by its first units (not every stream marks them). */
        private fun opensClean(p: ByteArray, at: Int, codec: String): Boolean {
            var i = payload(p, at)
            while (i + 4 <= PACKET) {
                if (p[i].toInt() == 0 && p[i + 1].toInt() == 0 && p[i + 2].toInt() == 1) {
                    val unit = p[i + 3].toInt() and 0xFF
                    when (codec) {
                        "h264" -> if (unit and 0x1F == 5 || unit and 0x1F == 7) return true
                        "hevc" -> if ((unit shr 1) and 0x3F in 16..21 || (unit shr 1) and 0x3F in 32..33) return true
                        else -> if (unit == 0xB3) return true
                    }
                    i += 3
                } else i++
            }
            return false
        }

        /** The layer of MPEG sound (2 or 3), or 0 when its frame doesn't start in this packet. */
        private fun mpegLayer(p: ByteArray, at: Int): Int {
            val i = payload(p, at)
            if (i + 2 > PACKET || p[i].toInt() and 0xFF != 0xFF || p[i + 1].toInt() and 0xE0 != 0xE0) return 0
            return when ((p[i + 1].toInt() shr 1) and 0x3) { 1 -> 3; 2 -> 2; 3 -> 1; else -> 0 }
        }

        internal fun crc32(b: ByteArray): Int {
            var crc = -1
            for (x in b) {
                crc = crc xor (x.toInt() shl 24)
                repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
            }
            return crc
        }
    }
}
