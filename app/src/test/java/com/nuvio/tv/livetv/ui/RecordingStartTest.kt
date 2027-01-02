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
import kotlinx.coroutines.test.advanceTimeBy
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
        every { h.recorder.openRecordings } returns MutableStateFlow(listOf(h.recording.copy(channelKey = "b")))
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
        every { h.recorder.openRecordings } returns MutableStateFlow(listOf(h.recording.copy(channelKey = "gone")))
        h.allChannels.value = listOf(h.channel)
        try {
            assertFalse(h.viewModel.watchRecordingLive(h.recording.id))
            assertFalse(h.viewModel.watchRecordingLive("another"))
            verify(exactly = 0) { h.playback.play(any(), startFullscreen = any()) }
        } finally { h.store.clear() }
    }

    // ---- a past show, saved from catch-up

    private val connections = com.nuvio.tv.livetv.data.ProviderConnections
    private val hour = 3_600_000L
    private val past = System.currentTimeMillis().let { EpgProgram(it - 5 * hour, it - 4 * hour, "Drama") }

    /** Watching the channel, whose provider allows [max] connections. */
    private fun watching(max: Int, limited: Boolean = true) = Harness().also { h ->
        connections.resetForTests()
        connections.configure(listOf(com.nuvio.tv.livetv.model.PlaylistSource("p", "Playlist", "https://example.invalid/l.m3u", maxConnections = max)), emptyMap())
        connections.enforce = limited
        connections.hold(connections.PLAYER, "p") { "Watching" }
        every { h.playback.stop() } answers { connections.release(connections.PLAYER) }
    }
    private val archived = LiveChannel("a", "p", "Playlist", "Channel", null, null, null, "g", "Group", 1, "https://example.invalid/live.ts",
        catchup = com.nuvio.tv.livetv.model.CatchupInfo("default", null, 7))
    private fun saving(status: com.nuvio.tv.livetv.record.RecordingStatus) = LiveTvRecording("rec9", "a", "Channel", null, "Drama", programStartMs = past.startMs, programStopMs = past.stopMs,
        startedAtMs = 9, stopAtMs = Long.MAX_VALUE, dir = "d", status = status, fromCatchup = true)

    @Test fun `a past show is saved in the background when a connection is free, or the limit is off`() = runTest {
        for (h in listOf(watching(2), watching(1, limited = false))) try {
            assertFalse(h.viewModel.recordPast(archived, past))
            verify(exactly = 1) { h.scheduler.add(archived, past) }
            verify(exactly = 0) { h.playback.stop() }
            assertNull(h.viewModel.catchupDownload.value)
        } finally { h.store.clear(); connections.resetForTests() }
    }

    @Test fun `with the last connection playing, that stops, the show is saved and then plays`() = runTest {
        val h = watching(1)
        val file = File.createTempFile("index", ".m3u8")
        every { h.recorder.playlistFile(any()) } returns file
        try {
            assertTrue(h.viewModel.recordPast(archived, past))
            verify(exactly = 1) { h.playback.stop() }
            verify(exactly = 0) { h.scheduler.add(any(), any()) }
            advanceTimeBy(1_600); runCurrent()
            verify(exactly = 1) { h.scheduler.add(archived, past) }
            val running = saving(com.nuvio.tv.livetv.record.RecordingStatus.RECORDING)
            h.recordings.value = listOf(running); runCurrent()
            assertEquals(com.nuvio.tv.livetv.record.CatchupDownload.State.Running(running), h.viewModel.catchupDownload.value?.state)
            h.viewModel.playCatchupDownload()
            verify(exactly = 0) { h.playback.playSavedRecording(any(), any(), any(), any(), any()) }
            h.recordings.value = listOf(saving(com.nuvio.tv.livetv.record.RecordingStatus.DONE)); runCurrent()
            assertEquals(com.nuvio.tv.livetv.record.CatchupDownload.State.Saved("rec9", null), h.viewModel.catchupDownload.value?.state)
            h.viewModel.playCatchupDownload()
            verify(exactly = 1) { h.playback.playSavedRecording(any(), file, "Drama", "rec9", 0L) }
            assertEquals("Back goes to Recordings", com.nuvio.tv.ui.navigation.Screen.Recordings.route, com.nuvio.tv.livetv.record.RecordingLaunch.takeReturn())
            assertNull(h.viewModel.catchupDownload.value)
        } finally { file.delete(); h.store.clear(); connections.resetForTests() }
    }

    @Test fun `nothing is stopped when a recording holds the connection`() = runTest {
        val h = watching(1)
        connections.release(connections.PLAYER); connections.hold(connections.recordingToken("r"), "p") { "Recording" }
        try {
            assertFalse(h.viewModel.recordPast(archived, past))
            verify(exactly = 0) { h.playback.stop() }
            verify(exactly = 0) { h.scheduler.add(any(), any()) }
        } finally { h.store.clear(); connections.resetForTests() }
    }

    @Test fun `one that has only just ended waits in the background, as the provider isn't ready`() = runTest {
        val h = watching(1)
        val justOver = past.copy(startMs = System.currentTimeMillis() - hour, stopMs = System.currentTimeMillis() - 60_000)
        try {
            assertFalse(h.viewModel.recordPast(archived, justOver))
            verify(exactly = 1) { h.scheduler.add(archived, justOver) }
            verify(exactly = 0) { h.playback.stop() }
        } finally { h.store.clear(); connections.resetForTests() }
    }

    @Test fun `canceling deletes the download and brings back what was playing, leaving full screen doesn't`() = runTest {
        for (leave in listOf(false, true)) {
            val h = watching(1)
            every { h.recorder.delete("rec9") } answers { h.recordings.value = emptyList() }
            try {
                assertTrue(h.viewModel.recordPast(archived, past))
                advanceTimeBy(1_600); runCurrent()
                h.recordings.value = listOf(saving(com.nuvio.tv.livetv.record.RecordingStatus.RECORDING)); runCurrent()
                h.viewModel.cancelCatchupDownload(); runCurrent()
                verify(exactly = 1) { h.recorder.delete("rec9") }
                assertEquals(com.nuvio.tv.livetv.record.CatchupDownload.State.Stopping, h.viewModel.catchupDownload.value?.state)
                if (leave) h.viewModel.backgroundCatchupDownload()
                advanceTimeBy(10_000); runCurrent()
                assertNull(h.viewModel.catchupDownload.value)
                verify(exactly = if (leave) 0 else 1) { h.playback.play(h.channel, startFullscreen = true) }
            } finally { h.store.clear(); connections.resetForTests() }
        }
    }

    @Test fun `continued in the background, nothing plays when it's saved`() = runTest {
        val h = watching(1)
        try {
            assertTrue(h.viewModel.recordPast(archived, past))
            advanceTimeBy(1_600); runCurrent()
            h.viewModel.backgroundCatchupDownload()
            h.recordings.value = listOf(saving(com.nuvio.tv.livetv.record.RecordingStatus.DONE)); advanceTimeBy(30_000); runCurrent()
            assertNull(h.viewModel.catchupDownload.value)
            verify(exactly = 0) { h.recorder.delete(any()) }
        } finally { h.store.clear(); connections.resetForTests() }
    }

    // ---- times picked first

    private fun times(p: EpgProgram, before: Long = 600_000L) = com.nuvio.tv.livetv.record.PickedTimes("Mine", p.startMs - before, p.stopMs + 600_000L)

    @Test fun `Record asks for the times first, with the show's own to begin with`() = runTest {
        val h = Harness()
        try {
            val now = System.currentTimeMillis()
            val live = EpgProgram(now - hour / 2, now + hour / 2, "Live")
            val later = EpgProgram(now + hour, now + 2 * hour, "Later")
            fun ask(ch: LiveChannel, p: EpgProgram) = h.viewModel.run { askToRecord(ch, p); timesRequest.value.also { closeTimes() } }
            assertEquals("SAVE" to past.startMs, ask(archived, past)!!.let { it.kind.name to it.startMs })
            assertEquals("SAVE", ask(archived, live)!!.kind.name)
            assertEquals("SCHEDULE", ask(archived, later)!!.kind.name)
            assertEquals("SCHEDULE", ask(h.channel, later)!!.kind.name)
            h.programs.value = mapOf(h.channel.key to listOf(live))
            ask(h.channel, live)!!.let { assertEquals("NOW" to live.stopMs, it.kind.name to it.stopMs) }
            verify(exactly = 0) { h.scheduler.add(any(), any(), any(), any()) }
            // Set already: canceled without asking.
            every { h.scheduler.isScheduled(any(), later) } returns true
            assertNull(ask(archived, later))
            verify(exactly = 1) { h.scheduler.cancel(archived.key, later.startMs) }
        } finally { h.store.clear() }
    }

    @Test fun `a show to come is set with the times picked, or as a repeat`() = runTest {
        val h = Harness()
        val now = System.currentTimeMillis()
        val later = EpgProgram(now + hour, now + 2 * hour, "Later")
        try {
            h.viewModel.askToRecord(archived, later)
            h.viewModel.scheduleAt(h.viewModel.timesRequest.value!!, times(later), emptySet())
            verify(exactly = 1) { h.scheduler.add(archived, later, null, times(later)) }
            assertNull(h.viewModel.timesRequest.value)
            h.viewModel.askToRecord(archived, later)
            h.viewModel.scheduleAt(h.viewModel.timesRequest.value!!, times(later), setOf(2))
            verify(exactly = 1) { h.scheduler.addManual(archived, "Mine", later.startMs - 600_000L, later.stopMs + 600_000L, setOf(2)) }
        } finally { h.store.clear() }
    }

    @Test fun `recording from now stops at the end picked, under the name picked`() = runTest {
        val h = Harness()
        h.settings.value = LiveTvSettings(recordPostMinutes = 2)
        try {
            until { h.viewModel.settings.value.recordPostMinutes == 2 }
            h.viewModel.askToRecordNow(h.channel)
            val request = h.viewModel.timesRequest.value!!
            assertEquals("No listing: an hour", hour, request.stopMs - request.startMs)
            h.viewModel.startTimes(request, com.nuvio.tv.livetv.record.PickedTimes("Mine", request.startMs, request.stopMs + hour))
            until { runCatching { coVerify { h.recorder.start(channel = h.channel, url = any(), title = "Mine", episode = any(), description = any(),
                programStartMs = any(), programStopMs = any(), stopAtMs = request.stopMs + hour + 120_000L, startDelayMs = any(), preparedStorage = h.storage) } }.isSuccess }
        } finally { h.store.clear() }
    }

    @Test fun `a past show with other times stops the player just the same, and its download is found`() = runTest {
        val h = watching(1)
        var started = 0
        try {
            h.viewModel.askToRecord(archived, past) { started++ }
            h.viewModel.startTimes(h.viewModel.timesRequest.value!!, times(past))
            assertEquals(1, started)
            advanceTimeBy(1_600); runCurrent()
            verify(exactly = 1) { h.scheduler.add(archived, past, null, times(past)) }
            val running = saving(com.nuvio.tv.livetv.record.RecordingStatus.RECORDING)
            h.recordings.value = listOf(running); runCurrent()
            assertEquals(com.nuvio.tv.livetv.record.CatchupDownload.State.Running(running), h.viewModel.catchupDownload.value?.state)
            assertEquals("Mine", h.viewModel.catchupDownload.value?.title)
        } finally { h.store.clear(); connections.resetForTests() }
    }

    @Test fun `record between, away from the show, is found by its own start`() = runTest {
        val h = watching(1)
        try {
            h.viewModel.askBetween(archived, past, play = false) { }
            val picked = com.nuvio.tv.livetv.record.PickedTimes("Mine", past.stopMs + 60_000L, past.stopMs + hour)
            h.viewModel.startTimes(h.viewModel.timesRequest.value!!, picked)
            assertEquals(picked.startMs, h.viewModel.catchupDownload.value?.startMs)
        } finally { h.store.clear(); connections.resetForTests() }
    }

    @Test fun `play between plays that stretch, then goes back to live`() = runTest {
        val h = watching(2)
        val player = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
        every { h.playback.player } returns player
        every { h.playback.archiveOffsetMs(any()) } returns null
        every { player.playbackState } returns androidx.media3.common.Player.STATE_READY
        var started = 0
        // The link's own whole minutes: a round start keeps the sums below plain.
        val from = past.startMs - Math.floorMod(past.startMs, 60_000L)
        val picked = com.nuvio.tv.livetv.record.PickedTimes("Mine", from, from + 20 * 60_000L)
        try {
            h.viewModel.askBetween(archived.copy(url = "https://example.invalid/channel"), past, play = true) { started++ }
            val request = h.viewModel.timesRequest.value!!
            h.viewModel.startTimes(request.copy(channel = archived.copy(url = "http://example.invalid/x.m3u8", catchup = com.nuvio.tv.livetv.model.CatchupInfo("append", "?utc={utc}&lutc={lutc}", 7))), picked)
            assertEquals(1, started)
            val session = h.viewModel.catchup.value!!
            assertEquals(listOf<Any>("Mine", picked.startMs, picked.stopMs), session.program.run { listOf(title, startMs, stopMs) })
            every { player.currentPosition } returns 19 * 60_000L
            h.viewModel.followCatchup()
            assertEquals("Still inside it", session, h.viewModel.catchup.value)
            every { player.currentPosition } returns 20 * 60_000L + 500L
            h.viewModel.followCatchup()
            assertNull(h.viewModel.catchup.value)
            verify(exactly = 1) { h.playback.play(session.channel) }
        } finally { h.store.clear(); connections.resetForTests() }
    }

    // ---- Recording has priority

    @Test fun `recording another channel takes the last connection, only when recording has priority`() = runTest {
        for (priority in listOf(true, false)) {
            val h = watching(1)
            connections.recordingFirst = priority
            com.nuvio.tv.livetv.record.RecordingPriority.stopPlayer = { h.playback.stop() }
            val other = h.channel.copy(key = "b", name = "Other")
            try {
                h.viewModel.startRecording(other, null, h.messages::add)
                until { h.messages.size == 2 }
                verify(exactly = if (priority) 1 else 0) { h.playback.stop() }
                verify(exactly = 1) { h.recorder.start(channel = other, url = any(), title = any(), episode = any(), description = any(), programStartMs = any(), programStopMs = any(),
                    stopAtMs = any(), startDelayMs = if (priority) 1_500L else 0L, preparedStorage = h.storage) }
            } finally { com.nuvio.tv.livetv.record.RecordingPriority.stopPlayer = null; h.store.clear(); connections.resetForTests() }
        }
    }

    @Test fun `interrupted, it goes over to the recording, or back to what was on`() = runTest {
        val h = watching(1)
        val state = MutableStateFlow(LivePlaybackState(channelKey = "a"))
        every { h.playback.state } returns state
        val other = h.channel.copy(key = "b", name = "Other")
        try {
            val was = h.viewModel.onInterrupted()!!
            was.bringBack()
            verify(exactly = 0) { h.playback.play(any(), startFullscreen = any()) }
            state.value = LivePlaybackState()
            was.watch(other)
            verify(exactly = 1) { h.playback.play(other, startFullscreen = false) }
            was.bringBack()
            verify(exactly = 1) { h.playback.play(h.channel, startFullscreen = false) }
            // Something else was opened meanwhile, or Live TV was left: nothing starts.
            state.value = LivePlaybackState(channelKey = "c")
            was.watch(other)
            state.value = LivePlaybackState()
            every { h.playback.onScreen } returns false
            was.watch(other)
            verify(exactly = 1) { h.playback.play(other, startFullscreen = false) }
        } finally { h.store.clear(); connections.resetForTests() }
    }

    @Test fun `interrupted by a download in full screen, it shows how far that is and plays it`() = runTest {
        val h = watching(1)
        every { h.playback.state } returns MutableStateFlow(LivePlaybackState())
        LiveTvFullscreen.active.value = true
        try {
            val was = h.viewModel.onInterrupted()!!
            val running = saving(com.nuvio.tv.livetv.record.RecordingStatus.RECORDING)
            h.recordings.value = listOf(running)
            was.follow(com.nuvio.tv.livetv.record.CatchupDownload("Drama", "Channel", "a", past.startMs, "Playlist"))
            runCurrent()
            assertEquals(com.nuvio.tv.livetv.record.CatchupDownload.State.Running(running), h.viewModel.catchupDownload.value?.state)
            h.recordings.value = listOf(saving(com.nuvio.tv.livetv.record.RecordingStatus.DONE)); runCurrent()
            assertEquals(com.nuvio.tv.livetv.record.CatchupDownload.State.Saved("rec9", null), h.viewModel.catchupDownload.value?.state)
        } finally { LiveTvFullscreen.active.value = false; h.store.clear(); connections.resetForTests() }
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
        val scheduler = mockk<LiveTvRecordingScheduler>(relaxed = true)
        val schedules = MutableStateFlow<List<com.nuvio.tv.livetv.record.RecordingSchedule>>(emptyList())
        val recordings = MutableStateFlow<List<LiveTvRecording>>(emptyList())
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
                every { modernSidebarGlass } returns MutableStateFlow(com.nuvio.tv.domain.model.SidebarGlass.NONE)
            }
            every { scheduler.schedules } returns schedules
            every { scheduler.series } returns MutableStateFlow(emptyList())
            every { playback.state } returns MutableStateFlow(LivePlaybackState(channelKey = channel.key))
            every { playback.sleepAtMs } returns MutableStateFlow(null)
            every { playback.onScreen } returns true
            every { playback.playingChannel } returns channel
            every { playback.liveUrlFor(channel) } returns channel.url
            val recordingContext = mockk<android.content.Context>(relaxed = true)
            every { recordingContext.getString(any(), *anyVararg()) } answers {
                // Keep the reported storage error in the result regardless of locale.
                secondArg<Array<out Any>>().joinToString(" ")
            }
            every { recorder.appContext } returns recordingContext
            every { recorder.recordings } returns recordings; every { recorder.openRecordings } returns recordings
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
            val hooks = mockk<com.nuvio.tv.livetv.player.LiveTvPlayerHooks>(relaxed = true) {
                every { catchupForms } returns java.util.concurrent.ConcurrentHashMap()
            }
            viewModel = LiveTvViewModel(repository, prefs, playback, LiveTvSession(repository, prefs), channels, mockk(relaxed = true),
                mockk(relaxed = true), layout, mockk(relaxed = true), recorder, scheduler, mockk(relaxed = true), sports, hooks, mockk(relaxed = true))
            store.put("recording", viewModel)
        }
    }
}
