package com.nuvio.tv.livetv.web

import com.nuvio.tv.livetv.inAppLanguage
import android.content.Context
import com.nuvio.tv.livetv.data.LiveTvChannelStore
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.model.ChannelPlacement
import com.nuvio.tv.livetv.parental.ParentalControls
import com.nuvio.tv.livetv.player.LiveTvPlaybackController
import com.nuvio.tv.livetv.sports.CHIP_ALL
import com.nuvio.tv.livetv.sports.ChannelMatch
import com.nuvio.tv.livetv.sports.GameState
import com.nuvio.tv.livetv.sports.Sport
import com.nuvio.tv.livetv.sports.SportsCatalog
import com.nuvio.tv.livetv.sports.SportsEvent
import com.nuvio.tv.livetv.sports.SportsLaunch
import com.nuvio.tv.livetv.sports.SportsPageLists
import com.nuvio.tv.livetv.sports.SportsPageQuery
import com.nuvio.tv.livetv.sports.SportsRecordings
import com.nuvio.tv.livetv.sports.SportsRepository
import com.nuvio.tv.livetv.sports.cornerStatus
import com.nuvio.tv.livetv.sports.displayNote
import com.nuvio.tv.livetv.sports.displaySubtitle
import com.nuvio.tv.livetv.sports.endEstimate
import com.nuvio.tv.livetv.sports.isMine
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Sports for the web page: the games of the TV's Sports page, with the channels that show them. */
@Singleton
class WebSports @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repo: SportsRepository,
    private val prefs: LiveTvPreferences,
    private val channelStore: LiveTvChannelStore,
    private val playback: LiveTvPlaybackController,
    private val liveTv: WebLiveTv,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var leaving: Job? = null

    /** The tab is open: scores are kept fresh and channels looked for, as while the page is on the TV; until it's quiet for a while. */
    private suspend fun looking(all: Boolean) = withContext(Dispatchers.Main) {
        if (leaving == null) { repo.start(); repo.setViewing(true) }
        // Never less than the TV's own page asks for.
        if (all) repo.setViewScope(true)
        leaving?.cancel()
        leaving = scope.launch { delay(LOOKED_FOR_MS); leaving = null; repo.setViewing(false) }
    }

    /** My Sports ([all] false): what's on, today's and the next week's. Everything ([all]): a [day] (0 is today), or one [sport] of it. */
    suspend fun games(all: Boolean, day: Int, sport: String): JSONObject {
        looking(all)
        val live = prefs.currentSettings()
        val settings = repo.settings.value
        val follows = repo.follows.value
        val now = System.currentTimeMillis()
        val known = repo.known.value
        val page = withContext(Dispatchers.Default) {
            SportsPageLists.build(repo, SportsPageQuery(if (all) day.coerceIn(-1, SportsRepository.DAYS_AHEAD) else 0, CHIP_ALL, sport.takeIf { all && it.isNotEmpty() }, null),
                repo.events.value, known, repo.matches.value, follows, settings, channelStore.displayChannels.value.isNotEmpty(), now)
        }
        val s = page.sections
        fun shown(list: List<SportsEvent>) = if (all) list else list.filter { isMine(it, follows) }
        val sections = ArrayList<Pair<String, List<SportsEvent>>>()
        sections += "live" to shown(s.live)
        sections += "week" to shown(s.weekLong)
        sections += "today" to shown(s.upcoming)
        if (!all) {
            val from = repo.dayStart(1); val until = repo.dayStart(SportsRepository.DAYS_AHEAD + 1)
            sections += "upcoming" to known.filter { it.state == GameState.PRE && it.startMs in from until until && isMine(it, follows) }.sortedBy { it.startMs }
        }
        sections += "finished" to shown(s.finished)
        val picked = SportsLaunch.pickedGame(playback.state.value.channelKey)
        val open = Openable()
        return JSONObject().put("loading", repo.loading.value).put("matching", repo.matching.value).put("follows", !follows.isEmpty)
            .put("sports", JSONArray().apply { if (all) page.allSports.forEach { put(JSONObject().put("id", it.name).put("name", context.inAppLanguage().getString(it.labelRes)).put("icon", it.icon)) } })
            .put("sections", JSONArray().apply {
                sections.filter { it.second.isNotEmpty() }.forEach { (name, games) ->
                    put(JSONObject().put("name", name).put("games", JSONArray().apply {
                        games.take(MOST_GAMES).forEach { ev ->
                            val channels = open.of(ev)
                            put(json(ev, live.use24HourClock, settings.hideScores).put("on", channels.firstOrNull()?.channel?.name).put("channels", channels.size).put("playing", ev.id == picked))
                        }
                    }))
                }
            })
    }

    /** One game, with every channel that shows it. */
    suspend fun game(id: String): JSONObject {
        looking(true)
        val ev = repo.eventById(id) ?: throw WebRemote.Refused("That game isn't listed any more.")
        val live = prefs.currentSettings()
        val playing = playback.state.value.channelKey?.let(ChannelPlacement::baseKeyOf)
        val playlists = prefs.playlists.first().associate { it.id to it.name }.takeIf { it.size > 1 }.orEmpty()
        return json(ev, live.use24HourClock, repo.settings.value.hideScores)
            .put("subtitle", displaySubtitle(context, ev)).put("note", displayNote(context, ev)).put("about", ev.about).put("matching", repo.matching.value)
            // As Record on the TV: a little early, and as long as such a game takes.
            .put("recordStart", ev.startMs - maxOf(SportsRecordings.EARLY_MS, live.recordPreMinutes * 60_000L))
            .put("recordStop", endEstimate(ev) + live.recordPostMinutes * 60_000L)
            .put("channels", JSONArray().apply {
                Openable().of(ev).take(MOST_CHANNELS).forEach { m ->
                    put(JSONObject().put("key", m.channel.key).put("name", m.channel.name).put("logo", web(m.channel.logo)).put("quality", m.quality)
                        .put("playlist", playlists[m.channel.sourceId]).put("sure", m.sure).put("playing", ChannelPlacement.baseKeyOf(m.channel.key) == playing))
                }
            })
    }

    /** Puts [channel] on the TV for [game], so another copy of it is one that shows the same game. */
    suspend fun watch(channel: String, game: String): Boolean {
        withContext(Dispatchers.Main) { SportsLaunch.pickGame(game, channel) }
        return liveTv.zap(channel)
    }

    /** The channels that can be opened from here: not a locked one, nor an add-on's stream. */
    private inner class Openable {
        private val known = HashMap<String, Boolean>()
        suspend fun of(ev: SportsEvent): List<ChannelMatch> {
            val all = repo.matches.value[ev.id] ?: return emptyList()
            val settings = prefs.currentSettings()
            val locked = prefs.userState.first().lockedGroups
            return all.filter { m ->
                known.getOrPut(m.channel.key) {
                    val c = channelStore.displayedChannel(m.channel.key) ?: channelStore.displayedChannel(ChannelPlacement.baseKeyOf(m.channel.key))
                    c != null && !ParentalControls.isLocked(c.groupId, c.group, settings, locked)
                }
            }.distinctBy { it.channel.key }
        }
    }

    private fun json(ev: SportsEvent, use24h: Boolean, hideScores: Boolean): JSONObject {
        val league = SportsCatalog.league(ev.leagueId)
        return JSONObject().put("id", ev.id).put("title", ev.title).put("league", league?.name).put("state", ev.state.name.lowercase())
            .put("start", ev.startMs).put("time", ev.hasTime).put("status", cornerStatus(context, ev, use24h, hideScores))
            .put("sides", JSONArray().apply {
                // Two that play each other; a tournament's players or a race's field aren't sides.
                ev.ordered(league?.sport ?: Sport.OTHER).takeIf { it.size == 2 }?.forEach { side ->
                    put(JSONObject().put("name", side.team.name).put("logo", web(side.team.logo)).put("color", side.team.color?.let { "#%06x".format(it and 0xFFFFFF) })
                        .put("score", side.score?.takeIf { ev.hasScore && !hideScores && it.isNotBlank() }).put("winner", side.winner && !hideScores))
                }
            })
    }

    private fun web(address: String?) = address?.takeIf { it.startsWith("http") }

    private companion object {
        const val LOOKED_FOR_MS = 60_000L
        const val MOST_GAMES = 150
        const val MOST_CHANNELS = 60
    }
}
