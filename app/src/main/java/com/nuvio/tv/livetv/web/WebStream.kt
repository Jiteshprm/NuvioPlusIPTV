package com.nuvio.tv.livetv.web

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.nuvio.tv.livetv.player.RadioTs
import com.nuvio.tv.livetv.thumbs.NativeThumbs
import com.nuvio.tv.livetv.thumbs.SeekThumbDecoders
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * What the player reads, copied for the web view as it comes in (see [TsRelay]). Off, or for anything that isn't a
 * transport stream, it costs a check per read. Nothing here may get in the player's way: a failure is dropped.
 */
internal object WebStream {
    val relay = TsRelay()
    val hls = WebHls({ relay.watch(it, follow = true) })

    /** The web view is on. */
    @Volatile var on = false
        set(value) { field = value; if (!value) { hls.stop(); relay.reset() } }

    private val ids = AtomicLong()
    /** The piece being read, so two loaders of one stream don't mix. */
    @Volatile private var reading: Piece? = null

    /** The player is about to open another stream: the one before is no longer what's on. */
    @UnstableApi
    fun next(): (HttpDataSource.Factory) -> HttpDataSource.Factory {
        val id = ids.incrementAndGet()
        local = null
        if (on) relay.leave(id)
        return { factory -> wrap(factory, id) }
    }

    /** One stream read by something other than the player's own loader (the rewind buffer). */
    fun input(): Input { local = null; return Input(ids.incrementAndGet()) }

    /** A recording the TV plays from its drive, and where it is in it (asked on the main thread). */
    class Local(val playlist: File, val positionMs: () -> Long)

    /** Set while one plays. None of it comes past here, so there's nothing to stream: only what was on before it. */
    @Volatile var local: Local? = null
        private set

    fun playsFile(playlist: File, positionMs: () -> Long) { relay.leave(ids.incrementAndGet()); local = Local(playlist, positionMs) }

    /** Nothing is played any more. */
    fun nothing() { relay.leave(ids.incrementAndGet()); local = null }

    class Input internal constructor(private val id: Long) {
        private var piece: Piece? = null
        fun read(buffer: ByteArray, length: Int) {
            if (!on) return
            (piece ?: Piece(id).also { piece = it }).read(buffer, 0, length)
        }
        /** Its connection ended; the next bytes are from another one. */
        fun ended() { piece?.close(); piece = null }
    }

    @UnstableApi
    private fun wrap(factory: HttpDataSource.Factory, id: Long): HttpDataSource.Factory = object : HttpDataSource.Factory {
        override fun setDefaultRequestProperties(defaultRequestProperties: Map<String, String>): HttpDataSource.Factory {
            factory.setDefaultRequestProperties(defaultRequestProperties)
            return this
        }

        override fun createDataSource(): HttpDataSource {
            val network = factory.createDataSource()
            return object : HttpDataSource by network {
                private var piece: Piece? = null

                override fun open(dataSpec: DataSpec): Long {
                    piece?.close()
                    piece = null
                    return network.open(dataSpec)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val n = network.read(buffer, offset, length)
                    if (n > 0 && on) (piece ?: Piece(id).also { piece = it }).read(buffer, offset, n)
                    return n
                }

                override fun close() {
                    piece?.close()
                    piece = null
                    network.close()
                }
            }
        }
    }

    /**
     * A radio channel has no transport stream to copy: its sound is packed into one, as for a recording. The same one for
     * all the pieces of a channel, so that its clock goes on.
     */
    private class Radio(val id: Long) {
        private var sent = 0
        private val ts = RadioTs(::pass)
        val mp4 = SoundMp4()
        private fun pass(bytes: ByteArray, off: Int, len: Int) { if (isSound()) relay.feed(id, bytes, off, len) }
        private fun isSound() = ts.isSound
        @Synchronized fun next() { if (sent > 0) ts.reconnected(); sent = 0 }
        @Synchronized fun write(bytes: ByteArray, off: Int, len: Int) { sent += len; ts.write(bytes, off, len) }
        @Synchronized fun whole(piece: ByteArray) {
            val had = mp4.picture
            mp4.frames(piece)?.let { ts.write(it, 0, it.size) }
            // A TV channel after all: its sound alone is of no use.
            if (mp4.picture && !had) relay.leave(id)
        }
    }
    private var radio: Radio? = null
    /** The stream that had a transport stream in it: what else it comes with (a playlist, sound of its own) is no radio. */
    private var television = -1L

    @Synchronized private fun radio(id: Long): Radio? =
        if (television == id || (radio?.id ?: -1L) > id) null else radio?.takeIf { it.id == id } ?: Radio(id).also { radio = it }

    /** One response. Its first bytes say whether it's a transport stream; a playlist, a key or an MP4 is left alone. */
    internal class Piece(private val id: Long) {
        private var start: ByteArray? = ByteArray(PROBE)
        private var size = 0
        private var passes = false
        private var sound: Radio? = null
        /** A piece of MP4, put together until it's whole. */
        private var mp4: ByteArrayOutputStream? = null

