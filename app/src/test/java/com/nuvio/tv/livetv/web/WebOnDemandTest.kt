package com.nuvio.tv.livetv.web

import android.app.Application
import android.net.Uri
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.model.*
import com.nuvio.tv.livetv.ondemand.*
import io.mockk.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** On Demand on the web view's page: the TV's groups and titles, and nothing that's hidden or locked there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebOnDemandTest {
    private fun cat(p: String, id: String, name: String, kind: VodKind = VodKind.MOVIE) = VodCategory(p, kind, id, name, 10)
    private fun item(id: String, cat: String, name: String = "Film $id (2020)", kind: VodKind = VodKind.MOVIE) =
        VodItem("p", kind, id, name, "http://i/$id.jpg", cat, "mkv", null, 2020, "7.834", 0L)
    private val groups = listOf(cat("p", "1", "Action"), cat("p", "2", "Hidden"), cat("q", "3", "Drama"), cat("p", "4", "Adults"), cat("p", "5", "Kids"))
    private val titles = listOf(item("a", "1"), item("h", "2"), item("x", "4"), item("s", "9", "Show", VodKind.SERIES))
    private val user = MutableStateFlow(LiveUserState(vodHiddenCategories = setOf("movie:p:2"), vodGroupOrder = listOf("movie:p:5"), vodGroupNames = mapOf("movie:p:1" to "My action")))
    private val prefs = mockk<LiveTvPreferences> { coEvery { currentSettings() } returns LiveTvSettings(parentalPin = "1234", lockAdultContent = true, vodDefaultSort = "NAME_AZ")
        every { userState } returns user; every { playlists } returns MutableStateFlow(listOf(PlaylistSource("p", "8k", "http://p"), PlaylistSource("q", "Mega", "http://q"))) }
    private val repo = mockk<OnDemandRepository>(relaxed = true) {
        every { version } returns MutableStateFlow(1); coEvery { categories(VodKind.MOVIE) } returns groups; coEvery { categories(VodKind.SERIES) } returns listOf(cat("p", "9", "Shows", VodKind.SERIES))
        coEvery { itemByUid(any()) } answers { titles.firstOrNull { it.uid == firstArg<String>() } }; coEvery { isAdult(any()) } returns false
        coEvery { savedMatches(any()) } returns emptyMap(); coEvery { cachedPosters(any()) } returns mapOf("movie:p:a" to "http://better/a.jpg")
        coEvery { versions(any(), any()) } answers { listOf(OnDemandRepository.Version(titles[0], "4K", "8k"), OnDemandRepository.Version(titles[2], "HD", "8k")) }
        coEvery { info(any()) } returns null
    }
    private val live = mockk<WebLiveTv> { coEvery { open(any()) } returns true }
    private val posters = mockk<com.nuvio.tv.livetv.data.LiveTvPosterResolver> { coEvery { matchFor(any(), any(), any(), any(), any()) } returns null }
    private val tmdb = mockk<com.nuvio.tv.core.tmdb.TmdbService> { coEvery { tmdbToImdb(any(), any()) } returns "tt9" }
    private val channels = mockk<com.nuvio.tv.livetv.data.LiveTvRepository> { coEvery { readPlaylistConnectionUsage(any()) } returns null }
    private val web = WebOnDemand(repo, prefs, live, posters, tmdb, channels)

    private fun JSONObject.list(name: String) = getJSONArray(name).let { a -> (0 until a.length()).map(a::getJSONObject) }
    private fun refused(what: suspend () -> Unit) = assertTrue(runCatching { runBlocking { what() } }.exceptionOrNull() is WebRemote.Refused)

    @Test fun `the groups as on the TV, by playlist, with their own names, the locked ones marked`() = runBlocking {
        val g = web.groups(VodKind.MOVIE)
        assertEquals(listOf("Kids", "My action", "Adults", "Drama"), g.list("groups").map { it.getString("name") })
        assertEquals(listOf("8k", "8k", "8k", "Mega"), g.list("groups").map { it.getString("section") })
        assertEquals(listOf("8k", "8k", "8k", "Mega"), g.list("groups").map { it.getString("provider") }); assertEquals("""["8k","Mega"]""", g.getJSONArray("providers").toString())
        web.groups(VodKind.SERIES).let { s -> assertFalse("Only one here", s.list("groups")[0].has("section")); assertEquals("8k", s.list("groups")[0].getString("provider")); assertEquals("""["8k","Mega"]""", s.getJSONArray("providers").toString()) }
        web.title("movie:p:a").let { assertEquals("8k", it.getString("provider")); assertEquals("8k", it.list("copies")[0].getString("provider")) }
        assertEquals(listOf(false, false, true, false), g.list("groups").map { it.getBoolean("locked") }); assertEquals("Without the locked one", 30, g.getInt("count"))
    }

    private fun film(link: String, id: String? = null, s: Int? = null, e: Int? = null) = object : NowOnDemand.Source {
        override val url = link; override val contentId = id; override val name = "Its own name"; override val season = s; override val episode = e; override val player = null; override val info = com.nuvio.tv.ui.screens.player.PlayerMediaInfo()
    }

    @Test fun `what Nuvio's player has on is found in the lists, and nothing is told of a locked one`() = runBlocking {
        coEvery { repo.uidOfLink(any()) } answers { when (firstArg<String>()) { "a" -> "movie:p:a"; "h" -> "movie:p:h"; "x" -> "movie:p:x"; "s1", "s2" -> "series:p:s"; else -> null } }
        every { live.film() } returns null; assertNull(web.playing())
        every { live.film() } returns film("a"); web.playing()!!.let { assertEquals("movie:p:a", it.getString("id")); assertEquals("movie:p:1", it.getString("group")); assertEquals("movie", it.getString("kind")); assertFalse(it.getBoolean("others")); assertEquals("8k", it.getString("provider")); assertEquals("http://better/a.jpg", it.getString("poster")) }
        web.playing(); coVerify(exactly = 1) { repo.uidOfLink("a") }
        every { live.film() } returns film("h"); assertTrue(web.playing()!!.getBoolean("others"))
        every { live.film() } returns film("x"); assertEquals("{}", web.playing().toString())
        every { live.film() } returns film("s1", s = 2, e = 5); web.playing()!!.let { assertEquals("series:p:s", it.getString("id")); assertEquals("series", it.getString("kind")); assertEquals(5, it.getInt("episode")) }
        every { live.film() } returns film("s2", s = 2, e = 6); assertEquals(6, web.playing()!!.getInt("episode"))
        every { live.film() } returns film("other", "tt1"); web.playing()!!.let { assertFalse(it.has("id")); assertEquals("Its own name", it.getString("name")) }
        every { live.film() } returns film("saved file", VodHomeIds.metaId("movie:p:a")); assertEquals("movie:p:a", web.playing()!!.getString("id"))
        assertFalse("No link", web.playing().toString().contains("saved file"))
    }

    @Test fun `titles come from what's shown only, and without a link`() = runBlocking {
        coEvery { repo.items(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns listOf(titles[0])
        val t = web.titles(VodKind.MOVIE, "", "", 0, 60)
        coVerify { repo.items(VodKind.MOVIE, null, setOf("movie:p:2", "movie:p:4"), true, 60, 0, any(), any(), any(), any(), any(), any()) }
        t.list("titles").single().let { assertEquals("http://better/a.jpg", it.getString("poster")); assertEquals("7.8", it.getString("rating")); assertEquals("8k", it.getString("provider")) }; assertTrue(t.getBoolean("end"))
        web.titles(VodKind.MOVIE, "movie:p:1", "", 60, 60)
        coVerify { repo.items(VodKind.MOVIE, groups[0], emptySet(), false, 60, 60, VodSort.NAME_AZ, any(), any(), any(), any(), any()) }
        refused { web.titles(VodKind.MOVIE, "movie:p:4", "", 0, 60) }; refused { web.titles(VodKind.MOVIE, "movie:p:2", "", 0, 60) }
    }

    @Test fun `the groups hidden on the TV have a place of their own, but not a locked one or a playlist that isn't shown`() = runBlocking {
        user.value = user.value.copy(vodHiddenCategories = setOf("movie:p:2", "movie:p:4", "movie:q:3"), hiddenPlaylists = setOf("q"), vodPlaylist = "p")
        val g = web.groups(VodKind.MOVIE, others = true)
        assertEquals(listOf("Hidden", "Adults"), g.list("groups").map { it.getString("name") }); assertEquals(listOf(false, true), g.list("groups").map { it.getBoolean("locked") }); assertEquals(10, g.getInt("count"))
        assertEquals(listOf("Kids", "My action"), web.groups(VodKind.MOVIE).list("groups").map { it.getString("name") })
        coEvery { repo.items(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns listOf(titles[1])
        web.titles(VodKind.MOVIE, "", "", 0, 60, others = true)
        coVerify { repo.items(VodKind.MOVIE, null, setOf("movie:p:1", "movie:p:4", "movie:p:5", "movie:q:3"), true, 60, 0, any(), any(), any(), any(), any(), any()) }
        val copy = titles[1].copy(id = "h2", name = "FHD| Film h (2020)")
        coEvery { repo.items(any(), null, any(), any(), any(), any(), any(), any(), false, any(), any(), any()) } returns listOf(titles[1], copy)
        web.titles(VodKind.MOVIE, "", "", 0, 60, others = true).let { assertEquals("The newest come as they are, a copy left out here", listOf("movie:p:h"), it.list("titles").map { t -> t.getString("id") }); assertEquals(2, it.getInt("read")) }
        web.titles(VodKind.MOVIE, "movie:p:2", "", 0, 60, others = true); refused { web.titles(VodKind.MOVIE, "movie:p:1", "", 0, 60, others = true) }; refused { web.titles(VodKind.MOVIE, "movie:p:4", "", 0, 60, others = true) }
        coEvery { repo.versions(any(), any()) } returns listOf(OnDemandRepository.Version(titles[1], "HD", "8k"), OnDemandRepository.Version(titles[0], "4K", "8k"), OnDemandRepository.Version(titles[2], "SD", "8k"))
        assertEquals("One of them can have a copy in a group that's shown", listOf("movie:p:h", "movie:p:a"), web.title("movie:p:h").list("copies").map { it.getString("id") })
        assertEquals("And one that's shown has none of theirs", listOf("movie:p:a"), web.title("movie:p:a").list("copies").map { it.getString("id") })
        web.watch("movie:p:h", null, null); refused { web.watch("movie:p:x", null, null) }
    }

    @Test fun `a title from a locked group can't be opened or played, nor offered as a copy`() = runBlocking {
        assertEquals(listOf("movie:p:a"), web.title("movie:p:a").list("copies").map { it.getString("id") })
        for (id in listOf("movie:p:x", "movie:p:none")) { refused { web.title(id) }; refused { web.watch(id, null, null) } }
        coEvery { repo.isAdult(any()) } returns true; refused { web.watch("movie:p:a", null, null) }
        coVerify(exactly = 0) { live.open(any()) }
    }

    @Test fun `it plays on the TV through the app's own link`() = runBlocking {
        web.watch("movie:p:a", null, null); refused { web.watch("series:p:s", null, null) }; web.watch("series:p:s", 2, 5)
        val links = mutableListOf<Uri>(); coVerify { live.open(capture(links)) }
        assertEquals(listOf("ondemand", "movie:p:a"), links[0].pathSegments); assertEquals("2", links[1].getQueryParameter("season")); assertEquals("5", links[1].getQueryParameter("episode"))
        coEvery { live.open(any()) } returns false; refused { web.watch("movie:p:a", null, null) }
    }

    @Test fun `the provider's own link is given with its setting on, as it is, and never of what's locked`() = runBlocking {
        val link = "http://line:8080/movie/us%40er/p+a%2Fss/a.mkv?t=a%20b"; coEvery { repo.movieUrl(any()) } returns link
        refused { web.link("movie:p:a", null, null) }; coVerify(exactly = 0) { repo.movieUrl(any()) }
        coEvery { prefs.currentSettings() } returns LiveTvSettings(parentalPin = "1234", lockAdultContent = true, webViewLinks = true)
        assertEquals(link, web.link("movie:p:a", null, null).getString("url")); assertEquals(link, web.link("movie:p:h", null, null).getString("url")); refused { web.link("movie:p:x", null, null) }
        val e = VodEpisode(2, 5, "77", "mkv", "Five", null, null, "http://line/series/u/p/77.mkv"); coEvery { repo.info(any()) } returns mockk(relaxed = true) { every { episodes } returns listOf(e) }; coEvery { repo.episodeUrl(e) } returns e.url
        assertEquals(e.url, web.link("series:p:s", 2, 5).getString("url")); refused { web.link("series:p:s", null, null) }; refused { web.link("series:p:s", 9, 9) }
        coEvery { repo.movieUrl(any()) } returns "stalker:abc"; refused { web.link("movie:p:a", null, null) }; coEvery { repo.movieUrl(any()) } returns null; refused { web.link("movie:p:a", null, null) }
        coVerify(exactly = 0) { live.open(any()) }
    }

    @Test fun `a link is given only while the provider has a connection left`() = runBlocking {
        val connections = com.nuvio.tv.livetv.data.ProviderConnections; connections.resetForTests()
        try {
            coEvery { prefs.currentSettings() } returns LiveTvSettings(webViewLinks = true); coEvery { repo.movieUrl(any()) } returns "http://line/a.mkv"
            fun told(active: Int, max: Int) = coEvery { channels.readPlaylistConnectionUsage(any()) } returns com.nuvio.tv.livetv.data.PlaylistConnectionUsage(active, max, 0)
            suspend fun full(before: Int = 0) = runCatching { web.link("movie:p:a", null, null, before) }.exceptionOrNull() as WebOnDemand.NoConnection?
            assertNull("Not known", full()); told(1, 2); assertNull(full())
            told(2, 2); full()!!.let { assertEquals("8k", it.provider); assertEquals(2, it.used); assertTrue(it.message!!.contains("Choose another provider")) }
            assertNull("What it stopped a moment ago is still counted there", full(before = 1)); told(3, 2); assertNotNull(full(before = 1)); assertNull("Two of them", full(before = 2))
            assertEquals("http://line/a.mkv", web.link("movie:p:a", null, null, anyway = true).getString("url"))
            // What the TV itself has open counts at once, also with nothing refused on the TV for it.
            connections.configure(listOf(PlaylistSource("p", "8k", "http://p", maxConnections = 2), PlaylistSource("q", "Mega", "http://q", maxConnections = 1)), emptyMap())
            told(0, 2); connections.hold("a", "p") { "Watching BBC One" }; assertNull(full()); connections.hold("b", "p") { "Recording ITV" }
            assertEquals(listOf("Watching BBC One", "Recording ITV"), full(before = 1)!!.uses); assertEquals("""{"provider":"8k","used":2,"max":2,"uses":["Watching BBC One","Recording ITV"]}""", full()!!.json().toString())
            connections.release("a"); assertNull(full()); connections.hold("c", "q") { "x" }; assertNull("Another provider's", full())
            // The TV's own that has just ended is still in what the provider says; two that are on count whatever was stopped.
            told(2, 2); assertNull("A was let go of a moment ago", full()); told(3, 2); assertNotNull(full())
            connections.hold("d", "p") { "Watching Film4" }; told(3, 2); assertNotNull("B and D", full(before = 3)); connections.release("d")
            val soon = connections.clock() + connections.COUNTED_AFTER_MS; connections.release("b"); connections.clock = { soon + 60_000 }; told(2, 2); assertNotNull("Long over: someone else's", full())
        } finally { connections.resetForTests() }
    }

    @Test fun `its page opens where Nuvio knows the title, and otherwise it says so`() = runBlocking {
        val links = mutableListOf<Uri>(); coEvery { live.open(capture(links)) } returns true
        refused { web.page("movie:p:a") }; assertTrue(links.isEmpty())
        coEvery { posters.matchFor(any(), any(), any(), any(), any()) } returns com.nuvio.tv.livetv.data.LiveTvPosterResolver.Hit(mockk(relaxed = true) { every { id } returns "tt1"; every { rawType } returns "movie" }, "http://addon", "movie")
        web.page("movie:p:a"); links.last().let { assertEquals(listOf("title", "tt1"), it.pathSegments); assertEquals("movie:p:a", it.getQueryParameter("copy")); assertEquals("http://addon", it.getQueryParameter("addon")) }
        web.page("movie:p:h"); refused { web.page("movie:p:x") }
    }
}
