package com.nuvio.tv.livetv.multiview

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
import com.nuvio.tv.livetv.player.LiveTvPlaybackController
import com.nuvio.vpn.android.VpnPlaybackProtection
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.util.concurrent.TimeUnit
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

/** A Multiview pane on a channel that's being recorded plays from the recording when no connection is free. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class MultiviewRecordingPaneTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var session: MultiviewPlaybackSession
    private val live = mockk<LiveTvPlaybackController>(relaxed = true)
    private val players = ArrayList<ExoPlayer>()
    private val listeners = HashMap<ExoPlayer, Player.Listener>()
    private val fromRecording = mockk<MediaSource>(relaxed = true)
    private val running = HashMap<String, LiveTvPlaybackController.RunningRecording>()
    private val a1 = channel("a1", "A")
    private val a2 = channel("a2", "A")
    private val b1 = channel("b1", "B")

    private fun channel(key: String, provider: String) =
        LiveChannel(key, provider, provider, key, null, null, null, "g", "Group", 1, "https://$provider.invalid/$key.ts")

    /** The checks for saved pieces run on another thread, so let that catch up too. */
    private fun idle(ms: Long = 2_000) {
        val until = ms / 250
        repeat(until.toInt().coerceAtLeast(1)) { shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS); Thread.sleep(8) }
    }

    @Before fun setup() {
        ProviderConnections.resetForTests()
        mockkStatic(VpnPlaybackProtection::class)
        every { VpnPlaybackProtection.observeSettings(any()) } returns AutoCloseable { }
        every { VpnPlaybackProtection.observeConnectionRecovered(any()) } returns AutoCloseable { }
        val context = spyk<Context>(RuntimeEnvironment.getApplication())
        every { context.applicationContext } returns context
        every { context.getString(any()) } returns "text"
        every { context.getString(any(), *anyVararg()) } returns "no free connection"
        every { live.runningRecording } returns { running[it] }
        every { live.shareConnectionForRecording } returns false
        every { live.paneRecordingSource(any(), any()) } returns fromRecording
        every { live.buildPanePlayer(any(), any()) } answers {
            mockk<ExoPlayer>(relaxed = true).also { p ->
                every { p.addListener(any()) } answers { listeners.putIfAbsent(p, firstArg()) }
                players += p
            }
        }
        ProviderConnections.configure(listOf("A", "B").map { PlaylistSource(it, it, "https://$it.invalid/l.m3u", maxConnections = 1) }, emptyMap())
        ProviderConnections.enforce = true
        session = MultiviewPlaybackSession(context, live)
        session.onForeground()
    }

    @After fun close() {
        session.release()
        unmockkStatic(VpnPlaybackProtection::class)
        ProviderConnections.resetForTests()
    }

    private fun record(ch: LiveChannel): File {
        val playlist = File(temporary.newFolder(ch.key), "index.m3u8")
        playlist.writeText("#EXTM3U\n" + (0 until 10).joinToString("") { "#EXTINF:6.0,\nseg$it.ts\n" })
        running[ch.key] = LiveTvPlaybackController.RunningRecording(playlist, true) { ch.key in running }
        assertNull(ProviderConnections.tryHold(ProviderConnections.recordingToken(ch.key), ch.sourceId) { "Recording" })
        return playlist
    }

    private fun pane(id: Int) = session.state.value.panes[id]
    private fun player(id: Int) = pane(id).player as ExoPlayer

    @Test fun `two channels being recorded play side by side from their recordings`() {
        val first = record(a1)
        val second = record(b1)
        session.assignChannel(0, a1)
        session.assignChannel(1, b1)
        idle()
        verify { live.paneRecordingSource(first, "a1") }
        verify { live.paneRecordingSource(second, "b1") }
        for (id in 0..1) {
            assertNull(pane(id).error)
            verify { player(id).setMediaSource(fromRecording); player(id).prepare() }
        }
        assertEquals("Only the recording is connected", 1, ProviderConnections.inUse("A"))
        assertEquals(1, ProviderConnections.inUse("B"))
    }

    @Test fun `another channel of that provider is still refused`() {
        record(a1)
        session.assignChannel(0, a2)
        idle()
        assertEquals("no free connection", pane(0).error)
        verify(exactly = 0) { live.paneRecordingSource(any(), any()) }
    }

    @Test fun `with the limit off it opens the channel itself, as before`() {
        record(a1)
        ProviderConnections.enforce = false
        session.assignChannel(0, a1)
        idle()
        verify(exactly = 0) { live.paneRecordingSource(any(), any()) }
    }

    @Test fun `when the recording finishes the pane goes on with the channel itself`() {
        record(a1)
        session.assignChannel(0, a1)
        idle()
        val player = player(0)
        // Its connection is let go first; the list can still have it for a moment.
        ProviderConnections.release(ProviderConnections.recordingToken("a1"))
        listeners.getValue(player).onPlaybackStateChanged(Player.STATE_ENDED)
        idle()
        verify(exactly = 1) { live.paneRecordingSource(any(), any()) }
        assertEquals("The pane has the connection now", 1, ProviderConnections.inUse("A"))
    }

    @Test fun `an error opens the recording again, not a second connection`() {
        record(a1)
        session.assignChannel(0, a1)
        idle()
        listeners.getValue(player(0)).onPlayerError(PlaybackException("gone", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        idle(4_000)
        verify(exactly = 2) { live.paneRecordingSource(any(), "a1") }
        assertEquals(1, ProviderConnections.inUse("A"))
        assertNull(pane(0).error)
    }

    @Test fun `going full screen leaves it to the full-screen player`() {
        record(a1)
        session.assignChannel(0, a1)
        idle()
        session.finish(0)
        verify(exactly = 0) { live.continueFromPane(any(), any(), any(), any(), any(), any(), any(), any()) }
        verify { players.first().release() }
    }
}
