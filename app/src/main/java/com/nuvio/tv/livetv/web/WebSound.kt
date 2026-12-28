package com.nuvio.tv.livetv.web

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.AudioSyncFfmpegDecoder
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.MpegAudioUtil
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Turns a channel's Dolby or MPEG layer 2 sound into stereo AAC, for browsers that can't play it. It works on the copy
 * the web view gets, on a thread of its own: the TV's own sound is as it was.
 */
@OptIn(UnstableApi::class)
internal class WebSound private constructor(private val codec: String, private val pid: Int, private val done: (ByteArray) -> Unit) : TsRelay.Converter {
    private val queue = LinkedBlockingQueue<ByteArray>(MAX_WAITING)
    @Volatile private var stopped = false
    private val frames = SoundFrames(codec)
    private var count = 0

    private var encoder: MediaCodec? = null
    private var rate = 0
    private val info = MediaCodec.BufferInfo()

    private val thread = Thread({
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        try { run() } catch (_: InterruptedException) { } catch (e: Exception) { if (!stopped) Log.w(TAG, "Converting $codec stopped", e) }
    }, "WebSound").apply { isDaemon = true }

    /** Too far behind: dropped, rather than the player being held up. */
    override fun put(packet: ByteArray) { queue.offer(packet) }

    override fun stop() { stopped = true; thread.interrupt() }

    private fun run() {
        val decoder = AudioSyncFfmpegDecoder(Format.Builder().setSampleMimeType(MIME.getValue(codec)).setChannelCount(2).setSampleRate(48_000).build())
        try {
            while (!stopped) {
                val packet = queue.poll(1, TimeUnit.SECONDS)
                if (packet != null) for (f in frames.add(packet)) {
                    while (!stopped && !decoder.queue(f.bytes, f.time * 100 / 9)) { drain(decoder); Thread.sleep(2) }
                }
                drain(decoder)
            }
        } finally {
            runCatching { decoder.release() }
            encoder?.let { runCatching { it.stop() }; runCatching { it.release() } }
        }
    }

    private fun drain(decoder: AudioSyncFfmpegDecoder) {
        decoder.drain { pcm, timeUs -> encode(stereo(pcm, decoder.channelCount), decoder.sampleRate, timeUs) }
        read()
    }

    private fun encode(pcm: ByteArray, sampleRate: Int, timeUs: Long) {
        if (sampleRate != rate) {
            encoder?.let { runCatching { it.stop() }; runCatching { it.release() } }
            rate = sampleRate
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        }
        val e = encoder ?: return
        var at = 0
        while (at < pcm.size && !stopped) {
            val i = e.dequeueInputBuffer(10_000)
            read()
            if (i < 0) continue
            val buffer = e.getInputBuffer(i) ?: continue
            buffer.clear()
            val n = minOf(buffer.remaining() and 3.inv(), pcm.size - at)
            buffer.put(pcm, at, n)
            e.queueInputBuffer(i, 0, n, timeUs + at / 4 * 1_000_000L / rate, 0)
            at += n
        }
    }

