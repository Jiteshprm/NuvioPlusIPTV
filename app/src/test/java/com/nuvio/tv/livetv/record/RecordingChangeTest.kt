package com.nuvio.tv.livetv.record

import android.content.Context
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.LiveTvRepository
import com.nuvio.tv.livetv.model.EpgProgram
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.stalker.StalkerStreamRef
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.util.Calendar
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Changing a recording that's set to record: its times and name, one airing or all of a repeating one. */
class RecordingChangeTest {
    @get:Rule val files = TemporaryFolder()
    private val context = mockk<Context>()
    private val prefs = mockk<LiveTvPreferences>()
    private val repository = mockk<LiveTvRepository>()
    private val recorder = mockk<LiveTvRecorder>(relaxed = true)
    private val channel = LiveChannel("1", "p", "Playlist", "Channel", null, null, null, "g", "Group", 1, "https://example.invalid/live.ts")
    private val min = 60_000L
    private val hour = 60 * min
    /** Tomorrow at 20:00, so nothing here is on now. */
    private val start = at(1, 20, 0)
    private val stop = start + hour

    private fun at(days: Int, h: Int, m: Int) = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, days)
        set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private val scheduler by lazy {
        every { context.filesDir } returns files.root
        every { context.getString(any(), *anyVararg()) } returns "Recording status"
        every { context.getString(any()) } returns "Recording status"
        every { context.getSystemService(Context.ALARM_SERVICE) } returns null
        coEvery { prefs.currentSettings() } returns LiveTvSettings()
        every { repository.channels } returns MutableStateFlow(listOf(channel))
        every { recorder.recordings } returns MutableStateFlow(emptyList())
        coEvery { repository.recordingProgramDetails(any(), any()) } returns null
        coEvery { repository.upcomingListings(any(), any()) } returns emptyList()
        LiveTvRecordingScheduler(context, recorder, repository, prefs)
    }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!done()) { if (System.nanoTime() > end) fail("$what: ${scheduler.schedules.value}"); Thread.sleep(10) }
    }
    private fun saved() = JSONObject(File(files.root, "livetv/recording_schedules.json").readText()).getJSONArray("schedules").let { a ->
        (0 until a.length()).map { RecordingSchedule.fromJson(a.getJSONObject(it)) }
    }
    private fun set(program: EpgProgram = EpgProgram(start, stop, "Drama", "Synopsis.", episode = "S01E07")): RecordingSchedule {
        scheduler.add(channel, program)
        until("set") { scheduler.schedules.value.isNotEmpty() }
        return scheduler.schedules.value.single()
    }

    // ---- the times

    @Test fun `the screen opens on the recording's own times and gives them back untouched`() {
        val odd = RecordingChange("Drama", start + 20_000, start + 65 * min + 40_000)
        assertEquals(20 * 60, odd.minuteOfDay)
        assertEquals(65, odd.lengthMin)
        assertEquals(1, odd.dayOffset(System.currentTimeMillis()))
        assertEquals(-1, RecordingChange("Drama", at(-1, 23, 50), at(0, 1, 0)).dayOffset(at(0, 0, 10)))
        assertEquals(odd.startMs to odd.stopMs, odd.times(start, 65))
        assertEquals(start + 5 * min to start + 5 * min + odd.stopMs - odd.startMs, odd.times(start + 5 * min, 65))
        assertEquals(odd.startMs to odd.startMs + 90 * min, odd.times(start, 90))
    }

    @Test fun `steps go to round minutes`() {
        assertEquals(65, RecordingChange.step(63, 1)); assertEquals(60, RecordingChange.step(63, -1))
        assertEquals(70, RecordingChange.step(65, 1)); assertEquals(60, RecordingChange.step(65, -1))
        assertEquals(-5, RecordingChange.step(0, -1))
    }

    @Test fun `repeat opens on the days it has`() {
        fun choice(vararg d: Int) = RecordingChange("Drama", start, stop, d.toSet()).repeatChoice
        assertEquals(listOf(0, 1, 2, 3, 4), listOf(choice(), choice(1, 2, 3, 4, 5, 6, 7), choice(2, 3, 4, 5, 6), choice(1, 7), choice(2, 4)))
    }

    @Test fun `a recording keeps its show while it overlaps it, and its times survive a restart`() {
        val s = RecordingSchedule("s1", ChannelSnapshot.of(channel), "Drama", "S01E07", "Synopsis.", start, stop, true, seriesId = "r1", attempts = 2, nextTryMs = 5, guideStartMs = start)
        val later = s.changedTo("Drama", start + 30 * min, stop + hour)
        assertEquals(start, later.listedStartMs)
        assertEquals("r1", later.seriesId); assertEquals("S01E07", later.episode); assertTrue(later.useCatchup)
        assertEquals(0, later.attempts); assertEquals(0L, later.nextTryMs)
        assertEquals(later, RecordingSchedule.fromJson(JSONObject(later.toJson().toString())))
        // It's still the 20:00 show it is measured against, not the times it had last.
        assertNull(later.changedTo("Drama", stop + 10 * min, stop + 2 * hour).seriesId)
        assertEquals(s.copy(attempts = 0, nextTryMs = 0), later.changedTo("Drama", start, stop))
        assertEquals("Drama", s.changedTo("  ", start, stop).title)
        assertNull(s.changedTo("Mine", start, stop).listingStartMs)

        val away = s.changedTo("Mine", start + 5 * hour, stop + 5 * hour)
        assertEquals(start + 5 * hour, away.listedStartMs)
        assertEquals(listOf<Any?>(null, null, null, null), listOf(away.seriesId, away.episode, away.description, away.guideStartMs))
    }

    @Test fun `a portal's archive can't be cut, so other times are recorded live`() {
        val portal = ChannelSnapshot.of(channel).copy(stalkerRef = mockk<StalkerStreamRef>())
        val s = RecordingSchedule("s1", portal, "Drama", null, null, start, stop, true, providerProgramId = "9")
        assertTrue(s.changedTo("Renamed", start, stop).useCatchup)
        assertFalse(s.changedTo("Drama", start + 10 * min, stop).useCatchup)
    }

    // ---- the scheduler

    @Test fun `changing a recording moves it, and the guide still shows its show as set`() {
        val s = set()
        scheduler.change(s.id, "My drama", start - 10 * min, stop + 20 * min)
        until("changed") { scheduler.schedules.value.single().startMs == start - 10 * min }
        val changed = scheduler.schedules.value.single()
        assertEquals(s.id, changed.id); assertEquals("My drama", changed.title); assertEquals(stop + 20 * min, changed.stopMs)
        assertEquals(listOf(changed), saved())
        assertTrue(scheduler.isScheduled(channel.key, EpgProgram(start, stop, "Drama")))
        // Cancel in the guide goes by the show.
        scheduler.cancel(channel.key, start)
        until("canceled") { scheduler.schedules.value.isEmpty() }
    }

    @Test fun `a show set with times of its own is saved with them, and the guide still shows it as set`() {
        val archived = channel.copy(catchup = com.nuvio.tv.livetv.model.CatchupInfo("default", null, 7))
        val show = EpgProgram(start, stop, "Drama", "Synopsis.", episode = "S01E07")
        scheduler.add(archived, show, times = PickedTimes("My drama", start - 10 * min, stop + 20 * min))
        until("set") { scheduler.schedules.value.isNotEmpty() }
        val s = scheduler.schedules.value.single()
        assertEquals(listOf("My drama", start - 10 * min, stop + 20 * min, "S01E07"), listOf(s.title, s.startMs, s.stopMs, s.episode))
        assertTrue(s.useCatchup); assertTrue(scheduler.isScheduled(channel.key, show))
        assertEquals(listOf(s), saved())
        // The same show again says so instead of quietly doing nothing.
        scheduler.add(archived, show, times = PickedTimes("Again", start, stop))
        verify(exactly = 1) { context.getString(com.nuvio.tv.R.string.iptv_rec_already_set, "Again") }
        // Times that leave the show altogether are a recording of their own.
        scheduler.add(archived, show, times = PickedTimes("Late", stop + hour, stop + 2 * hour))
        until("two") { scheduler.schedules.value.size == 2 }
        assertEquals(listOf<Any?>(stop + hour, null), scheduler.schedules.value.last().let { listOf(it.listedStartMs, it.episode) })
    }

    @Test fun `a recording that has gone meanwhile isn't set again`() {
        val s = set()
        scheduler.cancel(s.id)
        until("canceled") { scheduler.schedules.value.isEmpty() }
        scheduler.change(s.id, "Drama", start + hour, stop + hour)
        verify(timeout = 5000) { context.getString(com.nuvio.tv.R.string.iptv_change_recording_started) }
        assertTrue(scheduler.schedules.value.isEmpty())
    }

    @Test fun `it can't be moved onto another recording of the channel`() {
        val s = set()
        scheduler.addManual(channel, "Late", start + 3 * hour, stop + 3 * hour)
        until("two") { scheduler.schedules.value.size == 2 }
        scheduler.change(s.id, "Drama", start + 3 * hour, stop + 3 * hour)
        verify(timeout = 5000) { context.getString(com.nuvio.tv.R.string.iptv_rec_already_set, "Drama") }
        assertEquals(listOf(start, start + 3 * hour), scheduler.schedules.value.map { it.startMs })
    }

    @Test fun `a series doesn't set a changed or moved episode again`() {
        val episodes = listOf(EpgProgram(start, stop, "Drama", episode = "S01E07"), EpgProgram(start + 24 * hour, stop + 24 * hour, "Drama", episode = "S01E08"))
        scheduler
        coEvery { repository.upcomingListings(channel.key, 7) } returns episodes
        scheduler.addSeries(channel, episodes[0])
        until("series") { scheduler.schedules.value.size == 2 }
        val (one, two) = scheduler.schedules.value
        scheduler.change(one.id, "Drama", start + 15 * min, stop + 15 * min)
        scheduler.change(two.id, "Drama", start + 34 * hour, stop + 34 * hour)
        until("changed") { scheduler.schedules.value.map { it.startMs } == listOf(start + 15 * min, start + 34 * hour) }
        scheduler.setNewOnly(one.seriesId!!, false) // looks through the guide again
        Thread.sleep(500)
        assertEquals(listOf(one.id, two.id), scheduler.schedules.value.map { it.id })
        assertEquals(listOf(one.seriesId, null), scheduler.schedules.value.map { it.seriesId })
    }

    @Test fun `all of a repeating recording changes together`() {
        scheduler.addManual(channel, "News", start, stop, (1..7).toSet())
        until("repeat") { scheduler.schedules.value.size >= 7 }
        val rule = scheduler.repeats.value.single()
        // One airing on its own first.
        val own = scheduler.schedules.value[2]
        scheduler.change(own.id, "News", own.startMs + 10 * min, own.stopMs)
        until("one changed") { scheduler.schedules.value.any { it.startMs == own.startMs + 10 * min } }
        assertEquals(1, scheduler.schedules.value.count { it.listingStartMs != null })
        assertEquals(rule, scheduler.repeats.value.single())

        scheduler.changeRepeat(rule.id, "Late news", start + 2 * hour, start + 2 * hour + 30 * min, (1..7).toSet())
        until("all changed") { scheduler.schedules.value.all { it.title == "Late news" } }
        assertTrue(scheduler.schedules.value.size >= 7)
        assertTrue(scheduler.schedules.value.all { it.stopMs - it.startMs == 30 * min && it.seriesId == rule.id && it.listingStartMs == null })
        assertEquals(setOf(22), scheduler.schedules.value.map { s -> Calendar.getInstance().apply { timeInMillis = s.startMs }.get(Calendar.HOUR_OF_DAY) }.toSet())
        assertEquals(22 * 60, scheduler.repeats.value.single().minuteOfDay)

        scheduler.changeRepeat(rule.id, "Late news", start, stop, emptySet())
        until("once") { scheduler.repeats.value.isEmpty() }
        val once = scheduler.schedules.value.single()
        assertEquals(listOf<Any?>(start, stop, null), listOf(once.startMs, once.stopMs, once.seriesId))
    }

    @Test fun `a single recording can be made to repeat`() {
        val s = set(EpgProgram(start, stop, "News"))
        scheduler.change(s.id, "News", start, stop, (1..7).toSet())
        until("repeat") { scheduler.repeats.value.size == 1 }
        val id = scheduler.repeats.value.single().id
        assertEquals("m" + s.id, id)
        assertTrue(scheduler.schedules.value.size >= 7 && scheduler.schedules.value.all { it.seriesId == id })
        assertEquals(1, scheduler.schedules.value.count { it.startMs == start })
    }

    @Test fun `it records at the changed times, filed under its show`() {
        val now = System.currentTimeMillis()
        val s = set(EpgProgram(now + 10 * min, now + 70 * min, "Drama", "Synopsis."))
        scheduler.change(s.id, "Drama", now - min, now + 100 * min)
        verify(timeout = 5000) {
            recorder.start(channel, channel.url, "Drama", null, "Synopsis.", now + 10 * min, now + 100 * min, now + 100 * min + s.post,
                onFinished = any(), seriesId = null)
        }
    }
}
