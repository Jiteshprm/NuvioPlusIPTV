package com.nuvio.tv.livetv.player

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.Player
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.vpn.android.VpnPlaybackProtection
import io.mockk.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** A channel that comes in without a picture ever coming out: one clean start, then another copy. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class StuckPictureControllerTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var controller: LiveTvPlaybackController
    private lateinit var player: ExoPlayer
    private var state = Player.STATE_BUFFERING
    private var sound = false
    private var counters: DecoderCounters? = DecoderCounters()
    private val failures = ArrayList<String>()
    private val channel = LiveChannel("c", "s", "S", "Benfica", null, null, null, "g", "G", 1, "http://tv.test/live/u/p/1.ts")

    @Before fun set() {
        mockkStatic(VpnPlaybackProtection::class); every { VpnPlaybackProtection.observeSettings(any()) } returns AutoCloseable { }
        val context = mockk<Context>(relaxed = true) {
            every { cacheDir } returns temporary.root; every { applicationContext } returns this
            every { getSharedPreferences(any(), any()) } returns mockk<SharedPreferences>(relaxed = true)
        }
        controller = LiveTvPlaybackController(context, mockk(relaxed = true))
        controller.onLiveFailure = { key, _ -> failures += key; false }
        player = mockk(relaxed = true) {
            every { playbackState } answers { state }; every { isPlaying } answers { sound && state == Player.STATE_READY }; every { playWhenReady } returns true; every { currentPosition } answers { if (sound) android.os.SystemClock.elapsedRealtime() else 0L }; every { videoFormat } returns null
            every { videoDecoderCounters } answers { counters }
            every { stop() } answers { state = Player.STATE_IDLE }; every { prepare() } answers { state = Player.STATE_BUFFERING }
        }
        controller.javaClass.getDeclaredField("_player").apply { isAccessible = true }.set(controller, player)
    }

    @After fun close() {
        listOf(controller, get("timeshift"), get("replayCache")).forEach { o -> (o.javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(o) as CoroutineScope).cancel() }
        unmockkStatic(VpnPlaybackProtection::class)
    }

    private fun get(name: String): Any = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(controller)!!
    private fun TestScope.seconds(n: Int) = repeat(n) { ShadowSystemClock.advanceBy(Duration.ofSeconds(1)); advanceTimeBy(1_000); runCurrent() }
    private fun playing(test: suspend TestScope.() -> Unit) = runTest {
        try { controller.play(channel); state = Player.STATE_BUFFERING; clearMocks(player, answers = false, recordedCalls = true); test() } finally { controller.releaseNow() }
    }

    @Test fun `it's started clean once, and then another copy is asked for`() = playing {
        counters!!.queuedInputBufferCount = 20
        val window = LiveSurfaceReset.round.value.of(player)
        seconds(4); verify(exactly = 0) { player.stop() }
        seconds(4); verify(exactly = 1) { player.stop() }; verify(exactly = 1) { player.prepare() }
        assertTrue("The window is made anew too", LiveSurfaceReset.round.value.of(player) > window)
        assertTrue(failures.isEmpty()); seconds(6); assertEquals(listOf("c"), failures)
    }

    @Test fun `a channel that shows something, or that nothing comes in from, is left alone`() = playing {
        counters!!.apply { queuedInputBufferCount = 20; renderedOutputBufferCount = 1 }
        seconds(12); verify(exactly = 0) { player.stop() }
        counters = null
        seconds(2); verify(exactly = 0) { player.stop() }
    }

    @Test fun `stopped while it's being started again, it stays stopped`() = playing {
        counters!!.queuedInputBufferCount = 20
        while (LiveSurfaceReset.round.value.of(player) == 0 && state != Player.STATE_IDLE) seconds(1)
        controller.stop(); clearMocks(player, answers = false, recordedCalls = true)
        seconds(3); verify(exactly = 0) { player.prepare() }
    }

    @Test fun `a picture that freezes while the sound goes on is started clean, and the next time another copy is asked for`() = playing {
        fun shows(n: Int) = repeat(n) { counters!!.renderedOutputBufferCount += 25; seconds(1) }
        state = Player.STATE_READY; sound = true
        shows(5); seconds(4); verify(exactly = 0) { player.stop() }
        seconds(4); verify(exactly = 1) { player.stop() }; verify(exactly = 1) { player.prepare() }
        // It plays for two minutes, and freezes again.
        state = Player.STATE_READY; shows(120); assertTrue(failures.isEmpty())
        seconds(8); assertEquals(listOf("c"), failures); verify(exactly = 1) { player.prepare() }
    }

    private fun moved(radio: Boolean) = playing {
        every { player.currentTracks } returns mockk { every { isTypeSelected(any()) } returns true; every { containsType(any()) } returns !radio; every { isTypeSupported(any()) } returns !radio; every { groups } returns com.google.common.collect.ImmutableList.of() }
        counters = null; state = Player.STATE_READY; sound = true
        controller.onSurfaceAttached(); seconds(5)
        verify(exactly = if (radio) 0 else 1) { player.stop() }
    }

    @Test fun `on another screen, a radio channel plays on`() = moved(radio = true)
    @Test fun `on another screen, a channel whose picture doesn't come is started clean`() = moved(radio = false)

    @Test fun `paused, its picture may stand still`() = playing {
        state = Player.STATE_READY; sound = true
        repeat(5) { counters!!.renderedOutputBufferCount += 25; seconds(1) }
        sound = false; seconds(9); verify(exactly = 0) { player.stop() }
    }
}
