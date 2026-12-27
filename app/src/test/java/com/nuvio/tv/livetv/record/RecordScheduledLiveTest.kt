package com.nuvio.tv.livetv.record

import android.content.Context
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.LiveTvRepository
import com.nuvio.tv.livetv.model.CatchupInfo
import com.nuvio.tv.livetv.model.EpgProgram
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.LiveTvSettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** "Record scheduled shows live": when a show set to record starts, on a channel with catch-up. */
class RecordScheduledLiveTest {
    @get:Rule val files = TemporaryFolder()
    private val context = mockk<Context>()
    private val prefs = mockk<LiveTvPreferences>()
    private val repository = mockk<LiveTvRepository>(relaxed = true)
    private val recorder = mockk<LiveTvRecorder>(relaxed = true)
    private val settings = MutableStateFlow(LiveTvSettings())
    private val channel = LiveChannel("1", "p", "Playlist", "Channel", null, null, null, "g", "Group", 1, "https://example.invalid/live.ts", catchup = CatchupInfo("default", null, 7))
    private val min = 60_000L
    private val now = System.currentTimeMillis()
    private val later = EpgProgram(now + 60 * min, now + 90 * min, "Drama")

    private val scheduler by lazy {
        every { context.filesDir } returns files.root
        every { context.getString(any(), *anyVararg()) } returns "Recording status"
        every { context.getString(any()) } returns "Recording status"
        every { context.getSystemService(any<String>()) } returns null
        coEvery { prefs.currentSettings() } answers { settings.value }
        every { prefs.settings } returns settings
        every { prefs.playlists } returns MutableStateFlow(emptyList())
        every { repository.channels } returns MutableStateFlow(listOf(channel))
        every { repository.guideContentChanges } returns MutableSharedFlow()
        every { recorder.recordings } returns MutableStateFlow(emptyList())
        coEvery { repository.recordingProgramDetails(any(), any()) } returns null
        coEvery { repository.upcomingListings(any(), any()) } returns emptyList()
        LiveTvRecordingScheduler(context, recorder, repository, prefs).also { it.start() }
    }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!done()) { if (System.nanoTime() > end) fail("$what: ${scheduler.schedules.value}"); Thread.sleep(10) }
    }
    /** The setting as [on], once the scheduler has it: the extra time after a show goes with it. */
    private fun live(on: Boolean) {
        val post = if (on) 7 else 9
        settings.value = LiveTvSettings(recordScheduledLive = on, recordPostMinutes = post)
        until("settings") { scheduler.padding().second == post * min }
        Thread.sleep(50)
    }
    private fun set(p: EpgProgram, times: PickedTimes? = null): RecordingSchedule {
        val before = scheduler.schedules.value.map { it.id }
        scheduler.add(channel, p, times = times)
        until("set") { scheduler.schedules.value.any { it.id !in before } }
        return scheduler.schedules.value.first { it.id !in before }
    }

    @Test fun `off, a show to come waits for catch-up`() {
        live(false)
        val s = set(later)
        assertTrue(s.useCatchup)
        assertEquals(later.stopMs + LiveTvRecordingScheduler.CATCHUP_DELAY_MS, scheduler.startsAt(s))
    }

    @Test fun `on, it starts at its own time, also with times picked for it`() {
        live(true)
        val s = set(later)
        assertFalse(s.useCatchup)
        assertEquals(later.startMs - s.pre, scheduler.startsAt(s))
        val other = EpgProgram(now + 200 * min, now + 230 * min, "Film")
        val picked = set(other, PickedTimes("Film", other.startMs - 5 * min, other.stopMs))
        assertFalse(picked.useCatchup)
        assertEquals(other.startMs - 5 * min - picked.pre, scheduler.startsAt(picked))
    }

    @Test fun `on, one that's on now or over still comes whole from catch-up`() {
        live(true)
        assertTrue(set(EpgProgram(now - 10 * min, now + 50 * min, "News")).useCatchup)
    }

    @Test fun `on, one set before for catch-up records live once it's changed`() {
        live(false)
        val s = set(later)
        live(true)
        assertTrue("Untouched, it stays as it was set", scheduler.schedules.value.single().useCatchup)
        scheduler.change(s.id, s.title, s.startMs + 5 * min, s.stopMs)
        until("changed") { scheduler.schedules.value.single().startMs == s.startMs + 5 * min }
        assertFalse(scheduler.schedules.value.single().useCatchup)
    }
}
