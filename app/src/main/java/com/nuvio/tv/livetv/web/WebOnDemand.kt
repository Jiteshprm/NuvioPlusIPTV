package com.nuvio.tv.livetv.web

import android.net.Uri
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.livetv.data.LiveTvPosterResolver
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.LiveTvRepository
import com.nuvio.tv.livetv.data.ProviderConnections
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.model.LiveUserState
import com.nuvio.tv.livetv.ondemand.OnDemandDatabase
import com.nuvio.tv.livetv.ondemand.OnDemandRepository
import com.nuvio.tv.livetv.ondemand.VodCategory
import com.nuvio.tv.livetv.ondemand.VodGroupNames
import com.nuvio.tv.livetv.ondemand.VodHomeIds
import com.nuvio.tv.livetv.ondemand.VodItem
import com.nuvio.tv.livetv.ondemand.VodKind
import com.nuvio.tv.livetv.ondemand.VodMatchJson
import com.nuvio.tv.livetv.ondemand.VodSort
import com.nuvio.tv.livetv.parental.ParentalControls
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * On Demand for the web page: the playlists' movies and series by the TV's groups, names and order, and playing one on the
 * TV. The groups that are hidden there are apart ("others"); what's locked, or in a playlist this profile doesn't show,
 * isn't there at all. The page never gets a link of the provider's; the tablet app does, where that's turned on ([link]).
 */
