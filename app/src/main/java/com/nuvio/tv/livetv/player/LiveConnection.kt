package com.nuvio.tv.livetv.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.nuvio.tv.livetv.data.isSmallLiveTvHeap
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** An open provider stream: the player's own HTTP source, or the rewind buffer's input. */
internal interface LiveInput {
    /** Bytes read, or -1 at the end. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
    fun close()
}

/**
 * The recording has this channel's connection and it's no longer coming through to the player.
 * A [FileNotFoundException] because Media3 doesn't retry those: any other error makes its loader
 * open the address again by itself, a second connection beside the recording's.
 */
internal class RecordingHasConnection : FileNotFoundException("The recording has this channel's connection")

/**
 * One open connection to the provider, which its owner (the player, or the rewind buffer) can lend
 * to a recording without closing it. For providers that allow a single connection: recording what
 * you're watching used to close the player's connection and open another, which stopped the picture.
 *
 *  - [lend] switches over between two reads. From then on the recording reads the provider and the
 *    owner gets a copy of the same bytes, so neither misses or repeats any.
 *  - The recording never waits for the owner. One that stops reading (a long pause) falls behind
 *    and gets [RecordingHasConnection]; one that leaves (another channel) just stops getting copies.
 *  - When the recording ends it hands the connection back ([Lease.handBack]) and the owner carries
 *    on reading it, again without a break. With no owner left it's closed.
 */
class LiveConnection internal constructor(
    private val network: LiveInput,
    private val limits: Limits = Limits.forThisDevice,
) {
    /** Bytes kept for a recording to start from, and how far the owner may fall behind it. */
    internal class Limits(val recent: Int, val behind: Int) {
        companion object {
            val forThisDevice: Limits by lazy {
                if (isSmallLiveTvHeap(Runtime.getRuntime().maxMemory())) Limits(2 shl 20, 8 shl 20)
                else Limits(8 shl 20, 24 shl 20)
            }
        }
    }

    // Held while the owner reads the network, so the switch happens between two reads. Fair:
    // the owner asks for it again straight after each read and would otherwise always win.
    private val lock = ReentrantLock(true)
    @Volatile private var lease: Lease? = null
    private var ownerGone = false
    private var ended = false
    private var closed = false
    private val recent = RecentBytes(limits.recent)
    @Volatile private var received = 0L

    /** A recording is reading this connection now. */
    internal val lent: Boolean get() = lease?.let { !it.returned } == true

    // ---------------------------------------------------------------- the owner

    internal fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        while (true) {
            val current = lease
            if (current != null) {
                val n = current.readForOwner(buffer, offset, length)
                if (n != HANDED_BACK) return n
                lock.withLock { if (lease === current) lease = null }
            } else lock.withLock {
                if (lease == null) {
                    val n = try {
                        network.read(buffer, offset, length)
                    } catch (failure: Throwable) {
                        ended = true
                        throw failure
                    }
                    if (n < 0) ended = true
                    if (n > 0) { received += n; recent.add(buffer, offset, n) }
                    return n
                }
            }
        }
    }

    /** The owner is done with it: closed now, or by the recording that has it. */
    internal fun close() = lock.withLock {
        if (!ownerGone) {
            ownerGone = true
            val current = lease
            current?.ownerLeft()
            if (current == null || current.returned) closeNetwork()
        }
    }

    /** Wakes an owner waiting for its copy, without waiting for a read in progress. */
    internal fun leave() { lease?.ownerLeft() }

    /** As a stream, for the rewind buffer's reader. */
    internal fun asStream(): InputStream = object : InputStream() {
        override fun read(): Int = ByteArray(1).let { one -> if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF }
        override fun read(b: ByteArray, off: Int, len: Int): Int = this@LiveConnection.read(b, off, len)
        override fun close() = this@LiveConnection.close()
    }

    private fun closeNetwork() {
        if (closed) return
        closed = true
        network.close()
    }

    // ---------------------------------------------------------------- the recording

