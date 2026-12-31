package com.nuvio.tv.livetv.web

import android.app.Application
import android.net.Uri
import com.nuvio.tv.livetv.calendar.CalendarRepository
import com.nuvio.tv.livetv.data.*
import com.nuvio.tv.livetv.model.*
import com.nuvio.tv.livetv.player.LiveTvPlayerHooks
import com.nuvio.tv.livetv.record.*
import com.nuvio.tv.livetv.sports.SportsLaunch
import com.nuvio.tv.livetv.ui.LiveTvFullscreen
import io.mockk.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A channel's guide on the web view's page, and what can be done with its shows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class WebGuideTest {
    private val now = System.currentTimeMillis()
    private val hour = 3_600_000L
    private fun channel(key: String, group: String = "News", catchup: Boolean = true) =
        LiveChannel(key, "s", "S", "Channel $key", null, null, null, group, group, 1, "http://x/$key", catchup = if (catchup) CatchupInfo("xc", null, 2) else null)
    private val channels = listOf(channel("a"), channel("b", catchup = false), channel("x", "Adults"))
    private val copy = channel("copy").copy(sourceId = "t")
    private val old = EpgProgram(now - 5 * hour, now - 4 * hour, "Old show", "About it", episode = "S01E07")
    private val before = EpgProgram(now - 4 * hour, now - hour, "Match")
    private val on = EpgProgram(now - hour, now + hour, "News", "All of it")
    private val next = EpgProgram(now + hour, now + 2 * hour, "Film")
    private val hidden = EpgProgram(now + 2 * hour, now + 3 * hour, "No information")
    private val shows = listOf(old, before, on, next, hidden)
    private val user = MutableStateFlow(LiveUserState())
    private val settings = LiveTvSettings(parentalPin = "1234", lockAdultContent = true)
    private var shift = 0
    private val prefs = mockk<LiveTvPreferences>(relaxed = true) { coEvery { currentSettings() } answers { this@WebGuideTest.settings.copy(epgOffsetMinutes = shift) }; every { userState } returns user
        every { playlists } returns MutableStateFlow(listOf(PlaylistSource("s", "8k", "http://s"), PlaylistSource("t", "Mega", "http://t"))) }
    private val repository = mockk<LiveTvRepository>(relaxed = true) {
        coEvery { listingsBetween(any(), any(), any()) } answers { val (from, to) = secondArg<Long>() to thirdArg<Long>(); shows.filter { it.stopMs > from && it.startMs < to } }
        coEvery { programDetails(any(), any()) } returns null
    }
    private val store = mockk<LiveTvChannelStore>(relaxed = true) { every { displayedChannel(any()) } answers { channels.firstOrNull { it.key == firstArg<String>() } } }
    private val recordings = MutableStateFlow(emptyList<LiveTvRecording>())
    private val recorder = mockk<LiveTvRecorder>(relaxed = true) { every { recordings } returns this@WebGuideTest.recordings; every { catchupBusy(any()) } returns false }
    private val schedules = MutableStateFlow(emptyList<RecordingSchedule>())
    private val scheduler = mockk<LiveTvRecordingScheduler>(relaxed = true) { every { schedules } returns this@WebGuideTest.schedules; every { isScheduled(any(), any()) } returns false; every { add(any(), any(), any(), any()) } returns "Saving" }
    private val hooks = mockk<LiveTvPlayerHooks> { every { backupCandidates(any()) } returns listOf(channels[0], copy, channels[2]) }
    private val calendar = mockk<CalendarRepository> { every { settings } returns MutableStateFlow(LiveTvSettings()); every { knownLiveTitle(any(), any()) } returns (null to true) }
    private val titles = mockk<LiveTvPosterResolver> { coEvery { titleFor(any(), any(), any(), any()) } returns null }
    private val live = mockk<WebLiveTv> { coEvery { open(any()) } returns true }
    private val context = spyk<android.content.Context>(RuntimeEnvironment.getApplication()) { every { getString(any()) } answers { "t${firstArg<Int>()}" }; every { getString(any(), *anyVararg()) } answers { "t${firstArg<Int>()}" } }
    private val web = WebGuide(context, repository, store, prefs, recorder, scheduler, hooks, calendar, titles, live)

    @Before fun main() { Dispatchers.setMain(UnconfinedTestDispatcher()); mockkObject(WebScreen); coEvery { WebScreen.inFront() } returns true }
    @After fun noMain() { LiveTvFullscreen.active.value = false; SportsLaunch.takeCatchup(); unmockkAll(); Dispatchers.resetMain() }

    private fun JSONObject.list(name: String) = getJSONArray(name).let { a -> (0 until a.length()).map(a::getJSONObject) }
    private fun options(o: JSONObject) = o.list("options").map { it.getString("do") }
    private fun refused(what: suspend () -> Unit) = assertTrue(runCatching { runBlocking { what() } }.exceptionOrNull() is WebRemote.Refused)
    private suspend fun act(p: EpgProgram, what: String, from: Long = p.startMs, to: Long = p.stopMs, title: String = "", days: Set<Int> = emptySet(), key: String = "a") = web.act(key, p.startMs, what, title, from, to, days)

    @Test fun `with catch-up the guide goes back, without it begins with what's on`() = runBlocking {
        val a = web.channelShows("a").list("shows")
        assertEquals(listOf("Old show", "Match", "News", "Film"), a.map { it.getString("title") }); assertEquals(listOf(true, true, false, false), a.map { it.optBoolean("replay") })
        assertEquals("Only what's on now brings its description", listOf(false, false, true, false), a.map { it.has("description") })
        assertEquals(listOf("News", "Film"), web.channelShows("b").list("shows").map { it.getString("title") })
        refused { web.channelShows("x") }; refused { web.channelShows("none") }
    }

    @Test fun `the time shift of the settings counts here too`() = runBlocking {
        shift = 60
        val film = web.channelShows("a").list("shows").single { it.getString("title") == "Film" }
        assertEquals(next.startMs + hour, film.getLong("start")); assertEquals("Film", web.show("a", next.startMs + hour).getString("title"))
        coVerify { repository.listingsBetween("a", next.startMs, next.startMs + 1) }
    }

    @Test fun `the marks say what's set, recorded and asked to be reminded of`() = runBlocking {
        schedules.value = listOf(mockk(relaxed = true) { every { channel.key } returns "a"; every { listedStartMs } returns next.startMs })
        recordings.value = listOf(mockk(relaxed = true) { every { channelKey } returns "a"; every { programStartMs } returns old.startMs; every { status } returns RecordingStatus.DONE; every { isRecording } returns false })
        val marks = web.channelShows("a").list("shows").associate { it.getString("title") to it.optString("mark") }
        assertEquals(mapOf("Old show" to "recorded", "Match" to "", "News" to "", "Film" to "scheduled"), marks)
        schedules.value = emptyList(); user.value = LiveUserState(reminders = listOf(Reminder("a", "A", "Film", next.startMs)))
        assertEquals("reminder", web.channelShows("a").list("shows").last().getString("mark"))
        assertTrue("unremind" in options(web.show("a", next.startMs)))
    }

    @Test fun `each show has the options of the TV's list`() = runBlocking {
        assertEquals(listOf("play", "record", "playbetween", "recordbetween"), options(web.show("a", old.startMs)))
        assertEquals(listOf("watch", "record", "copies"), options(web.show("a", on.startMs)))
        assertEquals("Its own and locked ones aren't copies", listOf("copy"), web.show("a", on.startMs).list("options")[2].list("copies").map { it.getString("key") })
        assertEquals(listOf("find", "record", "remind", "watch"), options(web.show("a", next.startMs)))
        every { scheduler.isScheduled("a", any()) } returns true; assertTrue("cancel" in options(web.show("a", next.startMs)))
        assertEquals("Without catch-up there's nothing to do with it", emptyList<String>(), options(web.show("b", old.startMs)))
        recordings.value = listOf(mockk(relaxed = true) { every { id } returns "r1"; every { channelKey } returns "a"; every { programStartMs } returns old.startMs; every { status } returns RecordingStatus.RECORDING; every { isRecording } returns true })
        web.show("a", old.startMs).list("options")[1].let { assertEquals("stop", it.getString("do")); assertEquals("r1", it.getString("id")) }
        refused { web.show("a", 5L) }; refused { web.show("x", on.startMs) }
    }

    @Test fun `a past show plays in full screen as it is, and opens Live TV from anywhere else`() = runBlocking {
        LiveTvFullscreen.active.value = true; every { hooks.replayFromWeb(any(), any(), any()) } returns true
        act(old, "play"); verify { hooks.replayFromWeb(channels[0], old, false) }; coVerify(exactly = 0) { live.open(any()) }
        act(old, "playbetween", old.startMs + 60_000, old.stopMs + 60_000, "A part")
        verify { hooks.replayFromWeb(channels[0], match { it.startMs == old.startMs + 60_000 && it.stopMs == old.stopMs + 60_000 && it.title == "A part" }, true) }
        LiveTvFullscreen.active.value = false; act(old, "play")
        val link = slot<Uri>(); coVerify { live.open(capture(link)) }; assertEquals("nuvio://livetv/replay/now", link.captured.toString())
        assertEquals(SportsLaunch.Catchup("a", old), SportsLaunch.takeCatchup())
        coEvery { live.open(any()) } returns false; refused { act(old, "play") }; assertFalse("Nothing is left waiting", SportsLaunch.catchupWaiting)
        refused { act(next, "play") }; refused { act(old, "play", key = "b") }
    }

    @Test fun `only what the provider still has can be picked`() = runBlocking {
        refused { act(before, "playbetween", now - 3 * 24 * hour, now - 3 * 24 * hour + hour) }; refused { act(before, "playbetween", now - hour, now + hour) }
        refused { act(before, "recordbetween", now - hour, now - 2 * hour) }; refused { act(before, "record", now - 20 * hour, now - hour) }
        verify(exactly = 0) { scheduler.add(any(), any(), any(), any()) }
    }

    @Test fun `recording goes to the scheduler, with the times picked`() = runBlocking {
        assertEquals("Saving", act(next, "record", next.startMs - 300_000, next.stopMs + 600_000)); verify { scheduler.add(channels[0], next, null, PickedTimes("Film", next.startMs - 300_000, next.stopMs + 600_000)) }
        every { scheduler.addManual(any(), any(), any(), any(), any()) } returns "Weekly"
        assertEquals("Weekly", act(next, "record", title = "My film", days = setOf(2))); verify { scheduler.addManual(channels[0], "My film", next.startMs, next.stopMs, setOf(2)) }
        assertEquals("Saving", act(old, "record")); verify { scheduler.add(channels[0], old, null, PickedTimes("Old show", old.startMs, old.stopMs)) }
        refused { act(next, "record", days = setOf(9)) }
        act(next, "cancel"); verify { scheduler.cancel("a", next.startMs) }
        act(next, "remind"); coVerify { prefs.addReminder(Reminder("a", "Channel a", "Film", next.startMs)) }
    }

    private fun running(base: String = "a", began: Long = on.startMs) = LiveTvRecording(id = "r1", channelKey = base, channelName = "A", channelLogo = null, title = "News", episode = null,
        startedAtMs = now - 60_000, stopAtMs = on.stopMs + 300_000, programStartMs = began, status = RecordingStatus.RECORDING, dir = "/r/1")

    @Test fun `what's on now is recorded by the TV's screen, to the end picked and the extra minutes`() = runBlocking {
        every { hooks.recordFromWeb(any(), any(), any(), any(), any()) } answers { lastArg<(String) -> Unit>().let { it("Starting"); recordings.value = listOf(running()); it("Until ten") }; true }
        assertEquals("Until ten", act(on, "record", title = "My news", to = on.stopMs + 600_000))
        verify { hooks.recordFromWeb(channels[0], match { it.title == "News" }, "My news", on.stopMs + 600_000 + settings.recordPostMinutes * 60_000L, any()) }
        refused { act(on, "record") }; verify(exactly = 0) { recorder.start(any(), any(), any(), any(), any(), any(), any(), any()) }
        recordings.value = emptyList(); refused { act(on, "record", to = now + 30_000) }; refused { act(on, "record", to = on.stopMs + 9 * hour) }
        every { hooks.recordFromWeb(any(), any(), any(), any(), any()) } answers { lastArg<(String) -> Unit>().let { it("Starting"); it("No connection left") }; true }
        assertEquals("No connection left", runCatching { act(on, "record") }.exceptionOrNull()?.message)
    }

    @Test fun `without a Live TV screen it's recorded all the same, also on a channel without a guide`() = runBlocking {
        every { hooks.recordFromWeb(any(), any(), any(), any(), any()) } returns false
        every { recorder.start(any(), any(), any(), any(), any(), any(), any(), any()) } returns running()
        act(on, "record"); verify { recorder.start(channels[0], "http://x/a", "News", null, "All of it", on.startMs, on.stopMs, on.stopMs + settings.recordPostMinutes * 60_000L) }
        coEvery { repository.listingsBetween(any(), any(), any()) } returns emptyList()
        web.recordNow("b", " ", now + hour); verify { recorder.start(channels[1], "http://x/b", "Channel b", null, null, 0L, 0L, now + hour + settings.recordPostMinutes * 60_000L) }
        every { recorder.start(any(), any(), any(), any(), any(), any(), any(), any()) } returns running().copy(status = RecordingStatus.FAILED, problem = "Full")
        assertEquals("Full", runCatching { web.recordNow("b", "", now + hour) }.exceptionOrNull()?.message); refused { web.recordNow("x", "", now + hour) }
    }

    @Test fun `while it records it can be stopped, or end at another time`() = runBlocking {
        // Recorded before, and again now: the one that's running counts.
        recordings.value = listOf(running().copy(id = "r0", status = RecordingStatus.DONE), running())
        val o = web.show("a", on.startMs).list("options"); assertEquals(listOf("watch", "stop", "end", "copies"), o.map { it.getString("do") })
        assertEquals("r1", o[1].getString("id")); assertEquals(on.stopMs + 300_000, o[2].getLong("stop")); assertFalse(o[2].getBoolean("untilStopped"))
        val g = web.channelShows("a"); assertEquals("r1", g.getJSONObject("running").getString("id")); assertEquals("recording", g.list("shows")[2].getString("mark"))
        // Begun with the show before, and going on.
        recordings.value = listOf(running(began = before.startMs)); assertEquals("recording", web.channelShows("a").list("shows")[2].getString("mark")); assertTrue("stop" in options(web.show("a", on.startMs)))
        recordings.value = listOf(running().copy(fromCatchup = true)); assertTrue("record" in options(web.show("a", on.startMs))); assertFalse(web.channelShows("a").has("running"))
    }

    @Test fun `without a connection free, the TV makes room only for what it plays itself`() = runBlocking {
        mockkObject(ProviderConnections)
        val denied = mockk<ProviderConnections.Denied>(relaxed = true)
        every { ProviderConnections.check(any(), any(), any()) } returns denied; every { ProviderConnections.message(any(), any()) } returns "All in use"
        LiveTvFullscreen.active.value = true; every { hooks.savePastFromWeb(any(), any(), any()) } returns true
        refused { act(old, "record") }; verify(exactly = 0) { hooks.savePastFromWeb(any(), any(), any()) }
        every { ProviderConnections.check(any(), any(), ProviderConnections.PLAYER) } returns null
        assertNotNull(act(old, "record")); verify { hooks.savePastFromWeb(channels[0], old, PickedTimes("Old show", old.startMs, old.stopMs)) }
        LiveTvFullscreen.active.value = false; refused { act(old, "record") }
        verify(exactly = 0) { scheduler.add(any(), any(), any(), any()) }
    }

    @Test fun `find opens the title when it's clear, else the search`() = runBlocking {
        val link = mutableListOf<Uri>(); coEvery { live.open(capture(link)) } returns true
        act(next, "find"); assertEquals(listOf("search", "Film"), link.last().pathSegments)
        coEvery { titles.titleFor(any(), any(), any(), any()) } returns LiveTvPosterResolver.Hit(mockk(relaxed = true) { every { id } returns "tt1"; every { rawType } returns "series" }, "http://addon", "series")
        act(next, "find"); assertEquals(listOf("title", "tt1"), link.last().pathSegments); assertEquals("series", link.last().getQueryParameter("type"))
    }
}
