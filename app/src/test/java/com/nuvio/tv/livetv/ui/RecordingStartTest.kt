package com.nuvio.tv.livetv.ui

import androidx.lifecycle.ViewModelStore
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.livetv.data.LiveTvChannelStore
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.LiveTvRepository
import com.nuvio.tv.livetv.data.LiveTvStatus
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.EpgProgram
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.model.LiveUserState
import com.nuvio.tv.livetv.player.LivePlaybackState
import com.nuvio.tv.livetv.player.LiveTvPlaybackController
import com.nuvio.tv.livetv.record.LiveTvRecorder
import com.nuvio.tv.livetv.record.LiveTvRecording
import com.nuvio.tv.livetv.record.LiveTvRecordingScheduler
import com.nuvio.tv.livetv.sports.SportsRepository
import io.mockk.every
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingStartTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun `record now snapshots the matching guide description before playback handover`() = runTest {
        val h = Harness()
        val now = System.currentTimeMillis()
        val light = EpgProgram(now - 30 * 60_000, now, "Drama", episode = "S02E03")
        val shift = 15 * 60_000L
        val description = "The episode from the guide."
        h.settings.value = LiveTvSettings(epgOffsetMinutes = 15)
        h.programs.value = mapOf(h.channel.key to listOf(light))
        coEvery { h.repository.recordingProgramDetails(h.channel.key, light.startMs) } returns light.copy(description = description)
        try {
            until { h.viewModel.currentProgram(h.channel.key, now)?.startMs == light.startMs + shift }
            h.viewModel.startRecording(h.channel, null, h.messages::add)
            until { h.messages.size == 2 }
            verify {
                h.recorder.start(channel = h.channel, url = any(), title = "Drama", episode = "S02E03", description = description,
                    programStartMs = light.startMs + shift, programStopMs = light.stopMs + shift, stopAtMs = any(),
                    startDelayMs = 1_500L, preparedStorage = h.storage)
            }
        } finally { h.store.clear() }
    }

    @Test fun `handover waits for IO preparation and preserves connection delay`() = runTest {
        val h = Harness()
        val prepared = CountDownLatch(1)
        val release = CountDownLatch(1)
        val offMain = AtomicBoolean()
        val mainThread = Thread.currentThread()
        every { h.recorder.prepareStorage(any()) } answers {
            offMain.set(Thread.currentThread() !== mainThread)
            prepared.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            h.storage
        }
        try {
            h.viewModel.startRecording(h.channel, null, h.messages::add)
            runCurrent()
            assertTrue(prepared.await(5, TimeUnit.SECONDS))
            assertTrue(offMain.get())
            coVerify(exactly = 0) { h.playback.handOverForRecording() }
            assertEquals(1, h.messages.size)
            release.countDown()
            until { h.messages.size == 2 }
            coVerifyOrder {
                h.recorder.prepareStorage(any())
                h.playback.handOverForRecording()
                h.recorder.start(channel = h.channel, url = any(), title = any(), episode = any(), description = any(),
                    programStartMs = any(), programStopMs = any(), stopAtMs = any(), startDelayMs = 1_500L, preparedStorage = h.storage)
                h.playback.playFromRecording(any())
            }
        } finally { release.countDown(); h.store.clear() }
    }

    @Test fun `failed preparation keeps live connection and reports failure`() = runTest {
        val h = Harness()
        every { h.recorder.prepareStorage(any()) } throws IOException("USB unavailable")
        try {
            h.viewModel.startRecording(h.channel, null, h.messages::add)
            until { h.messages.size == 2 }
            coVerify(exactly = 0) { h.playback.handOverForRecording() }
            assertTrue(h.messages.last().contains("USB unavailable"))
        } finally { h.store.clear() }
    }

    @Test fun `clearing during preparation discards it without handing over or reporting success`() = runTest {
        val h = Harness()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val discarded = AtomicBoolean()
        every { h.recorder.prepareStorage(any()) } answers {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            h.storage
        }
        every { h.recorder.discardPreparedStorage(h.storage) } answers { discarded.set(true) }
        try {
            h.viewModel.startRecording(h.channel, null, h.messages::add)
            runCurrent()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            h.store.clear()
            release.countDown()
            until { discarded.get() }
            coVerify(exactly = 0) { h.playback.handOverForRecording() }
            assertEquals(1, h.messages.size)
        } finally { release.countDown(); h.store.clear() }
    }

    @Test fun `clearing during commit does not resume playback or publish late success`() = runTest {
        val h = Harness()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = AtomicBoolean()
        every { h.recorder.start(channel = any(), url = any(), title = any(), episode = any(), description = any(),
            programStartMs = any(), programStopMs = any(), stopAtMs = any(), startDelayMs = any(), preparedStorage = any()) } answers {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            h.recording
        }
        every { h.recorder.discardPreparedStorage(any()) } answers { finished.set(true) }
        try {
            h.viewModel.startRecording(h.channel, null, h.messages::add)
            until { entered.count == 0L }
            h.store.clear()
            release.countDown()
            until { finished.get() }
            coVerify(exactly = 1) { h.playback.handOverForRecording() }
            verify(exactly = 0) { h.playback.playFromRecording(any()) }
            verify(exactly = 0) { h.playback.resumeAfterRecordingFailure() }
            assertEquals(1, h.messages.size)
        } finally { release.countDown(); h.store.clear() }
    }

    @Test fun `sharing the connection starts recording without touching playback`() = runTest {
        val h = Harness()
        val lease = mockk<com.nuvio.tv.livetv.player.LiveConnection.Lease>(relaxed = true)
        coEvery { h.playback.shareForRecording(h.channel, any(), any()) } returns lease
        every { h.recorder.start(channel = any(), url = any(), title = any(), episode = any(), description = any(), programStartMs = any(),
            programStopMs = any(), stopAtMs = any(), startDelayMs = any(), preparedStorage = any(), live = lease) } returns h.recording
        h.settings.value = LiveTvSettings(recordShareConnection = true)
        try {
            until { h.viewModel.settings.value.recordShareConnection }
            h.viewModel.startRecording(h.channel, null, h.messages::add)
            until { h.messages.size == 2 }
            verify(exactly = 1) { h.recorder.start(channel = h.channel, url = any(), title = any(), episode = any(), description = any(),
                programStartMs = any(), programStopMs = any(), stopAtMs = any(), startDelayMs = 0L, preparedStorage = h.storage, live = lease) }
            coVerify(exactly = 0) { h.playback.handOverForRecording() }
            verify(exactly = 0) { h.playback.playFromRecording(any()) }
        } finally { h.store.clear() }
    }

    @Test fun `a channel that can't be shared is handed over as before`() = runTest {
        val h = Harness()
        coEvery { h.playback.shareForRecording(any(), any(), any()) } returns null
        h.settings.value = LiveTvSettings(recordShareConnection = true)
        try {
            until { h.viewModel.settings.value.recordShareConnection }
            h.viewModel.startRecording(h.channel, null, h.messages::add)
            until { h.messages.size == 2 }
            coVerifyOrder {
                h.playback.handOverForRecording()
                h.recorder.start(channel = h.channel, url = any(), title = any(), episode = any(), description = any(),
                    programStartMs = any(), programStopMs = any(), stopAtMs = any(), startDelayMs = 1_500L, preparedStorage = h.storage)
                h.playback.playFromRecording(any())
            }
        } finally { h.store.clear() }
    }

    @Test fun `a recording that can't start gives the shared connection back`() = runTest {
        val h = Harness()
        val lease = mockk<com.nuvio.tv.livetv.player.LiveConnection.Lease>(relaxed = true)
        coEvery { h.playback.shareForRecording(any(), any(), any()) } returns lease
        every { h.recorder.start(channel = any(), url = any(), title = any(), episode = any(), description = any(), programStartMs = any(),
            programStopMs = any(), stopAtMs = any(), startDelayMs = any(), preparedStorage = any(), live = lease) } throws IOException("USB unavailable")
        h.settings.value = LiveTvSettings(recordShareConnection = true)
        try {
            until { h.viewModel.settings.value.recordShareConnection }
            h.viewModel.startRecording(h.channel, null, h.messages::add)
            until { h.messages.size == 2 }
            verify { lease.handBack() }
            coVerify(exactly = 0) { h.playback.handOverForRecording(); h.playback.resumeAfterRecordingFailure() }
        } finally { h.store.clear() }
    }

    @Test fun `a new stop time goes to the running recording, off the main thread`() = runTest {
        val h = Harness()
        val mainThread = Thread.currentThread()
        val offMain = AtomicBoolean()
        val stop = System.currentTimeMillis() + 2 * 60 * 60_000L
        every { h.recorder.activeFor(h.channel.key) } returns h.recording
        every { h.recorder.extend(any(), any(), any()) } answers { offMain.set(Thread.currentThread() !== mainThread); true }
        try {
            h.viewModel.changeRecordingStop(h.channel, stop, h.messages::add)
            until { h.messages.size == 1 }
            verify(exactly = 1) { h.recorder.extend("rec1", stop, false) }
            assertTrue(offMain.get())
            assertTrue(h.messages.single(), h.messages.single().contains(formatClock(stop, h.viewModel.settings.value.use24HourClock)))
            // Until it's stopped by hand: with the safety stop. A time that has passed: in a minute.
            val now = System.currentTimeMillis()
            h.viewModel.changeRecordingStop(h.channel, null, h.messages::add)
            until { h.messages.size == 2 }
            verify(exactly = 1) { h.recorder.extend("rec1", match { it - now in 43_200_000L..43_210_000L }, true) }
            h.viewModel.changeRecordingStop(h.channel, now - 60_000L, h.messages::add)
            until { h.messages.size == 3 }
            verify(exactly = 1) { h.recorder.extend("rec1", match { it - now in 60_000L..70_000L }, false) }
            verify(exactly = 0) { h.recorder.prepareStorage(any()) }
        } finally { h.store.clear() }
    }

    @Test fun `changing the stop time of a recording that has ended says so and starts nothing`() = runTest {
        val h = Harness()
        try {
            h.viewModel.changeRecordingStop(h.channel, null, h.messages::add)
            assertEquals(1, h.messages.size)
            verify(exactly = 0) { h.recorder.extend(any(), any(), any()) }
            // It ends between opening the menu and picking the time.
            every { h.recorder.activeFor(h.channel.key) } returns h.recording
            every { h.recorder.extend(any(), any(), any()) } returns false
            h.viewModel.changeRecordingStop(h.channel, null, h.messages::add)
            until { h.messages.size == 2 }
            assertEquals("The same answer, not \"Recording … until\"", h.messages[0], h.messages[1])
            assertFalse(h.messages[1].contains(h.recording.title))
            verify(exactly = 0) { h.recorder.prepareStorage(any()) }
            // A catch-up download has no stop time to pick.
            every { h.recorder.activeFor(h.channel.key) } returns h.recording.copy(fromCatchup = true)
            h.viewModel.changeRecordingStop(h.channel, null, h.messages::add)
            assertEquals(3, h.messages.size)
            verify(exactly = 1) { h.recorder.extend(any(), any(), any()) }
        } finally { h.store.clear() }
    }

    private fun TestScope.until(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do { runCurrent(); if (condition()) return; Thread.sleep(1) } while (System.nanoTime() < end)
        fail("IO work did not complete")
    }

    @Test fun `Live in Recordings opens the recording's channel full screen, once the channels are there`() = runTest {
        val h = Harness()
        val other = h.channel.copy(key = "b", name = "Other")
        every { h.recorder.recordings } returns MutableStateFlow(listOf(h.recording.copy(channelKey = "b")))
        try {
            val opened = async { h.viewModel.watchRecordingLive(h.recording.id) }
            runCurrent()
            verify(exactly = 0) { h.playback.play(any(), startFullscreen = any()) }
            h.allChannels.value = listOf(h.channel, other)
            assertTrue(opened.await())
            verify(exactly = 1) { h.playback.play(other, startFullscreen = true) }
        } finally { h.store.clear() }
    }

    @Test fun `Live says no when the channel or the recording has gone`() = runTest {
        val h = Harness()
        every { h.recorder.recordings } returns MutableStateFlow(listOf(h.recording.copy(channelKey = "gone")))
        h.allChannels.value = listOf(h.channel)
        try {
            assertFalse(h.viewModel.watchRecordingLive(h.recording.id))
            assertFalse(h.viewModel.watchRecordingLive("another"))
            verify(exactly = 0) { h.playback.play(any(), startFullscreen = any()) }
        } finally { h.store.clear() }
    }

    private class Harness {
        val store = ViewModelStore()
        val channel = LiveChannel("a", "p", "Playlist", "Channel", null, null, null, "g", "Group", 1, "https://example.invalid/live.ts")
        val messages = mutableListOf<String>()
        val storage = LiveTvRecorder.PreparedStorage("rec1", 1, File("unused-test-recording"), false, true)
        val recording = LiveTvRecording("rec1", channel.key, channel.name, null, "Channel", startedAtMs = 1, stopAtMs = Long.MAX_VALUE, dir = "unused-test-recording")
        val recorder = mockk<LiveTvRecorder>(relaxed = true)
        val playback = mockk<LiveTvPlaybackController>(relaxed = true)
        val repository = mockk<LiveTvRepository>(relaxed = true)
        val settings = MutableStateFlow(LiveTvSettings())
        val programs = MutableStateFlow<Map<String, List<EpgProgram>>>(emptyMap())
        val allChannels = MutableStateFlow<List<LiveChannel>>(emptyList())
        val viewModel: LiveTvViewModel

        init {
            val prefs = mockk<LiveTvPreferences>(relaxed = true)
            every { prefs.settings } returns settings
            every { prefs.activeProfileId } returns MutableStateFlow(1)
            every { prefs.activeProfileReady } returns MutableStateFlow(true)
            every { prefs.userState } returns MutableStateFlow(LiveUserState())
            every { prefs.pictureShapes } returns MutableStateFlow(emptyMap())
            every { prefs.playlists } returns MutableStateFlow(emptyList())
            coEvery { prefs.currentSettings() } returns LiveTvSettings()
            coEvery { prefs.collapsedPlaylists() } returns emptySet()
            every { repository.status } returns MutableStateFlow(LiveTvStatus())
            every { repository.channels } returns MutableStateFlow(emptyList())
            every { repository.programs } returns programs
            every { repository.guideIsPartial } returns MutableStateFlow(false)
            every { repository.epgSources } returns MutableStateFlow(emptyList())
            every { repository.epgListsLoading } returns MutableStateFlow(false)
            every { repository.guideGeneration } returns MutableStateFlow(0)
            every { repository.autoMatches } returns MutableStateFlow(emptyMap())
            val channels = mockk<LiveTvChannelStore> {
                every { displayChannels } returns MutableStateFlow(emptyList())
                every { displayedChannel(any()) } returns null
                every { allDisplayChannels } returns allChannels
            }
            val layout = mockk<LayoutPreferenceDataStore> {
                every { modernSidebarEnabled } returns MutableStateFlow(false)
                every { modernSidebarBlurEnabled } returns MutableStateFlow(false)
            }
            val scheduler = mockk<LiveTvRecordingScheduler>(relaxed = true)
            every { scheduler.schedules } returns MutableStateFlow(emptyList())
            every { scheduler.series } returns MutableStateFlow(emptyList())
            every { playback.state } returns MutableStateFlow(LivePlaybackState(channelKey = channel.key))
            every { playback.sleepAtMs } returns MutableStateFlow(null)
            every { playback.playingChannel } returns channel
            every { playback.liveUrlFor(channel) } returns channel.url
            val recordingContext = mockk<android.content.Context>(relaxed = true)
            every { recordingContext.getString(any(), *anyVararg()) } answers {
                // Keep the reported storage error in the result regardless of locale.
                secondArg<Array<out Any>>().joinToString(" ")
            }
            every { recorder.appContext } returns recordingContext
            every { recorder.recordings } returns MutableStateFlow(emptyList())
            every { recorder.activeFor(any()) } returns null
            every { recorder.prepareStorage(any()) } returns storage
            every { recorder.freeBytes() } returns Long.MAX_VALUE
            every { recorder.playlistFile(any()) } returns File("unused-test-recording/index.m3u8")
            every { recorder.start(channel = any(), url = any(), title = any(), episode = any(), description = any(),
                programStartMs = any(), programStopMs = any(), stopAtMs = any(), startDelayMs = any(), preparedStorage = any()) } returns recording
            val sports = mockk<SportsRepository> {
                every { this@mockk.settings } returns MutableStateFlow(com.nuvio.tv.livetv.sports.SportsSettings())
                every { known } returns MutableStateFlow(emptyList())
                every { matches } returns MutableStateFlow(emptyMap())
            }
            viewModel = LiveTvViewModel(repository, prefs, playback, LiveTvSession(repository, prefs), channels, mockk(relaxed = true),
                mockk(relaxed = true), layout, mockk(relaxed = true), recorder, scheduler, mockk(relaxed = true), sports, mockk(relaxed = true), mockk(relaxed = true))
            store.put("recording", viewModel)
        }
    }
}
