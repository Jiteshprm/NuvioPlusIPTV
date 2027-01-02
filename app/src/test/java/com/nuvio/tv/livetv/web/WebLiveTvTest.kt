package com.nuvio.tv.livetv.web

import android.app.Application
import com.nuvio.tv.livetv.data.LiveTvChannelStore
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.LiveTvRepository
import com.nuvio.tv.livetv.model.*
import com.nuvio.tv.livetv.ondemand.NowOnDemand
import com.nuvio.tv.livetv.player.LivePlaybackState
import com.nuvio.tv.livetv.player.LiveTvPlaybackController
import com.nuvio.tv.livetv.player.LiveTvPlayerHooks
import com.nuvio.tv.livetv.record.LiveTvRecorder
import com.nuvio.tv.livetv.record.LiveTvRecording
import com.nuvio.tv.ui.screens.player.PlayerMediaInfo
import io.mockk.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the web view's page is told about Live TV. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class WebLiveTvTest {
    private val t = System.currentTimeMillis()
    private fun channel(n: Int, group: String = "News") = LiveChannel("c$n", "s", "S", "Channel $n", null, null, if (n == 1) "http://logo/$n.png" else null, group, group, n, "http://x/$n")
    private val channels = (1..30).map { channel(it) } + channel(31, "Adults")
    private val shown = MutableStateFlow(channels)
    private val user = MutableStateFlow(LiveUserState(favorites = listOf("c3", "c1"), favoriteSeparators = listOf(FavoriteSeparator("x", "SPORTS", "sports", before = "c1"), FavoriteSeparator("y", "THE END"))))
    private val settings = MutableStateFlow(LiveTvSettings(parentalPin = "1234", lockAdultContent = true, channelSort = ChannelSort.PLAYLIST))
    private val playing = MutableStateFlow(LivePlaybackState())
    private val shows = listOf(EpgProgram(t - 600_000, t + 600_000, "News at ten", "All of it"), EpgProgram(t + 600_000, t + 1_200_000, "Weather"))
    private val prefs = mockk<LiveTvPreferences> { every { userState } returns user; every { settings } returns this@WebLiveTvTest.settings; coEvery { currentSettings() } answers { this@WebLiveTvTest.settings.value }
        every { playlists } returns MutableStateFlow(listOf(PlaylistSource("s", "S", "http://x"))) }
    private val repository = mockk<LiveTvRepository>(relaxed = true) { every { programs } returns MutableStateFlow(mapOf("c1" to shows)); every { guideKeyFor(any()) } answers { firstArg() }
        coEvery { listingsBetween(any(), any(), any()) } returns shows }
    private val store = mockk<LiveTvChannelStore>(relaxed = true) { every { displayChannels } returns shown; every { displayedChannel(any()) } answers { channels.firstOrNull { it.key == firstArg<String>() } } }
    private val context = mockk<android.content.Context>(relaxed = true) { every { getString(any()) } returns "Title" }
    private val playback = mockk<LiveTvPlaybackController>(relaxed = true) { every { state } returns playing }
    private val recorder = mockk<LiveTvRecorder>(relaxed = true) { every { recordings } returns MutableStateFlow(listOf(mockk<LiveTvRecording>(relaxed = true) { every { isRecording } returns true; every { channelKey } returns "c3" })) }
    private val live = WebLiveTv(context, repository, store, prefs, playback, mockk<LiveTvPlayerHooks>(relaxed = true), recorder)

    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun noMain() = Dispatchers.resetMain()

    private fun JSONObject.list(name: String): List<JSONObject> = getJSONArray(name).let { a: JSONArray -> (0 until a.length()).map(a::getJSONObject) }

    @Test fun `the groups come as on the TV, the locked ones marked`() = runBlocking {
        val groups = live.groups().list("groups")
        assertEquals(30, groups.single { it.getString("title") == "News" }.getInt("count"))
        assertTrue(groups.single { it.getString("title") == "Adults" }.getBoolean("locked"))
        assertEquals(2, groups.single { it.getString("id") == ChannelGroup.FAVORITES }.getInt("count"))
        assertFalse(groups.any { it.getString("id") == ChannelGroup.SEARCH })
    }

    @Test fun `the page is told about the TV, and that it isn't known`() = runBlocking {
        val tv = live.state().getJSONObject("tv")
        assertFalse(tv.has("on")); assertFalse(tv.has("name"))
    }

    @Test fun `each playlist's groups are together, whatever the saved order`() = runBlocking {
        fun on(source: String, n: Int, group: String) = channel(n, "$source::$group").copy(sourceId = source, group = group)
        shown.value = listOf(on("a", 1, "A1"), on("a", 2, "A2"), on("a", 3, "A3"), on("m", 4, "M1"), on("m", 5, "M2"))
        every { prefs.playlists } returns MutableStateFlow(listOf(PlaylistSource("a", "8k", "http://a"), PlaylistSource("m", "MegaTv", "http://m")))
        user.value = LiveUserState(groupOrder = listOf("a::A2", "m::M1", "m::M2", "a::A1", "a::A3"))
        fun JSONObject.playlist() = list("groups").filter { it.has("section") }.map { it.getString("section") to it.getString("title") }
        assertEquals(listOf("8k" to "A2", "8k" to "A1", "8k" to "A3", "MegaTv" to "M1", "MegaTv" to "M2"), live.groups().playlist())
        // Without headings the TV lists them in the saved order, and so does the page.
        settings.value = settings.value.copy(groupPlaylistHeadings = false)
        val plain = live.groups().list("groups")
        assertFalse(plain.any { it.has("section") }); assertEquals(listOf("A2", "M1", "M2", "A1", "A3"), plain.takeLast(5).map { it.getString("title") })
    }

    @Test fun `channels say whether they have catch-up`() = runBlocking {
        shown.value = listOf(channel(1).copy(catchup = CatchupInfo("xc", null, 2)), channel(2))
        assertEquals(listOf(true, false), live.channels("News", "", 0, 5).list("channels").map { it.getBoolean("catchup") })
    }

    @Test fun `channels come a part at a time, with their show`() = runBlocking {
        val first = live.channels("News", "", 0, 10)
        assertEquals(30, first.getInt("total"))
        assertEquals((1..10).map { "c$it" }, first.list("channels").map { it.getString("key") })
        assertEquals((26..30).map { "c$it" }, live.channels("News", "", 25, 10).list("channels").map { it.getString("key") })
        val one = first.list("channels")[0]
        assertEquals("News at ten", one.getJSONObject("now").getString("title"))
        assertEquals("http://logo/1.png", one.getString("logo")); assertTrue(one.getBoolean("favorite")); assertFalse(one.getBoolean("recording"))
        assertTrue(first.list("channels")[2].getBoolean("recording")); assertFalse(first.list("channels")[1].has("now"))
        assertEquals(listOf("c7", "c17", "c27"), live.channels("News", "7", 0, 10).list("channels").map { it.getString("key") })
    }

    @Test fun `favorites come with their separators`() = runBlocking {
        val f = live.channels(ChannelGroup.FAVORITES, "", 0, 50)
        assertEquals(2, f.getInt("total"))
        assertEquals(listOf("c3", "c1"), f.list("channels").map { it.getString("key") })
        assertEquals("SPORTS", f.list("channels")[1].list("separators").single().getString("text"))
        assertEquals("THE END", f.list("end").single().getString("text"))
    }

    @Test fun `a locked group gives nothing away and its channels can't be opened`() = runBlocking {
        assertEquals(0, live.channels("Adults", "", 0, 50).getInt("total"))
        assertFalse(live.channels(ChannelGroup.ALL, "31", 0, 50).list("channels").any { it.getString("key") == "c31" })
        assertTrue(runCatching { live.zap("c31") }.exceptionOrNull() is WebRemote.Refused)
        assertFalse(live.zap("no such channel"))
    }

    @Test fun `what's hidden on the TV is asked for apart, by group`() = runBlocking {
        fun on(source: String, n: Int, group: String) = channel(n, "$source::$group").copy(sourceId = source, group = group)
        shown.value = listOf(on("s", 1, "News"), on("s", 2, "News"), on("s", 3, "Films"), on("s", 4, "Films"), on("m", 5, "Music"), on("s", 6, "Adults"), on("gone", 7, "Films"))
        every { prefs.playlists } returns MutableStateFlow(listOf(PlaylistSource("s", "8k", "http://s"), PlaylistSource("m", "MegaTv", "http://m")))
        user.value = LiveUserState(hiddenGroups = setOf("s::Films", "m::Music", "s::Adults", "gone::Films"), hiddenChannels = setOf("c2"), hiddenPlaylists = setOf("gone"), favorites = listOf("c3"))
        assertEquals("The TV's own list is without them", listOf("News"), live.groups().list("groups").map { it.getString("title") }.filter { it in setOf("News", "Films", "Music", "Adults") })
        val g = live.otherGroups()
        assertEquals(listOf("All of them" to 4, "News" to 1, "Films" to 2, "Adults" to 1, "Music" to 1), g.list("groups").map { it.getString("title") to it.getInt("count") })
        assertEquals(listOf("8k", "8k", "8k", "MegaTv"), g.list("groups").drop(1).map { it.getString("section") }); assertEquals("s::News", g.getString("selected"))
        assertEquals(listOf("Adults"), g.list("groups").filter { it.getBoolean("locked") }.map { it.getString("title") })
        suspend fun keys(group: String, q: String = "", offset: Int = 0) = live.otherChannels(group, q, offset, 50).list("channels").map { it.getString("key") }
        assertEquals(listOf("c3", "c4"), keys("s::Films")); assertEquals("Only the hidden one of a group that's shown", listOf("c2"), keys("s::News"))
        assertEquals("Nothing locked, nor of a playlist that isn't shown", listOf("c2", "c3", "c4", "c5"), keys("__others__")); assertEquals(listOf("c4"), keys("__others__", "l 4")); assertEquals(listOf("c5"), keys("__others__", offset = 3))
        assertEquals(emptyList<String>(), keys("s::Adults")); assertTrue(live.otherChannels("s::Films", "", 0, 5).list("channels")[0].getBoolean("favorite"))
        user.value = LiveUserState(); assertEquals(0, live.otherGroups().list("groups").size); assertFalse(live.otherGroups().has("selected"))
    }

    @Test fun `every group is searched at once, by words in any order, and for catch-up only`() = runBlocking {
        fun on(n: Int, group: String, name: String, past: Boolean = false, source: String = "s") = channel(n, "$source::$group")
            .copy(sourceId = source, sourceName = if (source == "s") "8k" else "MegaTv", group = group, name = name, catchup = if (past) CatchupInfo("xc", null, 2) else null)
        shown.value = listOf(on(1, "News", "PT: RTP 1 ᴴᴰ ◉", past = true), on(2, "News", "|PT|  SPORT TV 1 4K"), on(3, "Films", "PT: RTP Memória"),
            on(4, "Films", "RTP 1 hidden", past = true), on(5, "Music", "RTP 1", past = true, source = "m"), on(6, "Adults", "RTP 1 locked", past = true))
        user.value = LiveUserState(hiddenChannels = setOf("c4"), favorites = listOf("c5"))
        suspend fun keys(q: String, catchup: Boolean = false, others: Boolean = false, offset: Int = 0, group: String = "") =
            live.search(group, q, catchup, others, offset, 50).list("channels").map { it.getString("key") }
        assertEquals("Nothing hidden or locked", listOf("c1", "c5"), keys("rtp 1")); assertEquals(listOf("c1"), keys("hd RTP"))
        assertEquals(listOf("c2"), keys("tv 1 sport")); assertEquals(listOf("c3"), keys("memoria")); assertEquals(listOf("c3"), keys("Memória"))
        assertEquals(listOf("c1", "c5"), keys("", catchup = true)); assertEquals(listOf("c5"), keys("rtp", catchup = true, offset = 1)); assertEquals(emptyList<String>(), keys("sport", catchup = true))
        assertEquals("Those of the group on screen first", listOf("c5", "c1", "c3"), keys("rtp", group = "m::Music")); assertEquals(listOf("c1", "c3", "c5"), keys("rtp", group = "s::News")); assertEquals(listOf("c5", "c1", "c3"), keys("rtp", group = ChannelGroup.FAVORITES))
        suspend fun of(group: String) = live.channels(group, "", 0, 50, catchup = true).list("channels").map { it.getString("key") }
        assertEquals("In one group", listOf("c1"), of("s::News")); assertEquals(emptyList<String>(), of("s::Films")); assertEquals(listOf("c4"), live.otherChannels("s::Films", "", 0, 50, catchup = true).list("channels").map { it.getString("key") })
        assertEquals("The hidden ones, in their own tab", listOf("c4"), keys("rtp", others = true)); assertEquals(listOf("c4"), keys("", catchup = true, others = true))
        val one = live.search("", "rtp 1", false, false, 1, 50); assertEquals(2, one.getInt("total"))
        assertEquals("MegaTv", one.list("channels").single().getString("playlist")); assertEquals("Music", one.list("channels").single().getString("group")); assertTrue(one.list("channels").single().getBoolean("favorite"))
        shown.value = shown.value.drop(1); assertEquals("Looked for again in a new list", listOf("c5"), keys("rtp 1"))
    }

    @Test fun `a channel is found in the page's group, else in its own, also when that's hidden`() = runBlocking {
        suspend fun at(key: String, group: String = "", others: Boolean = false) = live.place(key, group, others).let { if (it.has("index")) "${it.getString("group")} ${it.getInt("index")} ${it.getBoolean("others")} ${it.getString("key")}" else "" }
        assertEquals("The page shows the favorites, and it's one", "${ChannelGroup.FAVORITES} 1 false c1", at("c1", ChannelGroup.FAVORITES))
        assertEquals("It isn't one", "News 6 false c7", at("c7", ChannelGroup.FAVORITES)); assertEquals("News 6 false c7", at("c7")); assertEquals("News 6 false c7", at("c7", "gone"))
        assertEquals("Its group is locked", "", at("c31", "Adults")); assertEquals("", at("none"))
        user.value = LiveUserState(hiddenChannels = setOf("c2", "c5"))
        assertEquals("News 1 true c5", at("c5", "News")); assertEquals("News 1 true c5", at("c5", "News", others = true)); assertEquals("From the hidden ones back to the TV's", "News 1 false c3", at("c3", "News", others = true))
    }

    @Test fun `a recording that plays is told apart from its channel`() = runBlocking {
        every { playback.savedRecordingId } returns "rec1"; assertFalse("Nothing plays", live.state().has("saved"))
        playing.value = LivePlaybackState(channelKey = "c1", catchupTitle = "Show"); assertEquals("rec1", live.state().getString("saved"))
        every { playback.savedRecordingId } returns null; assertFalse(live.state().has("saved"))
    }

    private fun film(name: String = "Film", link: String = "http://p/movie/u/p/1.mkv") = object : NowOnDemand.Source {
        override val url = link; override val contentId: String? = null; override val name = name; override val season: Int? = null; override val episode: Int? = null; override val player = null
        override val info = PlayerMediaInfo(videoCodec = "HEVC", videoWidth = 3840, videoHeight = 1600, audioCodec = "TrueHD", audioProfiles = listOf("Atmos"), audioChannels = 8, hdr = listOf("DV", "HDR10"), bitDepth = 10)
    }

    @Test fun `the picture and sound of what's on, without where it comes from`() = runBlocking {
        every { prefs.pictureShapes } returns MutableStateFlow(emptyMap()); every { playback.averageBitrate() } returns "4.2 Mbps"; every { playback.captionsInfo() } returns "None"; every { playback.player } returns null
        assertEquals(0, live.info().list("rows").size)
        playing.value = LivePlaybackState(channelKey = "c1")
        live.info().list("rows").map { it.getString("value") }.let { r -> assertEquals("1  Channel 1", r.first()); assertTrue("4.2 Mbps" in r); assertFalse(r.any { "x" == it || "http" in it }) }
        val film = film(); NowOnDemand.opened(film)
        try {
            assertEquals(listOf("3840 × 1600", "HEVC", "TrueHD · Atmos · 7.1", "DV · HDR10 · 10 bit"), live.info().list("rows").map { it.getString("value") })
            live.state().let { s -> assertFalse("Live TV is behind it", s.has("channel")); assertFalse(s.getJSONObject("stream").getBoolean("ready")); assertTrue(s.getJSONObject("stream").getBoolean("recording")) }
        } finally { NowOnDemand.closed(film()); assertSame("Another one's screen that closes", film, NowOnDemand.source); NowOnDemand.closed(film); assertNull(NowOnDemand.source) }
        assertEquals("c1", live.state().getJSONObject("channel").getString("key"))
    }

    @Test fun `what's playing`() = runBlocking {
        assertFalse(live.state().has("channel")); assertFalse(live.state().has("last"))
        user.value = user.value.copy(lastChannelKey = "c2"); assertEquals("What was on before", "Channel 2", live.state().getJSONObject("last").getString("name"))
        user.value = user.value.copy(lastChannelKey = "c31"); assertFalse("Not a locked one", live.state().has("last"))
        playing.value = LivePlaybackState(channelKey = "c1")
        val s = live.state()
        assertFalse(s.has("last")); assertEquals("c1", s.getJSONObject("channel").getString("key")); assertFalse(s.getJSONObject("stream").getBoolean("ready")); assertTrue(s.getJSONObject("stream").has("why"))
    }
}
