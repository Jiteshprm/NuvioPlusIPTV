package com.nuvio.tv.livetv.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** One provider connection, watched and recorded: nothing missed, nothing twice, never a second one. */
@UnstableApi
class LiveConnectionTest {
    private val pool = Executors.newCachedThreadPool()

    /** A live stream: byte n of it is always [byteAt] (n), so a gap or a repeat shows. */
    private class Stream(var endAt: Long = Long.MAX_VALUE) : LiveInput {
        @Volatile var at = 0L
        @Volatile var failure: IOException? = null
        val closes = AtomicInteger()
        private val readers = AtomicInteger()
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            check(readers.incrementAndGet() == 1) { "Two threads read the provider at once" }
            try {
                check(closes.get() == 0) { "Read after close" }
                failure?.let { throw it }
                if (at >= endAt) return -1
                val n = minOf(length.toLong(), endAt - at, 1000L).toInt()
                for (i in 0 until n) buffer[offset + i] = byteAt(at + i)
                at += n
                return n
            } finally { readers.decrementAndGet() }
        }
        override fun close() { closes.incrementAndGet() }
    }

    private fun limits(recent: Int = 1 shl 20, behind: Int = 1 shl 20) = LiveConnection.Limits(recent, behind)
    private fun LiveConnection.take(n: Int): ByteArray = fill(n) { b, o, l -> read(b, o, l) }
    private fun LiveConnection.Lease.take(n: Int): ByteArray = fill(n) { b, o, l -> read(b, o, l) }
    private fun fill(n: Int, read: (ByteArray, Int, Int) -> Int): ByteArray {
        val out = ByteArray(n)
        var at = 0
        while (at < n) { val r = read(out, at, n - at); check(r > 0) { "Ended at $at of $n" }; at += r }
        return out
    }
    private fun expected(from: Long, n: Int) = ByteArray(n) { byteAt(from + it) }
    private fun <T> later(work: () -> T): Future<T> = pool.submit(Callable { work() })
    private fun <T> Future<T>.soon(): T = try { get(5, TimeUnit.SECONDS) } catch (e: ExecutionException) { throw e.cause!! }

    @After fun close() { pool.shutdownNow() }

    @Test fun `the player and the recording both get every byte once, through lending and handing back`() {
        val stream = Stream()
        val connection = LiveConnection(stream, limits())
        assertArrayEquals(expected(0, 5_000), connection.take(5_000))
        val lease = connection.lend(0.0)!!
        assertTrue(connection.lent)
        assertArrayEquals(expected(5_000, 7_000), lease.take(7_000))
        assertArrayEquals(expected(5_000, 6_500), connection.take(6_500))
        lease.handBack()
        assertFalse(connection.lent)
        assertArrayEquals("What it hadn't taken yet, then the network again", expected(11_500, 9_000), connection.take(9_000))
        assertEquals(0, stream.closes.get())
        connection.close()
        assertEquals(1, stream.closes.get())
    }

    @Test fun `under load on two threads neither side misses or repeats anything`() {
        val connection = LiveConnection(Stream(), limits(behind = 64 shl 20))
        val total = 20_000_000
        val player = later { connection.take(total) }
        var at = -1L
        val recorded = java.io.ByteArrayOutputStream()
        repeat(5) {
            Thread.sleep(3)
            val lease = connection.lend(0.0) ?: return@repeat
            val part = lease.take(200_000)
            lease.handBack()
            // Every recording is one continuous stretch of the stream.
            if (at < 0) at = 0
            val start = (0 until 251).single { s -> (0 until 400).all { part[it] == byteAt(s.toLong() + it) } }
            assertArrayEquals(expected(start.toLong(), part.size), part)
            recorded.write(part)
        }
        assertTrue(recorded.size() > 0)
        assertArrayEquals(expected(0, total), player.soon())
    }

    @Test fun `the recording begins with what hasn't been on screen yet`() {
        val connection = LiveConnection(Stream(), limits())
        connection.take(100_000)
        val lease = connection.lend(0.25)!!
        assertArrayEquals(expected(75_000, 30_000), lease.take(30_000))
        assertArrayEquals("The player's own copy starts where it was", expected(100_000, 5_000), connection.take(5_000))
    }

    @Test fun `only what's kept in memory can go before, from the start of a packet`() {
        val packets = ByteArray(188 * 400) { if (it % 188 == 0) 0x47 else (it % 13).toByte() }
        var at = 0
        val connection = LiveConnection(object : LiveInput {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val n = minOf(length, packets.size - at)
                packets.copyInto(buffer, offset, at, at + n); at += n
                return n
            }
            override fun close() = Unit
        }, limits(recent = 10_000))
        connection.take(188 * 300)
        val first = connection.lend(1.0)!!.take(188)
        assertEquals(0x47.toByte(), first[0])
        val start = 188 * 300 - 10_000 / 188 * 188
        assertArrayEquals(packets.copyOfRange(start, start + 188), first)
    }

    @Test fun `a player that stops reading never holds the recording up, and is told so without a retry`() {
        val connection = LiveConnection(Stream(), limits(behind = 10_000))
        connection.take(1_000)
        val lease = connection.lend(0.0)!!
        assertArrayEquals(expected(1_000, 500_000), later { lease.take(500_000) }.soon())
        assertFalse(lease.ownerCanContinue)
        // Media3 retries every other kind of error by opening the address again.
        val failure = assertThrows(RecordingHasConnection::class.java) { connection.take(1) }
        assertTrue(failure is FileNotFoundException)
    }

    @Test fun `the player leaving keeps the recording going and the recording closes the connection`() {
        val stream = Stream()
        val connection = LiveConnection(stream, limits())
        connection.take(1_000)
        val lease = connection.lend(0.0)!!
        val waiting = later { connection.read(ByteArray(10), 0, 10) }
        Thread.sleep(50)
        connection.leave()
        assertThrows(InterruptedIOException::class.java) { waiting.soon() }
        connection.close()
        assertEquals(0, stream.closes.get())
        assertArrayEquals(expected(1_000, 50_000), lease.take(50_000))
        lease.handBack()
        lease.close()
        assertEquals(1, stream.closes.get())
    }

    @Test fun `a provider that drops ends both, after the player has had its last copies`() {
        val stream = Stream(endAt = 3_000)
        val connection = LiveConnection(stream, limits())
        connection.take(1_000)
        val lease = connection.lend(0.0)!!
        var handedBack = false
        lease.onHandedBack = { handedBack = true }
        lease.take(2_000)
        assertEquals(-1, lease.read(ByteArray(10), 0, 10))
        lease.handBack()
        assertFalse("There's nothing left to hand back", handedBack)
        assertArrayEquals(expected(1_000, 2_000), connection.take(2_000))
        assertThrows(RecordingHasConnection::class.java) { connection.take(1) }
        assertEquals(1, stream.closes.get())
        connection.close()
        assertEquals(1, stream.closes.get())
    }

    @Test fun `closing without the recording being over doesn't give the connection back`() {
        // A full drive, say: the recording goes on to connect for itself.
        val stream = Stream()
        val connection = LiveConnection(stream, limits())
        connection.take(10)
        connection.lend(0.0)!!.close()
        assertEquals(1, stream.closes.get())
        assertThrows(RecordingHasConnection::class.java) { connection.take(1) }
    }

    @Test fun `a paused player isn't handed the connection`() {
        val stream = Stream()
        val connection = LiveConnection(stream, limits())
        connection.take(10)
        val lease = connection.lend(0.0)!!
        lease.ownerPaused = true
        lease.handBack()
        assertEquals(1, stream.closes.get())
        assertFalse(lease.ownerCanContinue)
    }

    @Test fun `it can't be lent twice, or once closed or failed`() {
        val stream = Stream()
        val connection = LiveConnection(stream, limits())
        connection.take(10)
        assertNull("Turned down", connection.lend(0.0) { false })
        val lease = connection.lend(0.0)!!
        assertNull(connection.lend(0.0))
        lease.handBack()
        connection.take(10)
        val second = connection.lend(0.0)!!
        second.handBack()
        connection.take(10)
        stream.failure = IOException("gone")
        assertThrows(IOException::class.java) { connection.take(1) }
        assertNull(connection.lend(0.0))
        connection.close()
        assertNull(connection.lend(0.0))
    }

    @Test fun `a provider that has gone quiet isn't waited for`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val connection = LiveConnection(object : LiveInput {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int { release.await(20, TimeUnit.SECONDS); return -1 }
            override fun close() = Unit
        }, limits())
        val player = later { connection.read(ByteArray(10), 0, 10) }
        Thread.sleep(50)
        assertNull(later { connection.lend(0.0) }.soon())
        release.countDown()
        assertEquals(-1, player.soon())
    }

    @Test fun `a network change ends it at the next read`() {
        val connection = LiveConnection(Stream(), limits())
        connection.take(10)
        val lease = connection.lend(0.0)!!
        lease.drop()
        assertThrows(IOException::class.java) { lease.read(ByteArray(10), 0, 10) }
        lease.close()
        assertThrows(RecordingHasConnection::class.java) { connection.take(1) }
    }

    // --- The player's side ------------------------------------------------------------------

    @Test fun `once lent, the player's loader can't open a second connection by itself`() {
        val http = mockk<HttpDataSource>(relaxed = true)
        every { http.open(any()) } returns -1L
        every { http.read(any(), any(), any()) } answers { thirdArg() }
        val shareable = ShareableLiveSource(limits())
        val source = shareable.wrap(mockk { every { createDataSource() } returns http }).createDataSource()
        val spec = mockk<DataSpec>()
        assertNull("Nothing open yet", shareable.lend(0.0))
        source.open(spec)
        source.read(ByteArray(100), 0, 100)
        val lease = shareable.lend(0.0)!!
        lease.close()
        assertThrows(RecordingHasConnection::class.java) { source.read(ByteArray(1), 0, 1) }
        source.close()
        assertThrows(RecordingHasConnection::class.java) { source.open(spec) }
        verify(exactly = 1) { http.open(any()); http.close() }
    }

    @Test fun `a source that was never lent opens, closes and retries as before`() {
        val http = mockk<HttpDataSource>(relaxed = true)
        every { http.open(any()) } throws IOException("refused") andThen 7L
        val shareable = ShareableLiveSource(limits())
        val source = shareable.wrap(mockk { every { createDataSource() } returns http }).createDataSource()
        assertThrows(IOException::class.java) { source.open(mockk()) }
        source.close()
        assertEquals(7L, source.open(mockk()))
        source.close()
        verify(exactly = 2) { http.open(any()); http.close() }
        assertNull(shareable.lend(0.0))
    }

    @Test fun `handed back, the player's source may open again`() {
        val http = mockk<HttpDataSource>(relaxed = true)
        every { http.read(any(), any(), any()) } answers { thirdArg() }
        val shareable = ShareableLiveSource(limits())
        val source = shareable.wrap(mockk { every { createDataSource() } returns http }).createDataSource()
        source.open(mockk())
        source.read(ByteArray(100), 0, 100)
        shareable.lend(0.0)!!.handBack()
        source.read(ByteArray(100), 0, 100)
        source.close()
        source.open(mockk())
        verify(exactly = 2) { http.open(any()) }
    }

    private companion object {
        // 251 is prime and doesn't divide any buffer size here.
        fun byteAt(n: Long): Byte = (n % 251).toByte()
    }
}
