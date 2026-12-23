package com.nuvio.tv.livetv.record

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.ProviderConnections
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.player.LiveConnection
import com.nuvio.tv.livetv.player.LiveHttp
import com.nuvio.tv.livetv.player.RecordingHasConnection
import com.nuvio.tv.livetv.player.ShareableLiveSource
import com.nuvio.tv.livetv.stalker.StalkerGateway
import io.mockk.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
import okhttp3.mockwebserver.SocketPolicy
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

/** The real recorder and a real HTTP source against a provider that allows one connection. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RecordWhileWatchingTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = MockWebServer()
    private val requests = AtomicInteger()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var recorder: LiveTvRecorder
    private lateinit var stream: ByteArray
    private val shareable = ShareableLiveSource()
    private val watched = ByteArrayOutputStream()
    @Volatile private var watching = true
    @Volatile private var playerFailure: Throwable? = null
    private lateinit var player: Thread
    private val channel get() = LiveChannel("one", "provider", "Provider", "One", null, null, null,
        "g", "Group", 1, server.url("/live/one.ts").toString())

    @Before fun setup() {
        ProviderConnections.resetForTests()
        val fixture = GZIPInputStream(checkNotNull(javaClass.getResourceAsStream("/livetv/continuous-multi-audio.ts.gz"))).use { it.readBytes() }
        val whole = fixture.copyOf(fixture.size / 188 * 188)
        stream = ByteArrayOutputStream().also { out -> while (out.size() < 12_000_000) out.write(whole) }.toByteArray()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                // The second connection a one-connection provider refuses.
                if (requests.incrementAndGet() > 1) MockResponse().setResponseCode(403)
                else MockResponse().setBody(Buffer().write(stream)).throttleBody(32 * 1024, 10, TimeUnit.MILLISECONDS)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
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
        player = thread(isDaemon = true) {
            val source = shareable.wrap(DefaultHttpDataSource.Factory()).createDataSource()
            try {
                source.open(DataSpec(Uri.parse(channel.url)))
                val buffer = ByteArray(16 * 1024)
                while (watching) {
                    val n = source.read(buffer, 0, buffer.size)
                    if (n < 0) break
                    synchronized(watched) { watched.write(buffer, 0, n) }
                }
            } catch (failure: Throwable) { playerFailure = failure } finally { source.close() }
        }
    }

    @After fun tearDown() {
        watching = false
        scope.cancel()
        server.shutdown()
        player.join(5_000)
        unmockkConstructor(RecordingFiles::class)
        unmockkObject(NetworkFolderStore, RecordingStorage, LiveTvRecordingService, LiveHttp)
        ProviderConnections.resetForTests()
    }

    private fun seen() = synchronized(watched) { watched.size() }
    private fun until(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) { assertTrue(what, System.nanoTime() < end); Thread.sleep(10) }
    }

    private fun record(lease: LiveConnection.Lease): LiveTvRecording {
        val now = System.currentTimeMillis()
        val dir = File(temp.root, "recordings/rec$now").apply { mkdirs() }
        return recorder.start(channel, channel.url, "One", null, null, 0L, 0L, now + 3_600_000L,
            preparedStorage = LiveTvRecorder.PreparedStorage("rec$now", now, dir, false, true), live = lease)
    }
    private fun state(rec: LiveTvRecording) = recorder.recordings.value.first { it.id == rec.id }
    private fun pieces(rec: LiveTvRecording) = File(rec.dir).listFiles().orEmpty().filter { it.name.endsWith(".ts") }

    @Test fun `recording and stopping while watching uses one connection and the picture misses nothing`() {
        until("Playing") { seen() > 500_000 }
        val rec = record(checkNotNull(shareable.lend(0.1)))
        assertTrue(rec.isRecording)
        until("Recording") { pieces(rec).sumOf { it.length() } > 1_000_000 }
        recorder.stop(rec.id)
        until("Recorded") { state(rec).status == RecordingStatus.DONE }
        assertTrue(File(rec.dir, "index.m3u8").readText().contains("#EXT-X-ENDLIST"))
        val afterwards = seen()
        until("Still playing once the recording has stopped") { seen() > afterwards + 1_000_000 }
        assertNull(playerFailure)
        assertEquals("One connection throughout", 1, requests.get())
        val bytes = synchronized(watched) { watched.toByteArray() }
        assertArrayEquals("Every byte, once, in order", stream.copyOf(bytes.size), bytes)
        // And the recording is whole packets of the same stream.
        pieces(rec).forEach { piece ->
            assertEquals(0L, piece.length() % 188)
            piece.readBytes().let { b -> for (i in b.indices step 188) assertEquals(0x47.toByte(), b[i]) }
        }
    }

    @Test fun `leaving the channel doesn't interrupt the recording`() {
        until("Playing") { seen() > 200_000 }
        val rec = record(checkNotNull(shareable.lend(0.0)))
        until("Recording") { pieces(rec).sumOf { it.length() } > 200_000 }
        watching = false
        player.join(5_000)
        val before = pieces(rec).sumOf { it.length() }
        until("Still recording") { pieces(rec).sumOf { it.length() } > before + 1_000_000 }
        assertNull(state(rec).problem)
        assertEquals(1, requests.get())
        recorder.stop(rec.id)
        until("Recorded") { state(rec).status == RecordingStatus.DONE }
    }

    @Test fun `a provider that drops leaves the reconnecting to the recording alone`() {
        until("Playing") { seen() > 200_000 }
        val lease = checkNotNull(shareable.lend(0.0))
        val rec = record(lease)
        lease.drop()
        until("The player is told, and doesn't retry") { playerFailure != null }
        assertTrue("$playerFailure", playerFailure is RecordingHasConnection)
        until("The recording connects for itself") { requests.get() >= 2 }
        recorder.stop(rec.id)
        until("Ended") { !state(rec).isRecording }
    }
}
