package com.nuvio.tv.livetv.web

import android.app.Application
import android.content.Context
import com.nuvio.tv.livetv.data.LiveTvChannelStore
import com.nuvio.tv.livetv.data.LiveTvPosterResolver
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.TitleMatchFixes
import com.nuvio.tv.livetv.model.*
import com.nuvio.tv.livetv.player.LiveTvPlayerHooks
import com.nuvio.tv.livetv.record.*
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

/** Recordings on the web view's page: what it shows, and what it does and doesn't let through. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class WebRecordingsTest {
    private val now = System.currentTimeMillis()
    private val hour = 3_600_000L
    private fun rec(id: String, title: String, episode: String? = null, status: RecordingStatus = RecordingStatus.DONE, seconds: Double = 3600.0, ago: Long = 30) = LiveTvRecording(
        id = id, channelKey = "c1", channelName = "One", channelLogo = "http://l/1.png", title = title, episode = episode,
        startedAtMs = now - ago * hour, stopAtMs = now - (ago - 1) * hour, status = status, durationSec = seconds, sizeBytes = 1L shl 30, dir = "/r/$id")
    private val channel = LiveChannel("c1", "s", "S", "One", null, null, null, "News", "News", 1, "http://x/1")
    private val locked = channel.copy(key = "c2", groupId = "Adults", group = "Adults")
    private fun set(id: String, start: Long, rule: String? = null) = RecordingSchedule(id, ChannelSnapshot.of(channel), "Set $id", null, null, start, start + hour, useCatchup = false, seriesId = rule)

    private val recordings = MutableStateFlow(listOf(
        rec("n", "Match", status = RecordingStatus.RECORDING, seconds = 60.0, ago = 0).copy(startedAtMs = now - hour / 2, stopAtMs = now + hour / 2),
        rec("a2", "Show", "S01E02", ago = 30), rec("a1", "Show", "S01E01", ago = 60), rec("f", "Film", ago = 90), rec("x", "Broken", status = RecordingStatus.FAILED, seconds = 0.0),
        rec("o", "Other", status = RecordingStatus.RECORDING, seconds = 5.0).copy(fromOtherTv = true)))
    private val schedules = MutableStateFlow(listOf(set("s1", now + hour), set("s2", now + 2 * hour, "m1"), set("old", now - 3 * hour)))
    private val series = MutableStateFlow(listOf(SeriesRule("r1", ChannelSnapshot.of(channel), "Show", keepLast = 3, newOnly = true), SeriesRule("k1", ChannelSnapshot.of(channel), "football", matchKeyword = true)))
    private val repeats = MutableStateFlow(listOf(RepeatRule("m1", ChannelSnapshot.of(channel), "Daily", 600, 30, setOf(2, 3))))
    private val recorder = mockk<LiveTvRecorder>(relaxed = true) { every { recordings } returns this@WebRecordingsTest.recordings; every { openRecordings } returns this@WebRecordingsTest.recordings; every { freeBytes() } returns (5L shl 30) }
    private val scheduler = mockk<LiveTvRecordingScheduler>(relaxed = true) {
        every { schedules } returns this@WebRecordingsTest.schedules; every { series } returns this@WebRecordingsTest.series; every { repeats } returns this@WebRecordingsTest.repeats
        every { change(any(), any(), any(), any(), any()) } returns "one"; every { changeRepeat(any(), any(), any(), any(), any()) } returns "all"; every { addManual(any(), any(), any(), any(), any()) } returns "added"
    }
    private val prefs = mockk<LiveTvPreferences> { coEvery { currentSettings() } returns LiveTvSettings(parentalPin = "1234", lockAdultContent = true, recordingsDescending = true)
        every { playlists } returns MutableStateFlow(emptyList()); every { userState } returns MutableStateFlow(LiveUserState()) }
    private val store = mockk<LiveTvChannelStore>(relaxed = true) { every { displayedChannel(any()) } answers { listOf(channel, locked).firstOrNull { it.key == firstArg<String>() } } }
    private val fixes = mockk<TitleMatchFixes>(relaxed = true) { every { fixes } returns MutableStateFlow(emptyMap()) }
    private val posters = mockk<LiveTvPosterResolver> { coEvery { posterFor(any(), any(), any(), any()) } answers { "http://p/${firstArg<String>()}.jpg" } }
    private val live = mockk<WebLiveTv> { coEvery { open(any()) } returns true; coEvery { zap(any()) } returns true }
    // The app's own texts aren't there in a unit test: a number stands in for each.
    private val context = spyk<Context>(RuntimeEnvironment.getApplication()) { every { getString(any()) } answers { "t${firstArg<Int>()}" }; every { getString(any(), *anyVararg()) } answers { "t${firstArg<Int>()}" } }
    private val web = WebRecordings(context, recorder, scheduler, prefs, store, posters, fixes, mockk<LiveTvPlayerHooks>(relaxed = true), live)

    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun noMain() = Dispatchers.resetMain()

    private fun JSONObject.list(name: String) = getJSONArray(name).let { a -> (0 until a.length()).map(a::getJSONObject) }
    private fun JSONObject.texts(name: String) = list(name).map { it.getString("id") }
    private fun refused(what: suspend () -> Unit) = assertTrue(runCatching { runBlocking { what() } }.exceptionOrNull() is WebRemote.Refused)

    @Test fun `the same titles, episodes and order as on the TV`() = runBlocking {
        val l = web.list(false)
        assertEquals(listOf("n", "o"), l.texts("now")); assertEquals(0.5, l.list("now")[0].getDouble("progress"), 0.02); assertEquals(4, l.getInt("recorded"))
        val shows = l.list("shows")
        assertEquals(listOf("Show", "Film", "Broken"), shows.map { it.getString("title") })
        assertEquals("Last to first, as set", listOf("a2", "a1"), shows[0].texts("episodes")); assertTrue(shows[0].getBoolean("series")); assertFalse(shows[1].getBoolean("series"))
        assertTrue(shows[2].list("episodes")[0].let { it.getBoolean("failed") && it.has("problem") && !it.has("length") })
        assertFalse("The folder isn't told", l.toString().contains("/r/"))
        assertEquals(listOf("s1", "s2", "old"), l.texts("scheduled"))
        assertEquals(listOf(true, false), l.list("scheduled").let { listOf(it[1].has("repeat"), it[0].has("repeat")) }); assertFalse(l.list("scheduled")[2].getBoolean("changes"))
        assertEquals(listOf("series", "keyword", "repeat"), l.list("rules").map { it.getString("kind") }); assertEquals(3, l.list("rules")[0].getInt("keep")); assertEquals(now + 2 * hour, l.list("rules")[2].getLong("next"))
        verify(exactly = 0) { recorder.refreshLibrary() }; web.list(true); verify { recorder.refreshLibrary() }
    }

    @Test fun `says how much the provider left out`() = runBlocking {
        recordings.value = listOf(rec("a", "Gone", "S01E01").copy(missingSec = 535.0), rec("b", "Gone", "S01E02").copy(missingSec = 4.0), rec("c", "Gone", "S01E03").copy(missingSec = 30.0, problem = "Cut off"))
        val e = web.list(false).list("shows").single().list("episodes").associateBy { it.getString("id") }
        assertEquals("t${com.nuvio.tv.R.string.iptv_rec_missing_minutes}", e.getValue("a").getString("missing")); assertFalse(e.getValue("b").has("missing")); assertFalse(e.getValue("b").has("problem"))
        assertEquals("Cut off · t${com.nuvio.tv.R.string.iptv_rec_missing_seconds}", e.getValue("c").getString("problem"))
        val kept = LiveTvRecording.fromJson(recordings.value[0].toJson(), "/r/a")!!
        assertEquals(535.0, kept.missingSec, 0.0); assertEquals(0.0, LiveTvRecording.fromJson(rec("z", "Old").toJson(), "/r/z")!!.missingSec, 0.0)
    }

    @Test fun `posters come with a later answer`() = runBlocking {
        web.list(false)
        val until = System.currentTimeMillis() + 5_000
        while (!web.list(false).list("shows").all { it.has("poster") } && System.currentTimeMillis() < until) Thread.sleep(20)
        val l = web.list(false)
        assertEquals("http://p/Film.jpg", l.list("shows")[1].getString("poster")); assertFalse("Not for a keyword", l.list("rules")[1].has("poster"))
        coVerify(exactly = 1) { posters.posterFor("Film", any(), any(), any()) }
    }

    @Test fun `plays on the TV, and says why it can't`() = runBlocking {
        web.recording("f", "play", ""); coVerify { live.open(match { it.toString() == "nuvio://livetv/recording/f" }) }
        web.recording("f", "start", ""); coVerify { live.open(match { it.toString() == "nuvio://livetv/recording/f?start=1" }) }
        web.recording("n", "live", ""); coVerify { live.zap("c1") }
        refused { web.recording("x", "play", "") }; refused { web.recording("gone", "play", "") }
        coEvery { live.open(any()) } returns false; refused { web.recording("f", "play", "") }
    }

    @Test fun `stops, deletes, keeps, marks and renames`() = runBlocking {
        coEvery { recorder.rename(any(), any()) } returns null
        web.recording("n", "stop", ""); web.recording("f", "delete", ""); web.recording("f", "keep", ""); web.recording("f", "rename", "  New name ")
        verify { recorder.stop("n"); recorder.delete("f"); recorder.setKeepForever("f", true) }; coVerify { recorder.rename(match { it.id == "f" }, "New name") }
        web.recording("a1", "watched", ""); assertTrue(web.list(false).list("shows")[0].list("episodes")[1].getBoolean("watched"))
        web.recording("a1", "unwatched", ""); assertFalse(web.list(false).list("shows")[0].list("episodes")[1].getBoolean("watched"))
        refused { web.recording("o", "stop", "") }; refused { web.recording("o", "delete", "") }; refused { web.recording("f", "rename", "  ") }; refused { web.recording("n", "rename", "X") }; refused { web.recording("f", "format", "") }
        verify(exactly = 1) { recorder.stop(any()); recorder.delete(any()) }
    }

    @Test fun `a running one can end at another time`() = runBlocking {
        every { recorder.extend(any(), any(), any()) } returns true
        assertNotNull(web.recording("n", "end", "", now + hour)); verify { recorder.extend("n", now + hour, false) }
        assertEquals(now + hour / 2, web.list(false).list("now")[0].getLong("ends"))
        for ((id, at) in listOf("n" to now, "n" to now + 13 * hour, "f" to now + hour, "o" to now + hour)) refused { web.recording(id, "end", "", at) }
        every { recorder.extend(any(), any(), any()) } returns false; refused { web.recording("n", "end", "", now + hour) }
    }

    @Test fun `changes and cancels what's set`() = runBlocking {
        assertEquals("one", web.schedule("s1", "change", "T", now + hour, now + 2 * hour, setOf(2), false)); verify { scheduler.change("s1", "T", now + hour, now + 2 * hour, setOf(2)) }
        assertEquals("all", web.schedule("s2", "change", "T", now + hour, now + 2 * hour, setOf(2), true)); verify { scheduler.changeRepeat("m1", "T", now + hour, now + 2 * hour, setOf(2)) }
        web.schedule("s2", "change", "T", now + hour, now + 2 * hour, setOf(2), false); verify { scheduler.change("s2", "T", now + hour, now + 2 * hour, emptySet()) }
        web.schedule("s1", "cancel", "", 0, 0, emptySet(), false); verify { scheduler.cancel("s1") }
        refused { web.schedule("s1", "change", "T", now + hour, now + hour, emptySet(), false) }; refused { web.schedule("s1", "change", "T", now - 3 * hour, now - hour, emptySet(), false) }
        refused { web.schedule("s1", "change", "T", now + hour, now + 20 * hour, emptySet(), false) }; refused { web.schedule("s1", "change", "T", now + hour, now + 2 * hour, setOf(9), false) }
        refused { web.schedule("s1", "change", "T", now + hour, now + 2 * hour, emptySet(), true) }; refused { web.schedule("gone", "cancel", "", 0, 0, emptySet(), false) }
    }

    @Test fun `rules, only as the TV offers them`() = runBlocking {
        web.rule("r1", "keep", 5); web.rule("r1", "all", 0); web.rule("r1", "pre", 10); web.rule("r1", "post", -1); web.rule("r1", "stop", 0); web.rule("m1", "stop", 0)
        verify { scheduler.setKeep("r1", 5); scheduler.setNewOnly("r1", false); scheduler.setPadding("r1", 10, -1); scheduler.setPadding("r1", -1, -1); scheduler.removeSeries("r1"); scheduler.removeRepeat("m1") }
        refused { web.rule("r1", "keep", 2) }; refused { web.rule("r1", "pre", 500) }; refused { web.rule("k1", "new", 0) }; refused { web.rule("m1", "keep", 5) }; refused { web.rule("gone", "stop", 0) }
    }

    @Test fun `a new one, on a channel that isn't locked`() = runBlocking {
        assertEquals("added", web.add("c1", " ", now + hour, now + 2 * hour, setOf(1, 7))); verify { scheduler.addManual(channel, "One", now + hour, now + 2 * hour, setOf(1, 7)) }
        refused { web.add("c2", "T", now + hour, now + 2 * hour, emptySet()) }; refused { web.add("gone", "T", now + hour, now + 2 * hour, emptySet()) }; refused { web.add("c1", "T", now - 2 * hour, now - hour, emptySet()) }
    }
}