    /** What the encoder has finished, on its way. */
    private fun read() {
        val e = encoder ?: return
        while (true) {
            val i = e.dequeueOutputBuffer(info, 0)
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (i < 0) continue
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val aac = ByteArray(info.size)
                e.getOutputBuffer(i)?.apply { position(info.offset); get(aac) }
                val packets = SoundPackets.aac(aac, rate, info.presentationTimeUs * 9 / 100, pid, count)
                count += packets.size / TsRelay.PACKET
                done(packets)
            }
            e.releaseOutputBuffer(i, false)
        }
    }

    companion object {
        private const val TAG = "WebSound"
        private const val MAX_WAITING = 4_000
        private val MIME = mapOf("ac3" to MimeTypes.AUDIO_AC3, "eac3" to MimeTypes.AUDIO_E_AC3, "mp2" to MimeTypes.AUDIO_MPEG_L2, "mp3" to MimeTypes.AUDIO_MPEG)

        /** Whether this device can turn [codec] into AAC. */
        fun can(codec: String?): Boolean = MIME[codec]?.let { AudioSyncFfmpegDecoder.supports(it) } == true

        fun start(codec: String, pid: Int, done: (ByteArray) -> Unit): WebSound? =
            if (can(codec)) WebSound(codec, pid, done).also { it.thread.start() } else null

        /** Two channels of 16 bits, from any number of floats (front left, right, centre, bass, then the ones behind). */
        internal fun stereo(pcm: ByteBuffer, channels: Int): ByteArray {
            val from = pcm.order(ByteOrder.nativeOrder()).asFloatBuffer()
            val n = if (channels > 0) from.remaining() / channels else 0
            val out = ByteBuffer.allocate(n * 4).order(ByteOrder.nativeOrder())
            val f = FloatArray(channels.coerceAtLeast(1))
            fun put(v: Float) { out.putShort((v * 32767f).toInt().coerceIn(-32768, 32767).toShort()) }
            repeat(n) {
                from.get(f)
                when (channels) {
                    1 -> { put(f[0]); put(f[0]) }
                    2 -> { put(f[0]); put(f[1]) }
                    else -> {
                        var l = f[0] + SIDE * f[2]
                        var r = f[1] + SIDE * f[2]
                        var c = if (channels == 5) 3 else 4 // five have no bass channel
                        while (c + 1 < channels) { l += SIDE * f[c]; r += SIDE * f[c + 1]; c += 2 }
                        put(l * ROOM); put(r * ROOM)
                    }
                }
            }
            return out.array()
        }

        private const val SIDE = 0.707f
        private const val ROOM = 0.75f
    }
}

/** Puts a sound track's packets back together into its frames, each with when it's heard (1/90000 s). */
@OptIn(UnstableApi::class)
internal class SoundFrames(private val codec: String) {
    class Frame(val bytes: ByteArray, val time: Long)

    private var data = ByteArray(0)
    /** Times that came with the packets: each is for the first frame that starts at or after a place in [data]. */
    private val stamps = ArrayDeque<Pair<Int, Long>>()
    private var time = -1L

    fun add(p: ByteArray): List<Frame> {
        val control = (p[3].toInt() shr 4) and 3
        var at = when (control) { 1 -> 4; 3 -> 5 + (p[4].toInt() and 0xFF); else -> return emptyList() }
        if (at >= TsRelay.PACKET) return emptyList()
        if (p[1].toInt() and 0x40 != 0) {
            if (at + 9 > TsRelay.PACKET || p[at].toInt() != 0 || p[at + 1].toInt() != 0 || p[at + 2].toInt() != 1) return emptyList()
            if (p[at + 7].toInt() and 0x80 != 0 && at + 14 <= TsRelay.PACKET) {
                val stamp = ((p[at + 9].toLong() shr 1) and 7 shl 30) or ((p[at + 10].toLong() and 0xFF) shl 22) or ((p[at + 11].toLong() and 0xFE) shl 14) or
                    ((p[at + 12].toLong() and 0xFF) shl 7) or ((p[at + 13].toLong() and 0xFE) shr 1)
                stamps += data.size to stamp
            }
            at += 9 + (p[at + 8].toInt() and 0xFF)
            if (at >= TsRelay.PACKET) return emptyList()
        }
        data += p.copyOfRange(at, TsRelay.PACKET)
        return frames()
    }

    private fun frames(): List<Frame> {
        val out = ArrayList<Frame>()
        var i = 0
        while (i + HEADER <= data.size) {
            val f = frameAt(i)
            if (f == null) { i++; continue }
            // The next one starts right behind it, or what looked like a frame wasn't one.
            if (i + f.size + 2 > data.size) break
            if (!startsAt(i + f.size)) { i++; continue }
            while (stamps.isNotEmpty() && stamps.first().first <= i) time = stamps.removeFirst().second
            if (time >= 0) {
                if (!f.extra) { out += Frame(data.copyOfRange(i, i + f.size), time); time = (time + f.samples * 90_000L / f.rate) and MASK }
            }
            i += f.size
        }
        if (i > 0) { data = data.copyOfRange(i, data.size); stamps.indices.forEach { n -> stamps[n] = stamps[n].let { (it.first - i).coerceAtLeast(0) to it.second } } }
        if (data.size > MAX) { data = ByteArray(0); stamps.clear() }
        return out
    }