    /**
     * Lends the connection to a recording, or null when it can't be (closed or failed, already
     * lent, or nothing has come in for a few seconds). Blocks briefly: not for the main thread.
     *
     * [unplayed]: how much of what has come in so far (0..1) hasn't been on screen yet. The recording
     * starts with that part, so it begins at what you were seeing rather than at the download's end.
     */
    internal fun lend(unplayed: Double, accept: () -> Boolean = { true }): Lease? {
        val until = System.nanoTime() + LEND_WAIT_NS
        while (true) {
            val left = until - System.nanoTime()
            if (left <= 0 || !lock.tryLock(left, TimeUnit.NANOSECONDS)) return null
            try {
                if (ownerGone || closed || ended) return null
                val current = lease
                if (current == null) {
                    if (!accept()) return null
                    val wanted = (received * unplayed.coerceIn(0.0, 1.0)).toLong().coerceAtMost(limits.recent.toLong()).toInt()
                    return Lease(fromPacketStart(recent.takeLast(wanted))).also { lease = it }
                }
                if (!current.returned) return null
            } finally {
                lock.unlock()
            }
            // The last recording has just handed it back; the owner is finishing its copies.
            Thread.sleep(20)
        }
    }

    /** The recording's side: the provider's stream, for one reader. */
    inner class Lease internal constructor(private var first: ByteArray) : InputStream() {
        private var firstAt = 0
        private val monitor = Object()
        private val queue = java.util.ArrayDeque<ByteArray>()
        private var headAt = 0
        private var queued = 0
        private var following = true
        private var lost = false
        private var handedBack = false
        private var failed = false
        /** Under [lock]: the owner reads the network again once it has taken its last copies. */
        @Volatile internal var returned = false
            private set
        @Volatile private var done = false
        @Volatile private var dropped = false

        /** The owner is paused: it won't be reading, so don't hand the connection back to it. */
        @Volatile internal var ownerPaused = false
        /** Called (on the recording's thread) once the owner has the connection again. */
        @Volatile internal var onHandedBack: (() -> Unit)? = null
        /** Called as it is handed back, before the owner reads it again. */
        @Volatile internal var onReturned: (() -> Unit)? = null

        /** Still connected through the owner's connection. */
        internal val isOpen: Boolean get() = !done

        /** The owner can carry on from where it is. */
        internal val ownerCanContinue: Boolean get() = synchronized(monitor) { following && !lost }

        override fun read(): Int = ByteArray(1).let { one -> if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (done) throw IOException("The connection was given up")
            if (len == 0) return 0
            if (firstAt < first.size) {
                val n = minOf(len, first.size - firstAt)
                System.arraycopy(first, firstAt, b, off, n)
                firstAt += n
                if (firstAt == first.size) { first = NONE; firstAt = 0 }
                return n
            }
            if (dropped) { failed = true; throw IOException("The network route changed") }
            val n = try {
                network.read(b, off, len)
            } catch (failure: Exception) {
                failed = true
                throw failure
            }
            if (n < 0) failed = true
            if (n > 0) { received += n; copyForOwner(b, off, n) }
            return n
        }

        /** The recording is over: the owner carries on with the connection, if it's still there. */
        fun handBack() = finish(handBack = true)

        /** Closed without the recording being over (it failed, or connects for itself from here). */
        override fun close() = finish(handBack = false)

        /** Ends this connection at the next read (it may no longer be used: the VPN changed). */
        internal fun drop() { dropped = true }

        private fun finish(handBack: Boolean) {
            var back = false
            lock.withLock {
                if (done) return
                done = true
                back = handBack && !failed && !dropped && !ownerGone && !ownerPaused && ownerCanContinue
                if (back) { returned = true; onReturned?.invoke() } else runCatching { closeNetwork() }
            }
            synchronized(monitor) {
                if (back) handedBack = true else lost = true
                monitor.notifyAll()
            }
            if (back) onHandedBack?.invoke()
        }

        private fun copyForOwner(b: ByteArray, off: Int, n: Int) = synchronized(monitor) {
            if (following && !lost) {
                if (queued + n > limits.behind) {
                    lost = true
                    queue.clear()
                    queued = 0
                } else {
                    queue.addLast(b.copyOfRange(off, off + n))
                    queued += n
                }
                monitor.notifyAll()
            }
        }

        internal fun ownerLeft() = synchronized(monitor) {
            following = false
            queue.clear()
            queued = 0
            monitor.notifyAll()
        }

        internal fun readForOwner(b: ByteArray, off: Int, len: Int): Int = synchronized(monitor) {
            while (true) {
                if (!following) throw InterruptedIOException("Live reader closed")
                if (len == 0) return 0
                val head = queue.peekFirst()
                if (head != null) {
                    val n = minOf(len, head.size - headAt)
                    System.arraycopy(head, headAt, b, off, n)
                    headAt += n
                    queued -= n
                    if (headAt == head.size) { queue.removeFirst(); headAt = 0 }
                    return n
                }
                if (handedBack) return HANDED_BACK
                if (lost) throw RecordingHasConnection()
                try {
                    monitor.wait()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Live reader interrupted")
                }
            }
            @Suppress("UNREACHABLE_CODE") HANDED_BACK
        }
    }

