package com.nuvio.tv.livetv.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import com.nuvio.tv.livetv.record.LiveTvRecordingServer
import com.nuvio.tv.livetv.stalker.StalkerGateway
import com.nuvio.vpn.android.VpnPlaybackProtection
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.Duration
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

/** A channel watched through its running recording opens near live; the recording itself opens at its beginning. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RecordingNearLiveTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var controller: LiveTvPlaybackController
    private lateinit var dir: File

    @Before fun setup() {
        mockkStatic(VpnPlaybackProtection::class)
        every { VpnPlaybackProtection.observeSettings(any()) } returns AutoCloseable { }
        controller = LiveTvPlaybackController(RuntimeEnvironment.getApplication() as Context, mockk<StalkerGateway>(relaxed = true))
        // Every recording gets a join.idx when it starts, so it's played through the recordings server.
        dir = temporary.newFolder("rec1")
        File(dir, "join.idx").writeText("NUVIO-JOIN 1\n")
    }

    @After fun close() {
        val scope = controller.javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(controller)
        (scope as CoroutineScope).cancel()
        unmockkStatic(VpnPlaybackProtection::class)
    }

    /** Ten minutes saved so far, still recording. */
    private fun pieces(name: String = "index.m3u8") = File(dir, name).apply {
        writeText("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:20\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:EVENT\n" +
            (0 until 100).joinToString("") { "#EXTINF:6.0,\nseg$it.ts\n" })
    }

    /** Where the player starts [source], in seconds (600 saved). */
    private fun opensAt(source: MediaSource): Double {
        var timeline: Timeline? = null
        val caller = MediaSource.MediaSourceCaller { _, t -> timeline = t }
        source.prepareSource(caller, null, PlayerId.UNSET)
        try {
            val deadline = System.nanoTime() + 10_000_000_000L
            fun window() = timeline?.takeIf { !it.isEmpty }?.getWindow(0, Timeline.Window())?.takeIf { !it.isPlaceholder }
            while (window() == null && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                Thread.sleep(5)
            }
            val window = checkNotNull(window()) { "The playlist wasn't read" }
            assertEquals(600.0, window.durationUs / 1e6, 0.1)
            return window.defaultPositionUs / C.MICROS_PER_SECOND.toDouble()
        } finally { source.releaseSource(caller) }
    }

    private fun assertNearLive(seconds: Double) = assertTrue("Opened at $seconds of 600 s", seconds in 570.0..590.0)

    private fun get(url: String) = (URL(url).openConnection() as HttpURLConnection).run {
        try { responseCode to if (responseCode == 200) inputStream.reader().readText() else "" } finally { disconnect() }
    }

    @Test fun `full screen opens a channel's running recording near live`() {
        assertNearLive(opensAt(controller.localRecordingSource(Uri.fromFile(pieces()), 15_000L)))
    }

    @Test fun `a Multiview pane opens a channel's running recording near live`() {
        assertNearLive(opensAt(controller.paneRecordingSource(pieces(), "a1")))
    }

    @Test fun `with picture and sound saved separately it opens near live too`() {
        pieces("video.m3u8")
        val main = File(dir, "index.m3u8").apply {
            writeText("#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\nvideo.m3u8\n")
        }
        assertNearLive(opensAt(controller.localRecordingSource(Uri.fromFile(main), 15_000L)))
    }

    @Test fun `the recording played from Recordings still starts at its beginning`() {
        pieces()
        val url = LiveTvRecordingServer.urlFor("rec1", dir)
        assertTrue(get(url).second.contains("#EXT-X-START:TIME-OFFSET=0"))
        assertFalse(get(LiveTvRecordingServer.nearLive(url)).second.contains("#EXT-X-START"))
    }

    @Test fun `a near-live link reads the same pieces and needs the same key`() {
        pieces()
        File(dir, "seg0.ts").writeText("piece")
        val url = LiveTvRecordingServer.nearLive(LiveTvRecordingServer.urlFor("rec1", dir))
        assertEquals("piece", get(url.replace("index.m3u8", "seg0.ts")).second)
        assertEquals(403, get(url.replace(Regex("/[0-9a-f]{32}/"), "/0/")).first)
        assertEquals("https://example.invalid/live.m3u8", LiveTvRecordingServer.nearLive("https://example.invalid/live.m3u8"))
    }
}