        fun read(buffer: ByteArray, offset: Int, length: Int) {
            runCatching {
                val probe = start
                if (probe == null) { more(buffer, offset, length); return }
                val n = minOf(length, PROBE - size)
                System.arraycopy(buffer, offset, probe, size, n)
                size += n
                if (size < PROBE) return
                start = null
                if (isTransportStream(probe)) {
                    passes = claim()
                    if (!passes) return
                    synchronized(WebStream) { television = id; radio = null }
                    relay.newPiece()
                } else {
                    val own = radio(id)?.takeIf { !it.mp4.picture && claim() } ?: return
                    sound = own
                    if (SoundMp4.looksLike(probe)) mp4 = ByteArrayOutputStream(256 * 1024) else own.next()
                }
                more(probe, 0, PROBE)
                if (length > n) more(buffer, offset + n, length - n)
            }
        }

        private fun more(buffer: ByteArray, offset: Int, length: Int) {
            if (passes) { relay.feed(id, buffer, offset, length); return }
            val own = sound ?: return
            val piece = mp4
            when {
                piece == null -> own.write(buffer, offset, length)
                // No radio station's piece is as long as this.
                piece.size() + length > MOST_SOUND -> { sound = null; mp4 = null }
                else -> piece.write(buffer, offset, length)
            }
        }

        /** One at a time per stream (its sound can come as a stream of its own); a newer stream doesn't wait for an older. */
        private fun claim(): Boolean = synchronized(WebStream) { (reading.let { it == null || it.id < id }).also { if (it) reading = this } }

        fun close() {
            val probe = start
            // One shorter than what it takes to tell: the first piece of a DASH channel can be.
            if (probe != null && size >= 8 && SoundMp4.looksLike(probe)) { start = null; radio(id)?.takeIf { !it.mp4.picture }?.whole(probe.copyOf(size)) }
            else mp4?.let { p -> runCatching { sound?.whole(p.toByteArray()) } }
            mp4 = null; sound = null
            synchronized(WebStream) { if (reading === this) reading = null }
        }
    }

    private const val PROBE = 188 * 4
    private const val MOST_SOUND = 2 * 1024 * 1024
    private const val MOST_PIECE = 64L * 1024 * 1024

    internal fun isTransportStream(b: ByteArray): Boolean =
        (0 until 188).any { i -> b[i] == TsRelay.SYNC && b[i + 188] == TsRelay.SYNC && b[i + 376] == TsRelay.SYNC }

    /** The last clean picture that came in, decoded; null when there is none. Slow: not for the main thread. */
    @Synchronized fun still(context: Context, maxW: Int, maxH: Int): Bitmap? {
        val bytes = relay.keyframe() ?: return null
        val mime = when (relay.format?.video) { "hevc" -> "video/hevc"; "mpeg2" -> "video/mpeg2"; else -> "video/avc" }
        val file = File(context.cacheDir, "webview-still.ts")
        return try {
            file.writeBytes(bytes)
            picture(file, mime, maxW, maxH)
        } catch (_: java.io.IOException) { null } finally { file.delete() }
    }

    /** A picture of the piece of the recording in [playlist] that's playing at [atMs]. Slow, as [still]. */
    @Synchronized fun still(playlist: File, atMs: Long, maxW: Int, maxH: Int): Bitmap? {
        val piece = runCatching { pieceAt(playlist, atMs) }.getOrNull() ?: return null
        return picture(piece, "video/avc", maxW, maxH)
    }

    internal fun pieceAt(playlist: File, atMs: Long): File? {
        val media = com.nuvio.tv.livetv.player.HlsPieces.parseMedia(playlist.readText())
        if (media.mapUri != null || media.encrypted) return null
        var end = 0.0
        val piece = media.pieces.firstOrNull { end += it.dur; end * 1000 > atMs } ?: media.pieces.lastOrNull() ?: return null
        return File(playlist.parentFile, piece.uri).takeIf { it.isFile && it.length() < MOST_PIECE }
    }

    private fun picture(file: File, mime: String, maxW: Int, maxH: Int): Bitmap? {
        // Android's own reader gives the full size, but may want a decoder the playing video needs.
        val full = if (SeekThumbDecoders.safe(mime, 1920, 1080)) runCatching { decode(file, maxW, maxH) }.getOrNull() else null
        return full ?: runCatching { NativeThumbs.Reader.open(file.path)?.let { r -> try { r.frameAt(0, 320, 180) } finally { r.close() } } }.getOrNull()
    }

    private fun decode(file: File, maxW: Int, maxH: Int): Bitmap? {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(file.path)
            return if (Build.VERSION.SDK_INT >= 27) reader.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxW, maxH)
            else reader.getFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } finally { runCatching { reader.release() } }
    }
}
