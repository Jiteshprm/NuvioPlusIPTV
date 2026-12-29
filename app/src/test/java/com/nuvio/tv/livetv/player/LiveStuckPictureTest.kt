package com.nuvio.tv.livetv.player

import androidx.media3.common.Player
import com.nuvio.tv.livetv.player.StuckPicture.Next.*
import io.mockk.mockk
import org.junit.Assert.*
import org.junit.Test

/** A picture that's stuck: started clean once, not over and over. */
class LiveStuckPictureTest {
    @Test fun `once, then another copy, then left alone`() {
        val s = StuckPicture()
        assertEquals(RESTART, s.next("a", 0, sure = true)); assertEquals(BACKUP, s.next("a", 6_000, sure = true))
        assertEquals(LEAVE, s.next("a", 12_000, sure = true)); assertEquals(LEAVE, s.next("a", 18_000, sure = true))
        assertEquals("Another channel is new", RESTART, s.next("b", 19_000, sure = true))
        assertEquals("And so is this one a good while later", RESTART, s.next("b", 90_000, sure = true))
    }

    @Test fun `a channel that shows one still picture isn't left for another`() {
        val s = StuckPicture()
        assertEquals(RESTART, s.next("a", 0, sure = false)); assertEquals(LEAVE, s.next("a", 6_000, sure = false)); assertEquals(LEAVE, s.next("a", 12_000, sure = false))
    }

    @Test fun `once the picture moved, it starts over`() {
        val s = StuckPicture()
        s.next("a", 0, sure = true); s.moving(); assertEquals(RESTART, s.next("a", 9_000, sure = true))
    }

    @Test fun `the first picture is waited for only once the decoder has something`() {
        val w = FirstPictureWatch()
        assertFalse(w.stuck(0, 5_000, 1_000)); assertFalse("Nothing came in", w.stuck(0, 5_000, 60_000))
        assertFalse(w.stuck(8, 5_000, 61_000)); assertFalse(w.stuck(30, 5_000, 65_000)); assertTrue(w.stuck(30, 5_000, 66_000))
        assertFalse("Counted anew", w.stuck(30, 5_000, 67_000)); assertFalse(w.stuck(0, 5_000, 70_000)); assertFalse(w.stuck(9, 5_000, 80_000))
    }

    @Test fun `only the window of the player that got stuck is made anew`() {
        val one = mockk<Player>(); val other = mockk<Player>()
        LiveSurfaceReset.again(one)
        val r = LiveSurfaceReset.round.value
        assertTrue(r.of(one) > 0); assertEquals(0, r.of(other)); assertEquals(0, r.of(null))
        LiveSurfaceReset.again(one); assertEquals(r.of(one) + 1, LiveSurfaceReset.round.value.of(one))
    }

    @Test fun `a picture that moved and stands still for a while is frozen`() {
        val w = FrozenPictureWatch(); var t = 0L
        fun ask(shown: Int) = w.frozen(shown, t).also { t += 1_000 }
        assertFalse(ask(10)); assertFalse(ask(35)); repeat(5) { assertFalse("$it", ask(35)) }
        assertTrue(ask(35)); assertFalse("Said once", ask(35))
        // Paused, or loading: it starts over.
        ask(60); repeat(4) { ask(60) }; ask(-1); repeat(20) { assertFalse(ask(60)) }
    }

    @Test fun `a picture now and then, as some radio channels have, isn't frozen`() {
        val w = FrozenPictureWatch()
        repeat(60) { assertFalse(w.frozen(1 + it / 10, it * 1_000L)) }
    }

    @Test fun `when a clean start didn't last, another copy is next`() {
        val s = StuckPicture()
        assertEquals(RESTART, s.next("a", 0, sure = true)); s.moving()
        s.startedCleanBefore("a", 40_000); assertEquals(BACKUP, s.next("a", 40_000, sure = true)); assertEquals(LEAVE, s.next("a", 50_000, sure = true))
        // In the middle of the steps, it changes nothing.
        s.startedCleanBefore("a", 55_000); assertEquals(LEAVE, s.next("a", 55_000, sure = true))
    }
}
