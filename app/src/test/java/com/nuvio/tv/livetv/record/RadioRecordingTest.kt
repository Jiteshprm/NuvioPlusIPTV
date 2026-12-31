package com.nuvio.tv.livetv.record

import android.content.Context
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.ProviderConnections
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.player.LiveHttp
import com.nuvio.tv.livetv.stalker.StalkerGateway
import io.mockk.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The real recorder on radio channels: bare MP3, and DASH. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RadioRecordingTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var recorder: LiveTvRecorder
    private val frame = ByteArray(417) { when (it) { 0 -> -1; 1 -> 0xFB.toByte(); 2 -> 0x90.toByte(); else -> 0 } }
    private val list get() = """<MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z"><Period start="PT0S"><AdaptationSet contentType="audio"><SegmentTemplate duration="2" initialization="init" media="p${'$'}Number${'$'}"/><Representation id="a" bandwidth="9"/></AdaptationSet></Period></MPD>"""

    @Before fun setup() {
        ProviderConnections.resetForTests()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (val path = request.path.orEmpty()) {
                "/radio.mp3" -> MockResponse().setBody(Buffer().apply { repeat(4_000) { write(frame) } }).throttleBody(16 * 1024, 10, TimeUnit.MILLISECONDS)
                "/radio.mpd" -> MockResponse().setBody(list)
                "/film.mpd" -> MockResponse().setBody(list.replace("audio", "video"))
                else -> MockResponse().setBody("piece $path")
            }
        }
        server.start()
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns temp.root
        every { context.applicationContext } returns context
        every { context.getString(any()) } answers { "t${firstArg<Int>()}" }
        mockkObject(NetworkFolderStore, RecordingStorage, LiveTvRecordingService, LiveHttp)
        every { NetworkFolderStore.init(any()) } just Runs
        every { NetworkFolderStore.bindSync(any(), any(), any()) } answers { thirdArg<CoroutineScope>().cancel() }
        every { NetworkFolderStore.root(any()) } returns File(temp.root, "network")
        every { NetworkFolderStore.isNetworkDir(any()) } returns false
        every { RecordingStorage.choices(any()) } returns emptyList()
        every { LiveTvRecordingService.start(any()) } just Runs
        every { LiveHttp.open(any(), any(), any(), any()) } answers { URL(firstArg()).openConnection() as HttpURLConnection }
        mockkConstructor(RecordingFiles::class)
        every { anyConstructed<RecordingFiles>().needsWork(any()) } returns false
        every { anyConstructed<RecordingFiles>().track(any()) } just Runs
        recorder = LiveTvRecorder(context, mockk<LiveTvPreferences>(relaxed = true), mockk<StalkerGateway>(relaxed = true))
        LiveTvRecorder::class.java.getDeclaredField("scope").apply { isAccessible = true }.set(recorder, scope)
    }

    @After fun tearDown() {
        scope.cancel(); server.shutdown()
        unmockkConstructor(RecordingFiles::class); unmockkObject(NetworkFolderStore, RecordingStorage, LiveTvRecordingService, LiveHttp)
        ProviderConnections.resetForTests()
    }

    private fun until(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) { assertTrue(what, System.nanoTime() < end); Thread.sleep(10) }
    }
    private fun record(path: String): LiveTvRecording {
        val now = System.currentTimeMillis(); val dir = File(temp.root, "recordings/rec$now").apply { mkdirs() }
        val url = server.url(path).toString()
        return recorder.start(LiveChannel("one", "provider", "Provider", "One", null, null, null, "g", "Radios", 1, url), url, "One", null, null, 0L, 0L, now + 3_600_000L,
            preparedStorage = LiveTvRecorder.PreparedStorage("rec$now", now, dir, false, true))
    }
    private fun state(rec: LiveTvRecording) = recorder.recordings.value.first { it.id == rec.id }

    @Test fun `an MP3 station is recorded`() {
        val rec = record("/radio.mp3"); val list = File(rec.dir, "index.m3u8")
        until("Several pieces") { list.exists() && list.readText().split("#EXTINF").size > 4 }
        recorder.stop(rec.id); until("Recorded") { state(rec).status == RecordingStatus.DONE }
        assertTrue(state(rec).durationSec > 10)
        File(rec.dir, "seg1.ts").readBytes().let { b -> assertEquals(0, b.size % 188); for (i in b.indices step 188) assertEquals(0x47.toByte(), b[i]) }
    }

    @Test fun `a DASH station is recorded with its start piece`() {
        val rec = record("/radio.mpd"); val list = File(rec.dir, "index.m3u8")
        until("Pieces") { list.exists() && list.readText().contains("seg1.m4s") }
        recorder.stop(rec.id); until("Recorded") { state(rec).status == RecordingStatus.DONE }
        assertTrue(list.readText().contains("#EXT-X-MAP:URI=\"init.mp4\"")); assertEquals("piece /init", File(rec.dir, "init.mp4").readText())
    }

    @Test fun `DASH with a picture says it can't be, and doesn't go on trying`() {
        val rec = record("/film.mpd")
        until("Ended") { !state(rec).isRecording }
        assertEquals("t${com.nuvio.tv.R.string.iptv_rec_problem_dash}", state(rec).problem); assertEquals(1, server.requestCount)
    }
}