@Singleton
class WebOnDemand @Inject constructor(
    private val repository: OnDemandRepository,
    private val prefs: LiveTvPreferences,
    private val liveTv: WebLiveTv,
    private val titles: LiveTvPosterResolver,
    private val tmdb: TmdbService,
    private val liveRepository: LiveTvRepository,
) {
    /** Every connection the provider of a title allows is in use; [uses]: what for, as far as this TV knows. */
    internal class NoConnection(val provider: String, val used: Int, val max: Int, val uses: List<String>) :
        WebRemote.Refused("$provider has no more connections available ($used of $max in use). Choose another provider.") {
        fun json(): JSONObject = JSONObject().put("provider", provider).put("used", used).put("max", max).put("uses", JSONArray(uses))
    }

    /**
     * Whether [playlistId]'s provider has a connection left for another device: by what this TV counts itself, and by what
     * the provider says, which knows of the other devices and of movies as well. Not known: yes. What was stopped lately is
     * taken off that, as providers go on counting it for a while: here, and [before] by the device asking.
     */
    private suspend fun checkConnection(playlistId: String, before: Int) {
        val source = prefs.playlists.first().firstOrNull { it.id == playlistId } ?: return
        ProviderConnections.busy(playlistId)?.let { throw NoConnection(source.name, it.inUse, it.max, it.uses.filter { u -> u.isNotBlank() }) }
        val told = runCatching { liveRepository.readPlaylistConnectionUsage(source) }.getOrNull() ?: return
        val here = ProviderConnections.inUse(playlistId)
        val used = maxOf(here, told.activeConnections - ProviderConnections.justLetGo(playlistId) - before)
        if (used >= told.maxConnections) throw NoConnection(source.name, used, told.maxConnections, ProviderConnections.usesOf(playlistId))
    }

    /** What this profile sees of a kind: its groups, and those left out of everything. */
    private class View(val groups: List<VodCategory>, val locked: Set<String>, val out: Set<String>, val playlist: String?, val user: LiveUserState, val settings: LiveTvSettings)

    private class Kept(val version: Int, val unlocked: Any, val view: View)
    private val kept = ConcurrentHashMap<Pair<VodKind, Boolean>, Kept>()

    private fun LiveUserState.leavesOut(uid: String) = uid in vodHiddenCategories && uid.split(':').getOrNull(1) !in hiddenPlaylists

    /** The groups the TV shows, or with [others] those that are hidden there one by one. */
    private suspend fun view(kind: VodKind, others: Boolean = false): View {
        val user = prefs.userState.first()
        val settings = prefs.currentSettings()
        val version = repository.version.value
        val unlocked = ParentalControls.unlocked.value to ParentalControls.adultLocked(settings)
        kept[kind to others]?.takeIf { it.version == version && it.unlocked == unlocked && it.view.user == user && it.view.settings == settings }?.let { return it.view }
        val all = repository.categories(kind)
        val playlist = user.vodPlaylist?.takeIf { id -> !others && id !in user.hiddenPlaylists && all.any { it.playlistId == id } }
        val place = user.vodGroupOrder.withIndex().associate { (i, uid) -> uid to i }
        val groups = all.withIndex().filter { (_, c) -> (if (others) user.leavesOut(c.uid) else !user.hidesVodCategory(c.uid)) && (playlist == null || c.playlistId == playlist) }
            .sortedWith(compareBy({ place[it.value.uid] ?: Int.MAX_VALUE }, { it.index })).map { it.value }
        val locked = groups.filter { ParentalControls.isLocked("vod:${it.uid}", it.name, settings, user.lockedGroups) }.mapTo(HashSet()) { it.uid }
        val shown = groups.mapNotNullTo(HashSet()) { c -> c.uid.takeIf { it !in locked } }
        return View(groups, locked, all.mapNotNull { c -> c.uid.takeIf { it !in shown } }.toSet(), playlist, user, settings).also { kept[kind to others] = Kept(version, unlocked, it) }
    }

    suspend fun groups(kind: VodKind, others: Boolean = false): JSONObject {
        val v = view(kind, others)
        val names = VodGroupNames.from(v.settings)
        val playlists = prefs.playlists.first().associate { it.id to it.name }
        val several = v.groups.distinctBy { it.playlistId }.size > 1
        // Everyone who brings On Demand, always in the same order: the page gives each a colour.
        val all = VodKind.entries.flatMap { k -> repository.categories(k) }.mapTo(HashSet()) { it.playlistId }
        // Under its playlist's name, all of its groups together.
        val ordered = v.groups.groupBy { it.playlistId }.values.flatten()
        return JSONObject().put("providers", JSONArray(playlists.filterKeys { it in all }.values.distinct())).put("count", v.groups.filter { it.uid !in v.locked }.sumOf { it.count }).put("groups", JSONArray().apply {
            ordered.forEach { c ->
                put(JSONObject().put("id", c.uid).put("name", names.display(c.name, v.user.vodGroupNames[c.uid])).put("count", c.count)
                    .put("locked", c.uid in v.locked).put("section", if (several) playlists[c.playlistId] else null).put("provider", playlists[c.playlistId]))
            }
        })
    }

    /** Titles [offset] on: of [group], or what was added last ("" for it), or those that match [query]. */
    suspend fun titles(kind: VodKind, group: String, query: String, offset: Int, limit: Int, others: Boolean = false): JSONObject {
        val v = view(kind, others)
        val merge = v.settings.vodMergeDuplicates
        val category = if (query.isEmpty() && group.isNotEmpty()) v.groups.firstOrNull { it.uid == group } ?: refuse("That group isn't there any more.") else null
        if (category != null && category.uid in v.locked) refuse("This group is locked. Open it on the TV with the PIN.")
        val page = when {
            query.isNotEmpty() -> repository.search(kind, query, v.out, merge = merge).filter { v.playlist == null || it.playlistId == v.playlist }.drop(offset).take(limit)
            category != null -> {
                val (sort, seed) = VodSort.parse(v.user.vodSorts[category.uid]) ?: VodSort.parse(v.settings.vodDefaultSort) ?: (VodSort.DEFAULT to 1L)
                repository.items(kind, category, emptySet(), false, limit, offset, sort, merge = merge, seed = seed)
            }
            // The hidden groups can hold hundreds of thousands: putting all of their copies together to see which are newest
            // took a TV box ten seconds. The newest as they come, and only their own copies put together below.
            else -> repository.items(kind, null, v.out, true, limit, offset, merge = merge && !others, playlist = v.playlist)
        }
        val adultLocked = ParentalControls.adultLocked(v.settings)
        val shown = page.filter { !adultLocked || !ParentalControls.isAdultTitle(it.name, it.genre) }
            .let { l -> if (merge) l.distinctBy { OnDemandDatabase.languageKey(it) } else l }
        val names = providers()
        val posters = if (v.settings.onDemandAddonPosters) repository.cachedPosters(shown) else emptyMap()
        return JSONObject().put("read", page.size).put("end", page.size < limit).put("titles", JSONArray().apply {
            shown.forEach { t ->
                put(JSONObject().put("id", t.uid).put("name", OnDemandDatabase.displayTitle(t.name)).put("year", t.year).put("rating", rating(t.rating))
                    .put("poster", web(posters[t.uid]) ?: web(t.icon)).put("provider", names[t.playlistId]))
            }
        })
    }

    /** One title: what it's about, and its copies, or a series' episodes. */
    suspend fun title(id: String): JSONObject {
        val item = allowed(id)
        val info = repository.info(item)
        val match = repository.savedMatches(listOf(item))[item.uid]?.first?.meta
        val series = item.kind == VodKind.SERIES
        val names = providers()
        // One of the TV's own groups doesn't offer the copies that were hidden.
        val others = prefs.userState.first().leavesOut(item.group)
        return JSONObject().put("id", item.uid).put("name", OnDemandDatabase.displayTitle(item.name)).put("provider", names[item.playlistId])
            .put("year", item.year ?: info?.releaseDate?.take(4)?.toIntOrNull()).put("genre", info?.genre ?: match?.genres?.joinToString(", ")?.takeIf { it.isNotBlank() })
            .put("duration", info?.durationText).put("rating", rating(item.rating)).put("plot", info?.plot?.takeIf { it.isNotBlank() } ?: match?.description)
            .put("poster", web(match?.poster) ?: web(item.icon) ?: web(info?.cover))
            .put("copies", JSONArray().apply {
                if (!series) repository.versions(item).filter { it.item.uid == item.uid || runCatching { allowed(it.item.uid, others) }.isSuccess }
                    .forEach { put(JSONObject().put("id", it.item.uid).put("label", it.label).put("detail", it.detail).put("provider", names[it.item.playlistId])) }
            })
            .put("episodes", if (!series) null else JSONArray().apply {
                info?.episodes.orEmpty().forEach { put(JSONObject().put("season", it.season).put("episode", it.episode).put("title", it.title).put("plot", it.plot)) }
            })
    }

    private class Playing(val link: String, val atMs: Long, val user: LiveUserState, val json: JSONObject)
    @Volatile private var playing: Playing? = null

    /**
     * What Nuvio's player has on, and where that is in these lists when it's one of theirs. Of one that's locked nothing is
     * told but that something plays. Asked every other second, so it's looked up once in a while.
     */
    suspend fun playing(): JSONObject? {
        val now = liveTv.film() ?: return null
        val user = prefs.userState.first()
        val link = "${now.url} ${now.season} ${now.episode}"
        playing?.takeIf { it.link == link && it.user == user && System.currentTimeMillis() - it.atMs in 0..KEEP_MS }?.let { return it.json }
        val uid = repository.uidOfLink(now.url) ?: now.contentId?.let(VodHomeIds::uidOf)
        val known = uid?.let { repository.itemByUid(it) }
        val item = known?.let { try { allowed(it.uid) } catch (e: WebRemote.Refused) { null } }
        val json = when {
            known != null && item == null -> JSONObject()
            item == null -> JSONObject().put("name", now.name).put("season", now.season).put("episode", now.episode)
            else -> JSONObject().put("id", item.uid).put("name", OnDemandDatabase.displayTitle(item.name)).put("season", now.season).put("episode", now.episode)
                .put("kind", item.kind.key).put("group", item.group).put("others", user.leavesOut(item.group)).put("year", item.year).put("rating", rating(item.rating))
                .put("poster", web(repository.cachedPosters(listOf(item))[item.uid]) ?: web(item.icon)).put("provider", providers()[item.playlistId])
        }
        playing = Playing(link, System.currentTimeMillis(), user, json)
        return json
    }

    /** Plays it on the TV, straight from the provider, where it was left. */
    suspend fun watch(id: String, season: Int?, episode: Int?) {
        val item = allowed(id)
        if (item.kind == VodKind.SERIES && (season == null || episode == null)) refuse("Pick an episode.")
        val link = Uri.Builder().scheme("nuvio").authority("livetv").appendPath("ondemand").appendPath(item.uid)
            .apply { if (season != null && episode != null) appendQueryParameter("season", "$season").appendQueryParameter("episode", "$episode") }.build()
        if (!liveTv.open(link)) refuse("Open the app on the TV first.")
    }

    /**
     * The provider's own link to it, as it is, for the tablet app to play there. It has the login in it, so it's only given
     * with its setting on. The TV has no part in the playing, but the provider has to have a connection left for it
     * ([anyway]: not looked at; [before]: see [checkConnection]).
     */
    suspend fun link(id: String, season: Int?, episode: Int?, before: Int = 0, anyway: Boolean = false): JSONObject {
        if (!prefs.currentSettings().webViewLinks) refuse("Links for the tablet app are off. On the TV: Settings, Live TV, WebView, Links for the tablet app.")
        val item = allowed(id)
        val name = OnDemandDatabase.displayTitle(item.name)
        val url = if (item.kind == VodKind.SERIES) {
            if (season == null || episode == null) refuse("Pick an episode.")
            repository.info(item)?.episodes?.firstOrNull { it.season == season && it.episode == episode }?.let { repository.episodeUrl(it) }
        } else repository.movieUrl(item)
        if (url.isNullOrBlank()) refuse("The provider doesn't have it any more.")
        // A portal's is made for one box and one play.
        if (web(url) == null) refuse("This provider's movies only play in the TV app.")
        if (!anyway) checkConnection(item.playlistId, before)
        return JSONObject().put("url", url).put("title", if (item.kind == VodKind.SERIES) "$name · S${season}E$episode" else name)
    }

    /** Opens its page on the TV, the one a click on it in On Demand opens there, with Play on it. */
    suspend fun page(id: String) {
        val item = allowed(id)
        if (repository.isAdult(item)) refuse("This one has no page on the TV. Play it instead.")
        val series = item.kind == VodKind.SERIES
        val hit = repository.savedMatches(listOf(item))[item.uid]?.first
            ?: withTimeoutOrNull(LOOK_MS) { runCatching { titles.matchFor(OnDemandDatabase.displayTitle(item.name), series, item.year, urgent = true) }.getOrNull() }
        val own = hit?.takeIf { it.addonBaseUrl != VodMatchJson.TMDB_SOURCE && it.meta.id.isNotBlank() }
        val known = own?.meta?.id ?: hit?.meta?.imdbId?.takeIf { it.isNotBlank() }
            ?: item.tmdbId?.toIntOrNull()?.let { t -> withTimeoutOrNull(LOOK_MS) { runCatching { tmdb.tmdbToImdb(t, if (series) "tv" else "movie") }.getOrNull() } }
            ?: refuse("Nuvio doesn't know this title, so it has no page. Play it instead.")
        val link = Uri.Builder().scheme("nuvio").authority("livetv").appendPath("title").appendPath(known).appendQueryParameter("copy", item.uid)
            .appendQueryParameter("type", own?.let { it.meta.rawType.ifBlank { it.type } } ?: if (series) "series" else "movie")
            .apply { own?.let { appendQueryParameter("addon", it.addonBaseUrl) } }.build()
        if (!liveTv.open(link)) refuse("Open the app on the TV first.")
    }

    /** Not one from a group that's locked, however it's asked for, nor from a hidden one unless [others] may be. */
    private suspend fun allowed(id: String, others: Boolean = true): VodItem {
        val item = repository.itemByUid(id) ?: refuse("It isn't in the playlist any more.")
        val v = view(item.kind, others && prefs.userState.first().leavesOut(item.group))
        val out = item.group in v.out || item.playlistId in v.user.hiddenPlaylists
        if (out || (ParentalControls.adultLocked(v.settings) && repository.isAdult(item))) refuse("This one is locked. Open it on the TV with the PIN.")
        return item
    }

    private suspend fun providers(): Map<String, String> = prefs.playlists.first().associate { it.id to it.name }
    private val VodItem.group get() = "${kind.key}:$playlistId:$categoryId"
    private fun refuse(why: String): Nothing = throw WebRemote.Refused(why)
    private fun web(address: String?) = address?.takeIf { it.startsWith("http") }
    /** "7.834" is 7.8, and none is none. */
    private fun rating(text: String?): String? = text?.trim()?.toDoubleOrNull()?.takeIf { it > 0 }?.let { "%.1f".format(java.util.Locale.US, it) }

    private companion object {
        const val LOOK_MS = 4_000L
        const val KEEP_MS = 30_000L
    }
}
