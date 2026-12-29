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
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Changing when a running recording stops, with the real recorder and a real stream. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RecordingStopTimeTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var recorder: LiveTvRecorder
    private val channel get() = LiveChannel("one", "provider", "Provider", "One", null, null, null,
        "g", "Group", 1, server.url("/live/one.ts").toString())

    @Before fun setup() {
        ProviderConnections.resetForTests()
        val fixture = GZIPInputStream(checkNotNull(javaClass.getResourceAsStream("/livetv/continuous-multi-audio.ts.gz"))).use { it.readBytes() }
        val whole = fixture.copyOf(fixture.size / 188 * 188)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse()
                .setBody(Buffer().also { while (it.size < 16_000_000) it.write(whole) }).throttleBody(32 * 1024, 40, TimeUnit.MILLISECONDS)
        }
        server.start()
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns temp.root
        every { context.applicationContext } returns context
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
        scope.cancel()
        server.shutdown()
        unmockkConstructor(RecordingFiles::class)
        unmockkObject(NetworkFolderStore, RecordingStorage, LiveTvRecordingService, LiveHttp)
        ProviderConnections.resetForTests()
    }

    private fun record(stopAt: Long): LiveTvRecording {
        val now = System.currentTimeMillis()
        val dir = File(temp.root, "recordings/rec$now").apply { mkdirs() }
        return recorder.start(channel, channel.url, "One", null, null, now - 60_000L, now + 60_000L, stopAt,
            preparedStorage = LiveTvRecorder.PreparedStorage("rec$now", now, dir, false, true))
    }
    private fun state(rec: LiveTvRecording) = recorder.recordings.value.first { it.id == rec.id }
    private fun saved(rec: LiveTvRecording) = LiveTvRecording.fromJson(JSONObject(File(rec.dir, "info.json").readText()), rec.dir)!!
    private fun until(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!condition()) { assertTrue(what, System.nanoTime() < end); Thread.sleep(10) }
    }

    @Test fun `a later stop time keeps it recording past the first one, and it ends then`() {
        val began = System.currentTimeMillis()
        val rec = record(began + 3_000L)
        val later = began + 11_000L
        assertTrue(recorder.extend(rec.id, later))
        // Past the first stop time, with its progress saved meanwhile (every 5 s).
        until("Progress") { state(rec).durationSec > 0 }
        assertTrue(System.currentTimeMillis() > began + 3_000L)
        assertTrue(state(rec).isRecording)
        assertEquals(later, state(rec).stopAtMs)
        assertEquals(later, saved(rec).stopAtMs)
        until("Ended") { !state(rec).isRecording }
        assertTrue(System.currentTimeMillis() >= later)
        assertEquals(RecordingStatus.DONE, state(rec).status)
        assertNull(state(rec).problem)
        assertEquals(later, saved(rec).stopAtMs)
        val log = java.io.File(rec.dir, "log.txt").readText()
        assertTrue(log, log.contains("as it airs") && log.contains("Asking for: link") && log.trimEnd().contains("Finished: ") && !log.contains("://"))
    }

    @Test fun `an earlier stop time ends it sooner, and then it can't be changed`() {
        val began = System.currentTimeMillis()
        val rec = record(began + 3_600_000L)
        assertTrue(recorder.extend(rec.id, began + 3_000L))
        until("Ended") { !state(rec).isRecording }
        assertTrue(System.currentTimeMillis() < began + 30_000L)
        assertFalse(recorder.extend(rec.id, began + 3_600_000L))
        assertFalse(state(rec).isRecording)
        assertEquals(began + 3_000L, state(rec).stopAtMs)
    }

    @Test fun `a recording that's being stopped, or isn't there, can't be changed`() {
        val rec = record(System.currentTimeMillis() + 3_600_000L)
        recorder.stop(rec.id)
        assertFalse(recorder.extend(rec.id, System.currentTimeMillis() + 7_200_000L))
        assertFalse(recorder.extend("missing", System.currentTimeMillis() + 7_200_000L))
        until("Ended") { !state(rec).isRecording }
    }

    @Test fun `saving progress never brings the old stop time back`() {
        val rec = record(System.currentTimeMillis() + 3_600_000L)
        val progress = LiveTvRecorder::class.java.getDeclaredMethod("progress", LiveTvRecording::class.java, Double::class.java, Long::class.java, Double::class.java)
            .apply { isAccessible = true }
        var going = true
        var saves = 0
        val saver = thread { while (going) { progress.invoke(recorder, rec, ++saves / 10.0, 1L, 0.0) } }
        try {
            for (i in 1..200) {
                val stop = System.currentTimeMillis() + 3_600_000L + i * 60_000L
                assertTrue(recorder.extend(rec.id, stop))
                Thread.sleep(3)
                assertEquals("Change $i", stop, state(rec).stopAtMs)
            }
        } finally { going = false; saver.join() }
        assertTrue(saves > 50)
        assertEquals(state(rec).stopAtMs, saved(rec).stopAtMs)
    }

    @Test fun `what's shown follows the stop time that was picked`() {
        val h = 3_600_000L
        val rec = LiveTvRecording("r", "c", "C", null, "Show", programStartMs = 10 * h, programStopMs = 11 * h, startedAtMs = 10 * h, stopAtMs = 11 * h + 300_000L, dir = "d")
        assertEquals("The show's end, not the extra minutes", 11 * h, rec.shownStopMs)
        assertFalse(rec.recordsUntilStopped)
        val later = rec.copy(stopAtMs = 25 * h, stopChanged = true)
        assertEquals(25 * h, later.shownStopMs)
        assertFalse("A picked time, however late", later.recordsUntilStopped)
        assertTrue(rec.copy(stopAtMs = 22 * h).recordsUntilStopped)
        val untilStopped = rec.copy(stopAtMs = 22 * h, stopChanged = true, untilStopped = true)
        assertTrue(untilStopped.recordsUntilStopped)
        assertEquals("Not the safety stop", 11 * h, untilStopped.shownStopMs)
        for (r in listOf(rec, later, untilStopped)) assertEquals(r, LiveTvRecording.fromJson(r.toJson(), "d"))
    }
}
