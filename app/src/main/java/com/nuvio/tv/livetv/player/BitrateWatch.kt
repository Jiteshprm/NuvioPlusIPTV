package com.nuvio.tv.livetv.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.upstream.BandwidthMeter
import java.util.concurrent.atomic.AtomicLong

/**
 * The average bitrate of what's playing, sound and all, over about the last minute. Streams seldom say what theirs is, so
 * it's what came in divided by how long that plays: a channel that comes in faster than it plays at first counts the same.
 */
internal class BitrateWatch {
    private class Sample(val mediaMs: Long, val bytes: Long)

    private val read = AtomicLong()
    private val samples = ArrayDeque<Sample>()
    private var bufferedMs = -1L
    private var mediaMs = 0L

    fun read(bytes: Int) { read.addAndGet(bytes.toLong()) }

    /** Something else is played. */
    fun reset() { samples.clear(); bufferedMs = -1L; mediaMs = 0L }

    /** About once a second: how much is waiting to be played, and how much was played since the last time. */
    fun tick(waitingMs: Long, playedMs: Long) {
        if (bufferedMs >= 0) {
            val more = waitingMs - bufferedMs + playedMs
            // What was waiting is gone: a jump, or another stream.
            if (more < -SLACK_MS) reset() else mediaMs += more.coerceAtLeast(0L)
        }
        bufferedMs = waitingMs
        samples += Sample(mediaMs, read.get())
        while (samples.size > KEPT) samples.removeFirst()
    }

    /** In bits a second; null until enough has come in to tell. */
    fun average(): Long? {
        val first = samples.firstOrNull() ?: return null
        val last = samples.last()
        val span = last.mediaMs - first.mediaMs
        return if (span < ENOUGH_MS || last.bytes <= first.bytes) null else (last.bytes - first.bytes) * 8_000 / span
    }

    /** Counts what the player reads, wherever it comes from. Everything else goes on to [own]. */
    @UnstableApi
    inner class Meter(private val own: BandwidthMeter) : BandwidthMeter by own, TransferListener {
        override fun getTimeToFirstByteEstimateUs(): Long = own.timeToFirstByteEstimateUs
        override fun getTransferListener(): TransferListener = this
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { own.transferListener?.onTransferInitializing(source, dataSpec, isNetwork) }
        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { own.transferListener?.onTransferStart(source, dataSpec, isNetwork) }
        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            read(bytesTransferred)
            own.transferListener?.onBytesTransferred(source, dataSpec, isNetwork, bytesTransferred)
        }
        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { own.transferListener?.onTransferEnd(source, dataSpec, isNetwork) }
    }

    companion object {
        private const val KEPT = 60
        private const val ENOUGH_MS = 5_000L
        private const val SLACK_MS = 3_000L

        fun text(bits: Long): String = if (bits >= 1_000_000) "%.1f Mbps".format(java.util.Locale.US, bits / 1_000_000.0) else "${bits / 1_000} kbps"
    }
}
