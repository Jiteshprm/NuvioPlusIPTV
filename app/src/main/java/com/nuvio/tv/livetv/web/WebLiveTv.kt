package com.nuvio.tv.livetv.web

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.nuvio.tv.R
import com.nuvio.tv.livetv.data.LiveTvChannelStore
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.LiveTvRepository
import com.nuvio.tv.livetv.home.homeRowEntries
import com.nuvio.tv.livetv.model.ChannelGroup
import com.nuvio.tv.livetv.model.ChannelPlacement
import com.nuvio.tv.livetv.model.ChannelSort
import com.nuvio.tv.livetv.model.EpgProgram
import com.nuvio.tv.livetv.model.FavoriteSeparator
import com.nuvio.tv.livetv.model.FavoriteSeparators
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.model.LiveUserState
import com.nuvio.tv.livetv.mui.muiGroupEntries
import com.nuvio.tv.livetv.parental.ParentalControls
import com.nuvio.tv.livetv.player.LiveTvPlaybackController
import com.nuvio.tv.livetv.player.LiveTvPlayerHooks
import com.nuvio.tv.livetv.power.TvPower
import com.nuvio.tv.livetv.record.LiveTvRecorder
import com.nuvio.tv.livetv.ui.LiveTvFullscreen
import com.nuvio.tv.livetv.ui.LiveTvUiState
import com.nuvio.tv.livetv.ui.buildUi
import com.nuvio.tv.livetv.ui.sameForLiveTvLists
import com.nuvio.tv.livetv.ui.titleMarks
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** The Live TV panel for the web page: the same groups, channels and shows as on the TV, and changing channel. */
@Singleton
class WebLiveTv @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: LiveTvRepository,
    private val channelStore: LiveTvChannelStore,
    private val prefs: LiveTvPreferences,
    private val playback: LiveTvPlaybackController,
    private val hooks: LiveTvPlayerHooks,
    private val recorder: LiveTvRecorder,
) {
    /** A list worked out before, and what it was worked out from. */
    private class Built(
        val channels: List<LiveChannel>, val user: LiveUserState, val settings: LiveTvSettings, val unlocked: Set<String>,
        val group: String?, val ui: LiveTvUiState,
    )

    private val building = Mutex()
    private val built = ArrayDeque<Built>()

    /** [group] (null: the one Live TV opens on) as the TV lists it. Kept: a big playlist takes a while. */
    private suspend fun list(group: String?): Triple<LiveTvUiState, LiveUserState, LiveTvSettings> {
        repository.ensureLoaded()
        withTimeoutOrNull(10_000) { channelStore.displayChannels.first { it.isNotEmpty() } }
        val channels = channelStore.displayChannels.value
        val user = prefs.userState.first()
        val settings = prefs.currentSettings()
        val unlocked = ParentalControls.unlocked.value
        val ui = building.withLock {
            built.removeAll { it.channels !== channels || it.unlocked != unlocked || it.settings != settings || !sameForLiveTvLists(it.user, user) }
            built.firstOrNull { it.group == group }?.ui ?: withContext(Dispatchers.Default) {
                buildUi(channels, user, settings, group, "", true, exactGroup = group != null, context = context)
            }.also { built.addFirst(Built(channels, user, settings, unlocked, group, it)); while (built.size > KEPT) built.removeLast() }
        }
        return Triple(ui, user, settings)
    }

    suspend fun groups(): JSONObject {
        val (ui, _, settings) = list(null)
        val names = prefs.playlists.first().associate { it.id to it.name }
        // Under a heading per playlist, all of its groups together, as on the TV: the saved order can have them mixed.
        var section: String? = null
        return JSONObject().put("selected", ui.selectedGroupId).put("groups", JSONArray().apply {
            muiGroupEntries(ui.groups, settings.groupPlaylistHeadings, emptySet(), names).forEach { row ->
                if (row.heading != null) section = row.headingName
                row.group?.let { g ->
                    put(JSONObject().put("id", g.id).put("title", g.title).put("count", g.count).put("locked", isLocked(g)).put("section", section))
                }
            }
        })
    }

    private fun isLocked(g: ChannelGroup) = g.locked && g.id !in ParentalControls.unlocked.value

    /** Channels [offset] on, [limit] of them, of [group], those with [query] in their name. */
    suspend fun channels(group: String, query: String, offset: Int, limit: Int): JSONObject {
        val (ui, user, settings) = list(group)
        // A locked group is opened with the PIN on the TV, never from here.
        val locked = ui.groups.any { it.id == group && isLocked(it) }
        val all = if (locked) emptyList() else ui.channels.let { l -> if (query.isEmpty()) l else l.filter { it.name.contains(query, true) } }
        val page = all.drop(offset).take(limit)
        repository.loadChannelWindow(page.map { it.key })
        val shows = homeRowEntries(page, repository.programs.value, System.currentTimeMillis(), settings.epgOffsetMinutes, false, "", repository::guideKeyFor)
        val favorites = user.favorites.toHashSet()
        val recording = recorder.recordings.value.filter { it.isRecording }.mapTo(HashSet()) { ChannelPlacement.baseKeyOf(it.channelKey) }
        val separated = group == ChannelGroup.FAVORITES && query.isEmpty() &&
            (settings.channelSort == ChannelSort.PLAYLIST || ChannelGroup.FAVORITES in user.ownOrderLists)
        val separators = if (!separated) emptyMap() else FavoriteSeparators.above(user.favoriteSeparators, user.favorites, all.map { it.key })
        return JSONObject().put("total", all.size)
            .put("end", json(separators[FavoriteSeparators.END]))
            .put("channels", JSONArray().apply {
                shows.forEach { e ->
                    put(json(e.channel).put("favorite", e.channel.key in favorites).put("catchup", e.channel.catchup != null)
                        .put("recording", ChannelPlacement.baseKeyOf(e.channel.key) in recording)
                        .put("now", e.now?.takeIf { !LiveTvRepository.isPlaceholderTitle(it.title) }?.let { json(it) })
                        .put("separators", json(separators[e.channel.key])))
                }
            })
    }

    private fun json(list: List<FavoriteSeparator>?) = JSONArray().apply { list?.forEach { put(JSONObject().put("text", it.text).put("icon", it.icon)) } }

    private fun json(c: LiveChannel) = JSONObject().put("key", c.key).put("name", c.name).put("number", c.number).put("group", c.group)
        .put("logo", (c.logo?.takeIf { it.isNotBlank() } ?: c.logoBackup)?.takeIf { it.startsWith("http") })

    private fun json(p: EpgProgram) = JSONObject().put("title", titleMarks(p.title).title).put("start", p.startMs).put("stop", p.stopMs).put("episode", p.episode)

    private fun playing(): LiveChannel? = playback.state.value.channelKey?.let { key ->
        channelStore.displayedChannel(key) ?: channelStore.displayedChannel(ChannelPlacement.baseKeyOf(key)) ?: playback.playingChannel?.takeIf { it.key == key }
    }

    fun playingName(): String = playing()?.name.orEmpty()

    suspend fun state(): JSONObject {
        val s = playback.state.value
        val channel = playing()
        return JSONObject()
            .put("app", context.getString(R.string.app_name))
            .put("front", WebScreen.inFront())
            .put("time", System.currentTimeMillis())
            .put("use24h", prefs.currentSettings().use24HourClock)
            .put("channel", channel?.let { JSONObject().put("key", s.channelKey).put("name", it.name) })
            .put("title", s.catchupTitle)
            .put("paused", s.userPaused).put("buffering", s.isBuffering).put("error", s.error)
            .put("stream", stream(channel != null, s.userPaused))
            .put("drive", WebDrive.json(System.currentTimeMillis()))
            .put("asleep", playback.asleep)
            .put("tv", TvPower.state.value.let { JSONObject().put("on", it.on).put("name", it.tv?.label).put("since", it.sinceMs) })
    }

    private fun stream(playing: Boolean, paused: Boolean): JSONObject {
        val format = WebStream.relay.format
        val ready = playing && format != null && !paused
        return JSONObject().put("ready", ready).put("video", format?.video).put("audio", format?.audio).put("aac", WebSound.can(format?.audio)).put("why", when {
            ready -> null
            !playing -> "Nothing is playing on the TV. Pick a channel below."
            paused -> "The TV is paused."
            else -> "Waiting for this channel. If it stays like this, its stream isn't one that can be copied."
        })
    }

    /** What's playing: its show with the description, and the ones after it. */
    suspend fun info(): JSONObject {
        val channel = playing() ?: return JSONObject()
        val out = JSONObject().put("channel", json(channel)).put("title", playback.state.value.catchupTitle)
        val shift = prefs.currentSettings().epgOffsetMinutes * 60_000L
        val now = System.currentTimeMillis() - shift
        val list = repository.listingsBetween(channel.key, now, now + NEXT_MS).sortedBy { it.startMs }
        fun shown(p: EpgProgram) = json(p.copy(startMs = p.startMs + shift, stopMs = p.stopMs + shift))
        list.firstOrNull { it.isLive(now) && !LiveTvRepository.isPlaceholderTitle(it.title) }?.let { p ->
            val about = p.description ?: repository.programDetails(channel.key, p.startMs)?.description
            out.put("now", shown(p).put("description", about))
        }
        return out.put("next", JSONArray().apply { list.filter { it.startMs > now }.take(6).forEach { put(shown(it)) } })
    }

    /** Plays [key] on the TV. False when the app isn't on it and can't be brought there. */
    suspend fun zap(key: String): Boolean {
        val channel = channelStore.displayedChannel(key) ?: channelStore.displayedChannel(ChannelPlacement.baseKeyOf(key)) ?: return false
        if (ParentalControls.isLocked(channel.groupId, channel.group, prefs.currentSettings(), prefs.userState.first().lockedGroups)) throw WebRemote.Refused("This channel is locked. Open it on the TV with the PIN.")
        if (WebScreen.inFront() && LiveTvFullscreen.active.value && withContext(Dispatchers.Main) { hooks.zapFromWeb(channel) }) return true
        // Anywhere else in the app, or outside it: the link the TV's own home screen rows open channels with.
        val link = Uri.Builder().scheme("nuvio").authority("livetv").appendPath("channel").appendPath(ChannelPlacement.baseKeyOf(channel.key)).build()
        return open(link)
    }

    /** Opens one of the app's own links on the TV. False when another app is on it, and the box isn't rooted. */
    suspend fun open(link: Uri): Boolean {
        val target = ComponentName(context.packageName, "com.nuvio.tv.MainActivity")
        if (WebScreen.inFront()) return runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, link).setComponent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }.isSuccess
        val quoted = link.toString().replace("'", "%27")
        return withContext(Dispatchers.IO) { RootShell.run("am start -a android.intent.action.VIEW -n '${target.flattenToString()}' -d '$quoted'") }
    }

    private companion object {
        const val KEPT = 4
        const val NEXT_MS = 12 * 60 * 60_000L
    }
}
