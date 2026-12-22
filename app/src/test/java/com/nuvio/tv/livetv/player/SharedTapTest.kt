package com.nuvio.tv.livetv.player

import com.nuvio.tv.livetv.player.LiveTvTimeshift.SharedTap
import com.nuvio.tv.livetv.player.LiveTvTimeshift.SharedTap.Chunk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The queue between the buffer's provider thread and a recording sharing its connection
 * ("Use same connection for playing and recording").
 */
class SharedTapTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun SharedTap.next(): Chunk? = take(1_000)

    @Test fun `bytes arrive in order and are copies the provider thread can reuse`() {
        val tap = SharedTap()
        val buffer = bytes(1, 2, 3, 4)
        tap.offer(buffer, 3)
        buffer.fill(9) // the provider reads the next chunk into the same buffer
        tap.offer(bytes(5, 6), 2)
        assertArrayEquals(bytes(1, 2, 3), (tap.next() as Chunk.Bytes).data)
        assertArrayEquals(bytes(5, 6), (tap.next() as Chunk.Bytes).data)
        assertNull("Nothing more queued", tap.take(10))
    }

    @Test fun `a dropped connection marks a gap and the end of the buffer ends the feed`() {
        val tap = SharedTap()
        tap.offer(bytes(1), 1)
        tap.gap()
        tap.offer(bytes(2), 1)
        tap.end()
        assertTrue(tap.next() is Chunk.Bytes)
        assertSame(Chunk.Gap, tap.next())
        assertTrue(tap.next() is Chunk.Bytes)
        assertSame(Chunk.End, tap.next())
        assertTrue(tap.ended)
    }

    @Test fun `nothing is queued after the end or after the recording closes it`() {
        val ended = SharedTap()
        ended.end()
        ended.end() // only one End
        ended.offer(bytes(1), 1)
        ended.gap()
        assertSame(Chunk.End, ended.next())
        assertNull(ended.take(10))

        val closed = SharedTap()
        closed.offer(bytes(1), 1)
        closed.close()
        assertTrue(closed.closed)
        assertNull("Closing drops what was queued", closed.take(10))
        closed.offer(bytes(2), 1)
        closed.gap()
        assertNull(closed.take(10))
    }

    @Test fun `empty reads are ignored`() {
        val tap = SharedTap()
        tap.offer(bytes(1), 0)
        tap.offer(bytes(1), -1)
        assertNull(tap.take(10))
    }

    @Test fun `a drive that can't keep up loses bytes behind one gap, then the feed carries on`() {
        val tap = SharedTap(maxQueuedBytes = 10)
        tap.offer(ByteArray(6), 6)                // queued: 6
        tap.offer(ByteArray(6), 6)                // would be 12 > 10: dropped, one gap
        tap.offer(ByteArray(1), 1)                // still more than half full: dropped, no second gap
        assertEquals(6, (tap.next() as Chunk.Bytes).data.size)
        assertSame(Chunk.Gap, tap.next())
        assertNull(tap.take(10))
        // Drained: accepted again.
        tap.offer(bytes(7, 8), 2)
        assertArrayEquals(bytes(7, 8), (tap.next() as Chunk.Bytes).data)
    }

    @Test fun `a fresh tap is open and not ended`() {
        val tap = SharedTap()
        assertFalse(tap.closed)
        assertFalse(tap.ended)
    }
}
