package com.nuvio.tv.livetv.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import com.nuvio.tv.livetv.data.ProviderConnections
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.model.PlaylistSource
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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

/** Record while watching on the player's own connection, as the player's controller sees it. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SharedRecordingControllerTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var controller: LiveTvPlaybackController
    private lateinit var playlist: File
    private lateinit var connection: LiveConnection
    private val player = mockk<ExoPlayer>(relaxed = true)
    private val timeshift = mockk<LiveTvTimeshift>(relaxed = true)
    private val channel = LiveChannel("one", "provider", "Provider", "One", null, null, null,
        "g", "Group", 1, "https://example.invalid/one.ts")
    private var playing = true
    private var recording = true
    private var closed = 0

    private fun field(name: String) = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private val listener get() = field("listener").get(controller) as Player.Listener
    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    @Before fun setup() {
        ProviderConnections.resetForTests()
        mockkStatic(VpnPlaybackProtection::class)
        every { VpnPlaybackProtection.observeSettings(any()) } returns AutoCloseable { }
        // The app's own texts aren't in this runner's resources.
        val context = spyk<Context>(RuntimeEnvironment.getApplication())
        every { context.getString(any()) } returns "text"
        every { context.getString(any(), *anyVararg()) } returns "text"
        controller = LiveTvPlaybackController(context, mockk(relaxed = true))
        every { timeshift.session } returns null
        every { timeshift.pendingLiveRelease() } returns null
        field("_player").set(controller, player)
        field("timeshift").set(controller, timeshift)
        field("currentChannel").set(controller, channel)
        field("currentUrl").set(controller, channel.url)
        every { player.playWhenReady } answers { playing }
        every { player.playWhenReady = any() } answers { playing = firstArg() }
        every { player.pause() } answers { playing = false }
        every { player.play() } answers { playing = true }
        every { player.isPlaying } answers { playing }
        every { player.playbackState } returns Player.STATE_READY
        every { player.playerError } returns null
        every { player.bufferedPosition } returns 20_000L
        every { player.totalBufferedDuration } returns 4_000L
        connection = LiveConnection(object : LiveInput {
            override fun read(buffer: ByteArray, offset: Int, length: Int) = length
            override fun close() { closed++ }
        }, LiveConnection.Limits(1 shl 20, 1 shl 20))
        connection.read(ByteArray(1_000), 0, 1_000)
        val source = ShareableLiveSource()
        ShareableLiveSource::class.java.getDeclaredField("open").apply { isAccessible = true }.set(source, connection)
        field("shareableSource").set(controller, source)
        playlist = File(temporary.newFolder("rec"), "index.m3u8")
    }

    @After fun close() {
        (field("scope").get(controller) as CoroutineScope).cancel()
        unmockkStatic(VpnPlaybackProtection::class)
        ProviderConnections.resetForTests()
    }

    private fun share(on: Boolean = true): LiveConnection.Lease? {
        controller.shareConnectionForRecording = on
        var lease: LiveConnection.Lease? = null
        var done = false
        CoroutineScope(Dispatchers.Main).launch { lease = controller.shareForRecording(channel, playlist) { recording }; done = true }
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!done && System.nanoTime() < until) { idle(); Thread.sleep(2) }
        assertTrue(done)
        return lease
    }

    private fun saved(seconds: Int, modified: Long = System.currentTimeMillis()) {
        playlist.writeText("#EXTM3U\n" + (0 until seconds / 6).joinToString("") { "#EXTINF:6.0,\nseg$it.ts\n" })
        playlist.setLastModified(modified)
    }

    private fun pickedUpFromRecording() {
        assertEquals(playlist, controller.recordingPlayback.value)
        verify { player.stop() }
        saved(60)
        idle(1_000)
        verify { player.setMediaSource(any<MediaSource>()) }
    }

    @Test fun `off by default, and off it never touches the connection`() {
        assertFalse(LiveTvSettings().recordShareConnection)
        assertFalse(controller.shareConnectionForRecording)
        assertNull(share(on = false))
        assertFalse(connection.lent)
        assertFalse(controller.watchingThroughRecording)
    }

    @Test fun `recording starts and stops without the player being touched`() {
        val lease = share()!!
        assertTrue(connection.lent)
        assertTrue(controller.watchingThroughRecording)
        assertNull("Still the live picture, not the recording", controller.recordingPlayback.value)
        lease.read(ByteArray(100), 0, 100)
        lease.handBack()
        idle()
        assertFalse(controller.watchingThroughRecording)
        assertEquals(0, closed)
        verify(exactly = 0) {
            player.stop(); player.prepare(); player.pause()
            player.setMediaSource(any<MediaSource>()); player.setMediaSource(any<MediaSource>(), any<Long>())
        }
    }

    @Test fun `it counts as one connection, the recording's, until it's handed back`() {
        ProviderConnections.configure(listOf(PlaylistSource("provider", "Provider", "https://example.invalid/l.m3u", maxConnections = 1)), emptyMap())
        ProviderConnections.enforce = true
        ProviderConnections.hold(ProviderConnections.PLAYER, "provider") { "Watching" }
        val lease = share()!!
        assertNull("The recording gets the slot", ProviderConnections.tryHold(ProviderConnections.recordingToken("r"), "provider") { "Recording" })
        assertEquals(1, ProviderConnections.inUse("provider"))
        controller.play(channel.copy(key = "two", url = "https://example.invalid/two.ts"))
        assertEquals("Another channel would need a second one", channel, controller.playingChannel)
        verify(exactly = 0) { player.stop() }
        ProviderConnections.release(ProviderConnections.recordingToken("r"))
        lease.handBack()
        idle()
        assertNotNull("The player counts again", ProviderConnections.check(ProviderConnections.recordingToken("r2"), "provider"))
    }

    @Test fun `an error, an end or a restart moves to the recording instead of connecting again`() {
        share()!!
        listener.onPlayerError(PlaybackException("gone", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertNull(controller.state.value.error)
        pickedUpFromRecording()
    }

    @Test fun `the stream ending moves to the recording`() {
        share()!!
        listener.onPlaybackStateChanged(Player.STATE_ENDED)
        pickedUpFromRecording()
    }

    @Test fun `reload moves to the recording`() {
        share()!!
        controller.retry()
        idle()
        pickedUpFromRecording()
    }

    @Test fun `it still moves to the recording after the recording had to connect for itself`() {
        share()!!.close()
        listener.onPlayerError(PlaybackException("gone", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        pickedUpFromRecording()
    }

    @Test fun `once the recording is over an error reconnects as before`() {
        share()!!.close()
        recording = false
        listener.onPlayerError(PlaybackException("gone", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertNull(controller.recordingPlayback.value)
        assertEquals(1, controller.state.value.reconnectAttempt)
    }

    @Test fun `a short pause carries on where it was`() {
        val lease = share()!!
        controller.togglePause()
        assertFalse(playing)
        lease.read(ByteArray(1_000), 0, 1_000)
        controller.togglePause()
        assertTrue(playing)
        assertFalse(lease.ownerPaused)
        assertNull(controller.recordingPlayback.value)
        verify(exactly = 0) { player.stop() }
    }

    @Test fun `a long pause carries on from the paused spot in the recording`() {
        val lease = share()!!
        controller.setPaused(true)
        val pausedAt = System.currentTimeMillis()
        val buffer = ByteArray(200_000)
        repeat(10) { lease.read(buffer, 0, buffer.size) }
        assertFalse(lease.ownerCanContinue)
        // Ten minutes are saved, the last of it a minute after the pause.
        saved(600, modified = pausedAt + 60_000)
        controller.setPaused(false)
        idle(500)
        // 600 s, less the minute since, the 4 s that were downloaded but not seen, and 3 s to be sure.
        verify { player.setMediaSource(any<MediaSource>(), range(531_000L, 535_000L)) }
        assertEquals(playlist, controller.recordingPlayback.value)
        assertTrue(playing)
    }

    @Test fun `an error while paused waits for play`() {
        val lease = share()!!
        controller.setPaused(true)
        lease.close()
        listener.onPlayerError(PlaybackException("gone", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertNull(controller.recordingPlayback.value)
        verify(exactly = 0) { player.stop() }
        saved(60)
        controller.setPaused(false)
        assertEquals(playlist, controller.recordingPlayback.value)
    }

    @Test fun `a pause from the TV's own controls also keeps the connection from coming back`() {
        val lease = share()!!
        listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
        assertTrue(lease.ownerPaused)
        listener.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
        assertFalse(lease.ownerPaused)
    }

    @Test fun `leaving Live TV and coming back watches from the recording`() {
        share()!!
        controller.stop()
        assertFalse(controller.watchingThroughRecording)
        controller.play(channel)
        idle()
        assertEquals(playlist, controller.recordingPlayback.value)
    }

    @Test fun `what can't be shared is left to the hand-over`() {
        field("activeAddonChannel").set(controller, channel)
        assertNull(share())
        field("activeAddonChannel").set(controller, null)
        every { player.playbackState } returns Player.STATE_IDLE
        assertNull(share())
        every { player.playbackState } returns Player.STATE_READY
        playing = false
        assertNull(share())
        playing = true
        // A pause buffer that isn't a shared TS one.
        every { timeshift.session } returns LiveTvTimeshift.Session(LiveTvTimeshift.Kind.HLS, 1L, Uri.EMPTY, temporary.root)
        assertNull(share())
        assertFalse(connection.lent)
    }

    private fun io.mockk.MockKMatcherScope.range(from: Long, to: Long): Long = match { it in from..to }
}