    private companion object {
        const val HANDED_BACK = -2
        const val LEND_WAIT_NS = 3_000_000_000L
        val NONE = ByteArray(0)

        /** From the first whole TS packet (the bytes kept can begin in the middle of one). */
        fun fromPacketStart(bytes: ByteArray): ByteArray {
            val packet = 188
            for (i in 0 until minOf(packet, bytes.size - 2 * packet)) {
                if (bytes[i] == SYNC && bytes[i + packet] == SYNC && bytes[i + 2 * packet] == SYNC) {
                    return if (i == 0) bytes else bytes.copyOfRange(i, bytes.size)
                }
            }
            return bytes
        }
        const val SYNC: Byte = 0x47
    }
}

/** The last [limit] bytes that came in. Starts small: most channels are never recorded. */
private class RecentBytes(private val limit: Int) {
    private var data = ByteArray(minOf(limit, 256 * 1024))
    private var end = 0
    private var size = 0

    fun add(source: ByteArray, offset: Int, length: Int) {
        if (limit == 0) return
        val n = minOf(length, limit)
        var from = offset + length - n
        while (size + n > data.size && data.size < limit) {
            val kept = last(size)
            data = ByteArray(minOf(limit.toLong(), data.size * 2L).toInt())
            kept.copyInto(data)
            end = size
        }
        var left = n
        while (left > 0) {
            val part = minOf(left, data.size - end)
            source.copyInto(data, end, from, from + part)
            end = (end + part) % data.size
            from += part
            left -= part
        }
        size = minOf(size + n, data.size)
    }

    /** The last [count] bytes (or as many as there are); nothing is kept afterwards. */
    fun takeLast(count: Int): ByteArray = last(minOf(count, size)).also {
        data = ByteArray(minOf(limit, 256 * 1024))
        size = 0
        end = 0
    }

    private fun last(count: Int): ByteArray {
        val out = ByteArray(count)
        if (count == 0) return out
        val start = Math.floorMod(end - count, data.size)
        val part = minOf(count, data.size - start)
        data.copyInto(out, 0, start, start + part)
        if (part < count) data.copyInto(out, part, 0, count - part)
        return out
    }
}

/**
 * The direct player's connection for one media source, so it can be lent to a recording. Once it has
 * been, this source never opens another: Media3's loader reopens a stream that failed by itself.
 */
@UnstableApi
internal class ShareableLiveSource(private val limits: LiveConnection.Limits = LiveConnection.Limits.forThisDevice) {
    @Volatile private var open: LiveConnection? = null
    @Volatile private var lease: LiveConnection.Lease? = null

    fun lend(unplayed: Double): LiveConnection.Lease? = open?.lend(unplayed)?.also { lease = it }

    fun wrap(factory: HttpDataSource.Factory): HttpDataSource.Factory = object : HttpDataSource.Factory {
        override fun setDefaultRequestProperties(defaultRequestProperties: Map<String, String>): HttpDataSource.Factory {
            factory.setDefaultRequestProperties(defaultRequestProperties)
            return this
        }

        override fun createDataSource(): HttpDataSource = Source(factory.createDataSource())
    }

    private inner class Source(private val network: HttpDataSource) : HttpDataSource by network {
        private var connection: LiveConnection? = null

        override fun open(dataSpec: DataSpec): Long {
            if (lease?.returned == false) throw RecordingHasConnection()
            val length = network.open(dataSpec)
            connection = LiveConnection(object : LiveInput {
                override fun read(buffer: ByteArray, offset: Int, length: Int) = network.read(buffer, offset, length)
                override fun close() = network.close()
            }, limits).also { open = it }
            return length
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            connection?.read(buffer, offset, length) ?: network.read(buffer, offset, length)

        override fun close() {
            val mine = connection ?: return network.close()
            connection = null
            if (open === mine) open = null
            mine.close()
        }
    }
}
