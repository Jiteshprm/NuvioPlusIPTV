package com.nuvio.tv.livetv.player

import android.content.Context
import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.livetv.data.ProviderConnections
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.model.PlaylistSource
import com.nuvio.tv.livetv.record.LiveTvNotice
import com.nuvio.tv.livetv.ui.LiveTvFullscreen
import com.nuvio.vpn.android.VpnPlaybackProtection
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * "Limit connections per provider" (Recordings tab) as the player sees it. Off (the default):
 * every channel opens, exactly as upstream.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ConnectionOptionsControllerTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var controller: LiveTvPlaybackController
    private lateinit var player: ExoPlayer
    private lateinit var timeshift: LiveTvTimeshift
    private val owners = ArrayList<Any>()
    private val channel = LiveChannel("fixture", "playlist", "Playlist", "Fixture", null, null,
        null, "group", "Group", 1, "https://fixture.invalid/live.ts")
    private val other = channel.copy(key = "other", name = "Other", url = "https://fixture.invalid/other.ts")

    @Before fun createController() {
        ProviderConnections.resetForTests()
        LiveTvNotice.current.value?.let(LiveTvNotice::clear)
        mockkStatic(VpnPlaybackProtection::class)
        every { VpnPlaybackProtection.observeSettings(any()) } returns AutoCloseable { }
        val cacheDirectory = temporary.newFolder("cache")
        val context = mockk<Context>(relaxed = true) { every { cacheDir } returns cacheDirectory }
        controller = LiveTvPlaybackController(context, mockk(relaxed = true))
        owners.addAll(listOf(controller, field(controller, "timeshift"), field(controller, "replayCache")))
        player = mockk(relaxed = true)
        set(controller, "_player", player)
        set(controller, "currentChannel", channel)
        set(controller, "currentUrl", channel.url)
        timeshift = mockk(relaxed = true)
        every { timeshift.session } returns null
        set(controller, "timeshift", timeshift)
    }

    @After fun closeController() {
        controller.releaseNow()
        owners.forEach { (field(it, "scope") as CoroutineScope).cancel() }
        LiveTvFullscreen.active.value = false
        unmockkStatic(VpnPlaybackProtection::class)
        ProviderConnections.resetForTests()
        LiveTvNotice.current.value?.let(LiveTvNotice::clear)
    }

    // --- Settings defaults -----------------------------------------------------------------

    @Test fun `the option is off by default`() {
        val defaults = LiveTvSettings()
        assertFalse(defaults.limitProviderConnections)
        assertFalse(ProviderConnections.enforce)
        assertEquals(0, PlaylistSource("p", "P", "https://fixture.invalid/l.m3u").maxConnections)
    }

    // --- Limit connections per provider -----------------------------------------------------

    @Test fun `on and at the limit, a channel change is refused and what's playing carries on`() {
        ProviderConnections.configure(listOf(PlaylistSource("playlist", "Provider", "https://fixture.invalid/l.m3u", maxConnections = 1)), emptyMap())
        ProviderConnections.enforce = true
        ProviderConnections.hold(ProviderConnections.recordingToken("r1"), "playlist", { "Recording News" })

        controller.play(other)

        assertSame("Still on the channel that was playing", channel, field(controller, "currentChannel"))
        verify(exactly = 0) { player.stop() }
        verify(exactly = 0) { player.setMediaSource(any()) }
        verify(exactly = 0) { player.prepare() }
        val notice = LiveTvNotice.current.value
        assertTrue("A message says why", notice != null)
        assertEquals("Nothing new was counted", 1, ProviderConnections.inUse("playlist"))
    }

    @Test fun `stopping the player gives its connection back`() {
        ProviderConnections.hold(ProviderConnections.PLAYER, "playlist", { "Watching" })
        controller.stop()
        assertEquals(0, ProviderConnections.inUse("playlist"))
    }

    private fun field(owner: Any, name: String): Any = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner)!!
    private fun set(owner: Any, name: String, value: Any?) = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(owner, value)
}
