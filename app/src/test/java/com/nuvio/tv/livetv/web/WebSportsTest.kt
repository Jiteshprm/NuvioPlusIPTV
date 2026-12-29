package com.nuvio.tv.livetv.web

import android.app.Application
import android.content.Context
import com.nuvio.tv.livetv.data.LiveTvChannelStore
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.model.*
import com.nuvio.tv.livetv.player.LivePlaybackState
import com.nuvio.tv.livetv.player.LiveTvPlaybackController
import com.nuvio.tv.livetv.sports.*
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

/** Sports on the web view's page: the games of the TV's page, and the channels that can be opened from it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class WebSportsTest {
    private val now = System.currentTimeMillis()
    private val hour = 3_600_000L
    private val league = SportsCatalog.leagues.first { it.sport == Sport.FOOTBALL && it.espnPath != null }
    private fun team(id: String) = TeamInfo(league.id, id, "Team $id", "Team $id", id, null, 0xFFC8102E, null, "http://l/$id.png")
    private fun game(id: String, a: String, b: String, start: Long, state: GameState, score: String? = null) =
        SportsEvent(id, league.id, start, true, state, "$a vs $b", null, if (state == GameState.LIVE) "72'" else null, Side(team(b), score, null, false, false), Side(team(a), score, null, false, true))
    private val on = game("on", "1", "2", now - 60_000, GameState.LIVE, "2")
    private val other = game("other", "3", "4", now - 120_000, GameState.LIVE)
    private val later = game("later", "5", "1", now + 30 * hour, GameState.PRE)
    private fun channel(key: String, group: String = "News") = LiveChannel(key, "s", "S", "Channel $key", null, null, null, group, group, 1, "http://x/$key")
    private val channels = listOf(channel("a"), channel("x", "Adults"))
    private fun match(key: String) = ChannelMatch(channel(key), 90, MatchReason.Guide("Show"), null, "HD", false)
    private val follows = SportsFollows(teams = listOf(FollowedTeam(league.id, "1", "Team 1", "1", null, null)))
    private val repo = mockk<SportsRepository>(relaxed = true) {
        every { settings } returns MutableStateFlow(SportsSettings()); every { follows } returns MutableStateFlow(this@WebSportsTest.follows)
        every { events } returns MutableStateFlow(listOf(on, other)); every { known } returns MutableStateFlow(listOf(on, other, later))
        every { matches } returns MutableStateFlow(mapOf("on" to listOf(match("addon"), match("x"), match("a"), match("a"))))
        every { loading } returns MutableStateFlow(false); every { matching } returns MutableStateFlow(false)
        every { activeLeagues(any(), any()) } returns listOf(league); every { eventById("on") } returns on; every { eventById("gone") } returns null
        val midnight = java.util.Calendar.getInstance().apply { timeInMillis = now; set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0) }.timeInMillis
        every { dayStart(any()) } answers { midnight + firstArg<Int>() * 24 * hour }
    }
    private val prefs = mockk<LiveTvPreferences> { coEvery { currentSettings() } returns LiveTvSettings(parentalPin = "1234", lockAdultContent = true); every { userState } returns MutableStateFlow(LiveUserState())
        every { playlists } returns MutableStateFlow(listOf(PlaylistSource("s", "8k", "http://s"))) }
    private val store = mockk<LiveTvChannelStore>(relaxed = true) { every { displayChannels } returns MutableStateFlow(channels); every { displayedChannel(any()) } answers { channels.firstOrNull { it.key == firstArg<String>() } } }
    private val playback = mockk<LiveTvPlaybackController>(relaxed = true) { every { state } returns MutableStateFlow(LivePlaybackState(channelKey = "a")) }
    private val live = mockk<WebLiveTv> { coEvery { zap(any()) } returns true }
    private val context = spyk<Context>(RuntimeEnvironment.getApplication()) { every { getString(any()) } answers { "t${firstArg<Int>()}" }; every { getString(any(), *anyVararg()) } answers { "t${firstArg<Int>()}" } }
    private val web = WebSports(context, repo, prefs, store, playback, live)

    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun noMain() { SportsLaunch.pickGame(null, null); Dispatchers.resetMain() }

    private fun JSONObject.list(name: String) = getJSONArray(name).let { a -> (0 until a.length()).map(a::getJSONObject) }
    private fun JSONObject.games() = list("sections").associate { s -> s.getString("name") to s.list("games").map { it.getString("id") } }

    @Test fun `My Sports has your teams' games, now and in the next days, and everything has the rest`() = runBlocking {
        val mine = web.games(all = false, day = 0, sport = "")
        assertEquals(listOf("on"), mine.games()["live"]); assertEquals(listOf("later"), mine.games()["upcoming"]); assertTrue(mine.getBoolean("follows"))
        assertEquals(setOf("on", "other"), web.games(all = true, day = 0, sport = "").games().getValue("live").toSet())
        verify(exactly = 1) { repo.setViewing(true) }
    }

    @Test fun `only channels that can be opened are there, each once`() = runBlocking {
        val card = web.games(all = false, day = 0, sport = "").list("sections")[0].list("games")[0]
        assertEquals("Channel a", card.getString("on")); assertEquals(1, card.getInt("channels")); assertEquals(listOf("2", "2"), card.list("sides").map { it.getString("score") })
        assertEquals("#c8102e", card.list("sides")[0].getString("color"))
        val g = web.game("on")
        g.list("channels").single().let { assertEquals("a", it.getString("key")); assertTrue(it.getBoolean("playing")) }
        assertTrue(g.getLong("recordStart") <= on.startMs - 5 * 60_000 && g.getLong("recordStop") > on.startMs + hour)
        assertTrue(runCatching { runBlocking { web.game("gone") } }.exceptionOrNull() is WebRemote.Refused)
    }

    @Test fun `watched from a game, the TV knows which game it is`() = runBlocking {
        assertTrue(web.watch("a", "on")); coVerify { live.zap("a") }; assertEquals("on", SportsLaunch.pickedGame("a"))
    }

    @Test fun `scores hidden on the TV are hidden here`() = runBlocking {
        every { repo.settings } returns MutableStateFlow(SportsSettings(hideScores = true))
        assertFalse(web.games(all = false, day = 0, sport = "").toString().contains("score"))
    }

    @Test fun `once nobody looks any more, the scores aren't kept fresh for it`() {
        val clock = UnconfinedTestDispatcher(); Dispatchers.setMain(clock)
        runBlocking { web.games(all = true, day = 0, sport = "") }
        clock.scheduler.advanceTimeBy(59_000); clock.scheduler.runCurrent(); verify(exactly = 0) { repo.setViewing(false) }
        clock.scheduler.advanceTimeBy(2_000); clock.scheduler.runCurrent(); verify(exactly = 1) { repo.setViewing(false) }
    }
}
