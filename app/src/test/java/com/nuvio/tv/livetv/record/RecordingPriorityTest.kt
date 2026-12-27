package com.nuvio.tv.livetv.record

import android.content.Context
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.LiveTvRepository
import com.nuvio.tv.livetv.data.ProviderConnections
import com.nuvio.tv.livetv.model.CatchupInfo
import com.nuvio.tv.livetv.model.EpgProgram
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.model.LiveUserState
import com.nuvio.tv.livetv.model.PlaylistSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** "Recording has priority": a scheduled recording against what's playing, on a provider with one connection. */
@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
class RecordingPriorityTest {
    @get:Rule val files = TemporaryFolder()
    private val main = newSingleThreadContext("main")
    private val connections = ProviderConnections
    private val context = mockk<Context>(relaxed = true)
    private val prefs = mockk<LiveTvPreferences>()
    private val repository = mockk<LiveTvRepository>(relaxed = true)
    private val recorder = mockk<LiveTvRecorder>(relaxed = true)
    private val recordings = MutableStateFlow<List<LiveTvRecording>>(emptyList())
    private val channel = LiveChannel("1", "p", "Playlist", "Channel", null, null, null, "g", "Group", 1, "https://example.invalid/live.ts")
    private val archived = channel.copy(url = "http://example.invalid:80/live/u/p/1.ts", catchup = CatchupInfo("xc", null, 7))
    /** What happened, in order. */
    private val log = CopyOnWriteArrayList<String>()
    private val min = 60_000L

    @Before fun setUp() {
        Dispatchers.setMain(main)
        connections.resetForTests()
        connections.configure(listOf(PlaylistSource("p", "Playlist", "https://example.invalid/l.m3u", maxConnections = 1)), emptyMap())
        connections.enforce = true
        connections.recordingFirst = true
        connections.hold(connections.PLAYER, "p") { "Watching" }
        RecordingPriority.stopPlayer = { log += "stop"; connections.release(connections.PLAYER) }
        RecordingPriority.interrupt = {
            object : RecordingPriority.Interrupted {
                override fun bringBack() { log += "back" }
                override fun watch(channel: LiveChannel) { log += "watch ${channel.key}" }
                override fun follow(download: CatchupDownload) { log += "follow ${download.title} ${download.state is CatchupDownload.State.Running}" }
            }
        }
    }

    @After fun tearDown() {
        RecordingPriority.stopPlayer = null; RecordingPriority.interrupt = null
        connections.resetForTests(); Dispatchers.resetMain(); main.close()
    }

    /** Starts [ch]'s show, on now (or over, with catch-up), as its alarm would. [holds]: the recorder's own check passes. */
    private fun fire(ch: LiveChannel, savedSec: Int = 12) {
        val playlist = files.newFile("index.m3u8").apply { writeText("#EXTM3U\n" + "#EXTINF:$savedSec.0,\nseg.ts\n") }
        every { context.filesDir } returns files.root
        every { context.getString(any(), *anyVararg()) } returns "Status"
        every { context.getString(any()) } returns "Status"
        every { context.getSystemService(any<String>()) } returns null
        coEvery { prefs.currentSettings() } returns LiveTvSettings()
        coEvery { prefs.currentPlaylists() } returns listOf(PlaylistSource("p", "Playlist", "u"))
        every { prefs.userState } returns MutableStateFlow(LiveUserState())
        every { repository.channels } returns MutableStateFlow(listOf(ch))
        every { repository.guideShiftMs(any(), any()) } returns 0L
        coEvery { repository.learnServerZone(any()) } returns "UTC"
        coEvery { repository.recordingProgramDetails(any(), any()) } returns null
        every { recorder.activeFor(any()) } returns null
        every { recorder.catchupBusy(any()) } returns false
        every { recorder.recordings } returns recordings
        every { recorder.playlistFile(any()) } returns playlist
        every { recorder.start(channel = any(), url = any(), title = any(), episode = any(), description = any(), programStartMs = any(), programStopMs = any(),
            stopAtMs = any(), finite = any(), fallbacks = any(), onFinished = any(), seriesId = any(), startDelayMs = any(), resumeFrom = any(), expectedSec = any(), stalkerStream = any()) } answers {
            val denied = connections.tryHold(connections.recordingToken("r1"), "p") { "Recording" }
            log += "start ${arg<Long>(12)} ${denied == null}"
            LiveTvRecording("r1", ch.key, ch.name, null, "Show", programStartMs = arg(5), startedAtMs = 1, stopAtMs = 2, dir = "d", fromCatchup = arg(8),
                status = if (denied == null) RecordingStatus.RECORDING else RecordingStatus.FAILED).also { recordings.value = listOf(it) }
        }
        val now = System.currentTimeMillis()
        val show = if (ch.catchup != null) EpgProgram(now - 90 * min, now - 30 * min, "Show") else EpgProgram(now - min, now + 30 * min, "Show")
        // Set with times of its own, it goes through the list, as one set before does.
        LiveTvRecordingScheduler(context, recorder, repository, prefs).add(ch, show, times = PickedTimes("Show", show.startMs, show.stopMs))
    }

    private fun until(expected: List<String>) {
        val end = System.nanoTime() + 8_000_000_000L
        while (log != expected) { if (System.nanoTime() > end) fail("$expected but $log"); Thread.sleep(20) }
        Thread.sleep(400)
        assertEquals(expected, log.toList())
    }

    @Test fun `on, playing stops, the recording starts and its channel is watched`() {
        fire(channel)
        until(listOf("stop", "start 1500 true", "watch 1"))
    }

    @Test fun `on, a show saved from catch-up is followed until it's saved`() {
        fire(archived)
        until(listOf("stop", "start 1500 true", "follow Show true"))
    }

    @Test fun `off, or without the limit, nothing playing is stopped`() {
        connections.recordingFirst = false
        fire(channel)
        until(listOf("start 0 false"))
        assertEquals("What's playing keeps it", 1, connections.inUse("p"))
    }

    @Test fun `a recording that ends straight away brings back what was on`() {
        fire(channel, savedSec = 0)
        val end = System.nanoTime() + 8_000_000_000L
        while (recordings.value.isEmpty() && System.nanoTime() < end) Thread.sleep(10)
        Thread.sleep(300)
        recordings.value = recordings.value.map { it.copy(status = RecordingStatus.FAILED) }
        until(listOf("stop", "start 1500 true", "back"))
    }

    @Test fun `another recording on the provider isn't stopped, and neither is playing then`() {
        connections.release(connections.PLAYER)
        connections.hold(connections.recordingToken("other"), "p") { "Recording" }
        fire(channel)
        until(listOf("start 0 false"))
        assertTrue(log.none { it == "stop" })
    }
}