    private class Found(val size: Int, val samples: Int, val rate: Int, val extra: Boolean)

    private fun startsAt(i: Int): Boolean = if (codec == "ac3" || codec == "eac3") data[i] == 0x0B.toByte() && data[i + 1] == 0x77.toByte()
        else data[i] == (-1).toByte() && data[i + 1].toInt() and 0xE0 == 0xE0

    private fun frameAt(i: Int): Found? {
        if (!startsAt(i)) return null
        val head = data.copyOfRange(i, minOf(i + 128, data.size)).copyOf(128)
        return runCatching {
            if (codec == "ac3" || codec == "eac3") {
                val info = Ac3Util.parseAc3SyncframeInfo(androidx.media3.common.util.ParsableBitArray(head))
                // Seven channels come as a frame of their own on top of five: those are left out.
                val extra = info.mimeType != MimeTypes.AUDIO_AC3 && ((head[2].toInt() shr 6) and 3 == 1 || (head[2].toInt() shr 3) and 7 != 0)
                Found(info.frameSize, info.sampleCount, info.sampleRate, extra)
            } else {
                val h = MpegAudioUtil.Header()
                if (!h.setForHeaderData(ByteBuffer.wrap(head).int)) null else Found(h.frameSize, h.samplesPerFrame, h.sampleRate, false)
            }
        }.getOrNull()?.takeIf { it.size > 0 && it.rate > 0 }
    }

    private companion object { const val HEADER = 32; const val MAX = 64 * 1024; const val MASK = (1L shl 33) - 1 }
}

/** AAC frames as packets of a transport stream. */
internal object SoundPackets {
    private val RATES = intArrayOf(96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000)

    /** One stereo [frame] heard at [time], for the track [pid]; [count] packets of it went before. */
    fun aac(frame: ByteArray, rate: Int, time: Long, pid: Int, count: Int): ByteArray {
        val size = frame.size + 7
        val adts = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), (0x40 or (RATES.indexOf(rate).coerceAtLeast(0) shl 2)).toByte(), (0x80 or (size shr 11)).toByte(),
            (size shr 3).toByte(), (((size and 7) shl 5) or 0x1F).toByte(), 0xFC.toByte())
        val t = time and ((1L shl 33) - 1)
        val rest = size + 8
        val data = ByteArrayOutputStream(size + 14).apply {
            write(byteArrayOf(0, 0, 1, 0xC0.toByte(), (rest shr 8).toByte(), rest.toByte(), 0x84.toByte(), 0x80.toByte(), 5,
                (0x21 or ((t shr 29).toInt() and 0x0E)).toByte(), (t shr 22).toByte(), (((t shr 14).toInt() and 0xFE) or 1).toByte(), (t shr 7).toByte(), (((t shl 1).toInt() and 0xFE) or 1).toByte()))
            write(adts); write(frame)
        }.toByteArray()
        val out = ByteArrayOutputStream()
        var at = 0
        var n = count
        while (at < data.size) {
            val part = minOf(184, data.size - at)
            val fill = 184 - part
            val p = ByteArray(TsRelay.PACKET) { -1 }
            p[0] = TsRelay.SYNC
            p[1] = ((if (at == 0) 0x40 else 0) or (pid shr 8)).toByte()
            p[2] = pid.toByte()
            p[3] = ((if (fill > 0) 0x30 else 0x10) or (n++ and 15)).toByte()
            if (fill > 0) { p[4] = (fill - 1).toByte(); if (fill > 1) p[5] = 0 }
            data.copyInto(p, 4 + fill, at, at + part)
            out.write(p)
            at += part
        }
        return out.toByteArray()
    }
}
