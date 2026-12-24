package com.nuvio.tv.livetv.player

import android.content.Context
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import com.nuvio.tv.livetv.data.ProviderConnections
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.PlaylistSource
import com.nuvio.tv.livetv.stalker.StalkerGateway
import com.nuvio.vpn.android.VpnPlaybackProtection
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Going back to a channel that's being recorded: from its recording, without another provider connection. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RecordingChannelReturnTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var controller: LiveTvPlaybackController
    private val player = mockk<ExoPlayer>(relaxed = true)
    private val timeshift = mockk<LiveTvTimeshift>(relaxed = true)
    private val stalker = mockk<StalkerGateway>(relaxed = true)
    private var playing = true
    private var state = Player.STATE_READY
    private val running = HashMap<String, LiveTvPlaybackController.RunningRecording>()

    private fun channel(key: String, provider: String, url: String = "https://$provider.invalid/$key.ts") =
        LiveChannel(key, provider, provider, key, null, null, null, "g", "Group", 1, url)
    private val a1 = channel("a1", "A")
    private val a2 = channel("a2", "A")
    private val b1 = channel("b1", "B")

    private fun field(name: String) = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private val listener get() = field("listener").get(controller) as Player.Listener
    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    @Before fun setup() {
        ProviderConnections.resetForTests()
        mockkStatic(VpnPlaybackProtection::class)
        every { VpnPlaybackProtection.observeSettings(any()) } returns AutoCloseable { }
        val context = spyk<Context>(RuntimeEnvironment.getApplication())
        every { context.getString(any()) } returns "text"
        every { context.getString(any(), *anyVararg()) } returns "text"
        controller = LiveTvPlaybackController(context, stalker)
        every { timeshift.session } returns null
        every { timeshift.pendingLiveRelease() } returns null
        field("_player").set(controller, player)
        field("timeshift").set(controller, timeshift)
        every { player.playWhenReady } answers { playing }
        every { player.playWhenReady = any() } answers { playing = firstArg() }
        every { player.isPlaying } answers { playing }
        every { player.playbackState } answers { state }
        every { player.playerError } returns null
        controller.runningRecording = { running[it] }
        ProviderConnections.configure(listOf("A", "B").map { PlaylistSource(it, it, "https://$it.invalid/l.m3u", maxConnections = 1) }, emptyMap())
        ProviderConnections.enforce = true
    }

    @After fun close() {
        (field("scope").get(controller) as CoroutineScope).cancel()
        unmockkStatic(VpnPlaybackProtection::class)
        ProviderConnections.resetForTests()
    }

    /** [ch] is being recorded, on its provider's connection. */
    private fun record(ch: LiveChannel, saving: Boolean = true): File {
        val playlist = File(temporary.newFolder(ch.key), "index.m3u8")
        if (saving) playlist.writeText("#EXTM3U\n" + (0 until 10).joinToString("") { "#EXTINF:6.0,\nseg$it.ts\n" })
        running[ch.key] = LiveTvPlaybackController.RunningRecording(playlist, saving) { ch.key in running }
        assertNull(ProviderConnections.tryHold(ProviderConnections.recordingToken(ch.key), ch.sourceId) { "Recording" })
        return playlist
    }

    private fun stopRecording(ch: LiveChannel) {
        running.remove(ch.key)
        ProviderConnections.release(ProviderConnections.recordingToken(ch.key))
    }

    /** Playing [ch] itself can't be set up in this runner; what matters is that it was tried. */
    private fun playItself(ch: LiveChannel) { runCatching { controller.play(ch) } }

    @Test fun `two one-connection providers, both recording - each channel can be opened again`() {
        val first = record(a1)
        val second = record(b1)
        for ((ch, playlist) in listOf(b1 to second, a1 to first, b1 to second, a1 to first)) {
            controller.play(ch)
            assertEquals(ch.key, controller.playingChannel?.key)
            assertEquals(playlist, controller.recordingPlayback.value)
            assertTrue(controller.watchingThroughRecording)
            idle(1_000)
        }
        verify(atLeast = 4) { player.setMediaSource(any<MediaSource>()) }
        assertEquals("Only the recording is connected", 1, ProviderConnections.inUse("A"))
        assertEquals(1, ProviderConnections.inUse("B"))
    }

    @Test fun `another channel of a recording provider is still refused, and what's on carries on`() {
        val first = record(a1)
        record(b1)
        controller.play(a1)
        idle(1_000)
        controller.play(a2)
        assertEquals("a1", controller.playingChannel?.key)
        assertEquals(first, controller.recordingPlayback.value)
    }

    @Test fun `choosing the channel you're watching from its recording changes nothing`() {
        record(a1)
        controller.play(a1)
        idle(1_000)
        controller.play(a1)
        idle(1_000)
        verify(exactly = 1) { player.setMediaSource(any<MediaSource>()) }
    }

    @Test fun `with both options off it opens the channel itself, as before`() {
        ProviderConnections.enforce = false
        record(a1)
        playItself(a1)
        assertNull(controller.recordingPlayback.value)
    }

    @Test fun `with only the shared connection option on, it also comes from the recording`() {
        ProviderConnections.enforce = false
        controller.shareConnectionForRecording = true
        val first = record(a1)
        controller.play(a1)
        assertEquals(first, controller.recordingPlayback.value)
    }

    @Test fun `a recording with nothing saved yet is only waited for when there's no free connection`() {
        val first = record(a1, saving = false)
        controller.play(a1)
        assertEquals(first, controller.recordingPlayback.value)
        controller.stop()
        ProviderConnections.enforce = false
        controller.shareConnectionForRecording = true
        playItself(a1)
        assertNull(controller.recordingPlayback.value)
    }

    @Test fun `an add-on channel's link isn't asked for again`() {
        val ref = channel("x", "A", url = "addon-ref:one/tv/x")
        val playlist = record(ref)
        controller.play(ref)
        idle(1_000)
        assertEquals(playlist, controller.recordingPlayback.value)
        assertNull(controller.state.value.error)
    }

    @Test fun `when the recording finishes it goes on with the channel itself`() {
        record(a1)
        controller.play(a1)
        idle(1_000)
        // Its connection is let go before the end mark reaches the player; the list can still have it.
        ProviderConnections.release(ProviderConnections.recordingToken("a1"))
        runCatching { listener.onPlaybackStateChanged(Player.STATE_ENDED) }
        assertNull(controller.recordingPlayback.value)
        assertEquals("a1", controller.playingChannel?.key)
        stopRecording(a1)
        assertEquals("The player counts for it again", 1, ProviderConnections.inUse("A"))
    }

    @Test fun `a recording that won't play is tried again a few times, then says so`() {
        val first = record(a1)
        controller.play(a1)
        idle(1_000)
        fun fail() = listener.onPlayerError(PlaybackException("bad", null, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED))
        repeat(3) { n ->
            fail()
            assertNull(controller.recordingPlayback.value)
            assertNull(controller.state.value.error)
            state = Player.STATE_IDLE
            idle((n + 1) * 1_000L)
            state = Player.STATE_READY
            assertEquals("try ${n + 1}", first, controller.recordingPlayback.value)
            idle(1_000)
        }
        fail()
        idle(10_000)
        assertNull(controller.recordingPlayback.value)
        assertNotNull(controller.state.value.error)
    }

    @Test fun `catch-up on the recording channel is not taken for live`() {
        record(a1)
        controller.play(a1, overrideUrl = "https://a.invalid/archive.ts", catchupTitle = "Earlier")
        assertNull(controller.recordingPlayback.value)
    }
}
