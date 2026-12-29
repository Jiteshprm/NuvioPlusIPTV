package com.nuvio.tv.livetv.player

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.R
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
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A replay the provider won't send: said soon, and in words, instead of asking for a minute. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class CatchupRefusedTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var controller: LiveTvPlaybackController
    private lateinit var player: ExoPlayer
    private val base = "http://tv.test/timeshift/u/p"
    private val hls = "$base/90/2026-12-28:22-40/1.m3u8"; private val ts = "$base/90/2026-12-28:22-40/1.ts"; private val php = "http://tv.test/streaming/timeshift.php?stream=1"
    private val channel = LiveChannel("c", "s", "S", "TLC", null, null, null, "g", "G", 1, "http://tv.test/live/u/p/1.ts")
    private val saves = ArrayList<String>()
    private var code = 503

    @Before fun set() {
        mockkStatic(VpnPlaybackProtection::class); every { VpnPlaybackProtection.observeSettings(any()) } returns AutoCloseable { }
        val context = mockk<Context>(relaxed = true) {
            every { cacheDir } returns temporary.root; every { applicationContext } returns this
            every { getSharedPreferences(any(), any()) } returns mockk<SharedPreferences>(relaxed = true)
            every { getString(R.string.iptv_player_err_replay_refused, *anyVararg()) } answers { val a = secondArg<Array<Any>>(); "refused ${a[0]} ${a[1]}" }
            every { getString(R.string.iptv_player_err_replay_not_there, *anyVararg()) } answers { val a = secondArg<Array<Any>>(); "not there ${a[0]} ${a[1]}" }
        }
        controller = LiveTvPlaybackController(context, mockk(relaxed = true))
        (field("replayCache") as LiveTvTimeshift).let { (get(it, "scope") as CoroutineScope).cancel() }
        player = mockk(relaxed = true) { every { playbackState } returns Player.STATE_IDLE }
        put("_player", player)
        // The saver, as it is once the provider has answered: done, with nothing saved.
        val cache = mockk<LiveTvTimeshift>(relaxed = true)
        every { cache.hasRoomFor(any()) } returns true
        every { cache.isRecording } returns false
        every { cache.refusedCode } answers { code }
        every { cache.start(any(), any(), keepMinutes = null, reconnect = false, label = any(), refreshStream = any(), policy = any(), mimeType = any()) } answers {
            saves += firstArg<String>()
            LiveTvTimeshift.Session(LiveTvTimeshift.Kind.TS, 0, android.net.Uri.fromFile(java.io.File(temporary.root, "none/index.m3u8")), temporary.root).also { s -> every { cache.session } returns s }
        }
        put("replayCache", cache)
    }

    @After fun close() {
        listOf(controller, field("timeshift")).forEach { (get(it, "scope") as CoroutineScope).cancel() }
        unmockkStatic(VpnPlaybackProtection::class)
    }

    private fun get(o: Any, name: String): Any = o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o)!!
    private fun field(name: String) = get(controller, name)
    private fun put(name: String, value: Any?) = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(controller, value)
    private fun play(links: List<String>, known: String?) = controller.play(channel, overrideUrl = links.first(), catchupTitle = "Nate", fallbacks = links.drop(1), catchupStartMs = 1L, catchupKnownUrl = known, catchupProvider = "MegaTv")
    private fun fail(status: Int) {
        val listener = field("listener") as Player.Listener
        val cause = HttpDataSource.InvalidResponseCodeException(status, null, null, emptyMap(), DataSpec(android.net.Uri.parse(ts)), ByteArray(0))
        listener.onPlayerError(PlaybackException("x", cause, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
    }

    /** Lets go of the player at the end, or its watch for a picture that stops would go on for good. */
    private fun replay(test: suspend TestScope.() -> Unit) = runTest { try { test() } finally { controller.releaseNow() } }

    @Test fun `the kind of link it always answers is refused, so that's it`() = replay {
        play(listOf(ts, php), known = ts); runCurrent()
        assertEquals("Said at once, and php isn't asked", listOf(ts), saves)
        assertEquals("refused MegaTv 503", controller.state.value.error); assertFalse(controller.state.value.isBuffering)
        advanceTimeBy(120_000); runCurrent()
        assertEquals("Not asked over and over", listOf(ts), saves); verify(exactly = 0) { player.prepare() }
    }

    @Test fun `without a kind that's known to work, each is tried, without waiting`() = replay {
        play(listOf(ts, "$base/50/2026-12-28:22-40/1.ts", php), known = null); runCurrent()
        assertEquals(3, saves.size); assertEquals("refused MegaTv 503", controller.state.value.error)
    }

    @Test fun `other answers don't rule the other links out`() = replay {
        code = 404
        play(listOf(ts, php), known = ts); runCurrent()
        assertEquals(listOf(ts, php), saves); assertEquals("not there MegaTv 404", controller.state.value.error)
    }

    @Test fun `a link played straight is asked for once more before giving up`() = replay {
        play(listOf(hls, ts), known = hls); runCurrent(); verify(exactly = 1) { player.prepare() }
        fail(503); assertNull(controller.state.value.error); assertEquals(hls, field("currentUrl")); advanceTimeBy(2_100); runCurrent()
        verify(exactly = 2) { player.prepare() }
        fail(503); assertEquals("refused MegaTv 503", controller.state.value.error); assertTrue(saves.isEmpty())
    }

    @Test fun `the saver asks again only when the server had trouble, and says what it answered`() {
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(request.path!!.drop(1).take(3).toInt()) }
            start()
        }
        mockkObject(LiveHttp)
        every { LiveHttp.open(any(), any(), any(), any()) } answers { java.net.URL(firstArg()).openConnection() as java.net.HttpURLConnection }
        val saver = LiveTvTimeshift(mockk(relaxed = true) { every { cacheDir } returns temporary.root }).apply { baseDir = temporary.newFolder() }
        try {
            for ((path, times) in listOf("503.ts" to 2, "404.ts" to 1)) {
                val before = server.requestCount
                saver.start(server.url("/$path").toString(), emptyMap(), keepMinutes = null, reconnect = false)
                val until = System.currentTimeMillis() + 20_000
                while (saver.isRecording && System.currentTimeMillis() < until) Thread.sleep(50)
                assertFalse(saver.isRecording); assertEquals(path.take(3).toInt(), saver.refusedCode); assertEquals(times, server.requestCount - before)
            }
        } finally { unmockkObject(LiveHttp); saver.stop(); server.shutdown(); (get(saver, "scope") as CoroutineScope).cancel() }
    }
}
