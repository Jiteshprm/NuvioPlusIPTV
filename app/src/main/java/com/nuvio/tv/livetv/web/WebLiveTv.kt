package com.nuvio.tv.livetv.web

import com.nuvio.tv.livetv.inAppLanguage
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.media3.exoplayer.ExoPlayer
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
import com.nuvio.tv.livetv.ondemand.NowOnDemand
import com.nuvio.tv.livetv.parental.ParentalControls
import com.nuvio.tv.livetv.player.LiveTvPlaybackController
import com.nuvio.tv.livetv.player.LiveTvPlayerHooks
import com.nuvio.tv.livetv.player.PictureShape
import com.nuvio.tv.livetv.power.TvPower
import com.nuvio.tv.livetv.record.LiveTvRecorder
import com.nuvio.tv.livetv.startup.AppCopies
import com.nuvio.tv.livetv.ui.LiveTvFullscreen
import com.nuvio.tv.livetv.ui.LiveTvUiState
import com.nuvio.tv.livetv.ui.buildUi
import com.nuvio.tv.livetv.ui.pictureAndSoundRows
import com.nuvio.tv.livetv.ui.sameForLiveTvLists
import com.nuvio.tv.livetv.ui.sortLiveTvChannels
import com.nuvio.tv.livetv.ui.streamInfoRows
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

    /** Channels [offset] on, [limit] of them, of [group], those with [query] in their name. [catchup]: only channels whose past shows can be watched. */
    suspend fun channels(group: String, query: String, offset: Int, limit: Int, catchup: Boolean = false): JSONObject {
        val (ui, user, settings) = list(group)
        // A locked group is opened with the PIN on the TV, never from here.
        val locked = ui.groups.any { it.id == group && isLocked(it) }
        val all = if (locked) emptyList() else ui.channels.let { l -> if (query.isEmpty() && !catchup) l else l.filter { it.name.contains(query, true) && (!catchup || it.catchup != null) } }
        val separated = group == ChannelGroup.FAVORITES && query.isEmpty() && !catchup &&
            (settings.channelSort == ChannelSort.PLAYLIST || ChannelGroup.FAVORITES in user.ownOrderLists)
        val separators = if (!separated) emptyMap() else FavoriteSeparators.above(user.favoriteSeparators, user.favorites, all.map { it.key })
        return page(all, offset, limit, user, settings, separators)
    }

    /** What [search] found last: the page asks for it a part at a time, and again to keep its shows up to date. */
    private class Found(val among: List<LiveChannel>, val group: String, val query: String, val catchup: Boolean, val channels: List<LiveChannel>)

    @Volatile private var found: Found? = null

    /**
     * As [channels], of every group: the TV's own or, with [others], the ones hidden there. Nothing of a locked group.
     * [query]: words that are all in the name, in any order. Those of [group], the one that was on screen, come first.
     */
    suspend fun search(group: String, query: String, catchup: Boolean, others: Boolean, offset: Int, limit: Int): JSONObject {
        val user = prefs.userState.first()
        val settings = prefs.currentSettings()
        fun List<LiveChannel>.matching(own: (LiveChannel) -> Boolean): List<LiveChannel> {
            val words = ChannelWords(query)
            return filter { (!catchup || it.catchup != null) && words.isIn(it.name) }.partition(own).let { (first, rest) -> first + rest }
        }
        if (others) {
            val all = otherList(OTHERS, user, settings)
            return page(withContext(Dispatchers.Default) { all.matching { it.groupId == group } }, offset, limit, user, settings, emptyMap())
        }
        val among = list(null).first.allVisibleChannels
        val last = found?.takeIf { it.among === among && it.group == group && it.query == query && it.catchup == catchup }
            ?: run {
                // Favorites and groups of the user's own hold channels of other groups.
                val own = list(group).first.channels.mapTo(HashSet()) { ChannelPlacement.baseKeyOf(it.key) }
                withContext(Dispatchers.Default) { Found(among, group, query, catchup, among.matching { it.key in own }) }
            }.also { found = it }
        return page(last.channels, offset, limit, user, settings, emptyMap())
    }

    private suspend fun page(all: List<LiveChannel>, offset: Int, limit: Int, user: LiveUserState, settings: LiveTvSettings, separators: Map<String, List<FavoriteSeparator>>): JSONObject {
        val page = all.drop(offset).take(limit)
        repository.loadChannelWindow(page.map { it.key })
        val shows = homeRowEntries(page, repository.programs.value, System.currentTimeMillis(), settings.epgOffsetMinutes, false, "", repository::guideKeyFor)
        val favorites = user.favorites.toHashSet()
        val recording = recorder.recordings.value.filter { it.isRecording }.mapTo(HashSet()) { ChannelPlacement.baseKeyOf(it.channelKey) }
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

    /**
     * What's hidden on the TV one by one: groups, and channels of groups that are shown. Looked up in the app's own list of
     * channels each time it's asked for, and nothing of it is kept: most of the time nobody looks. A playlist this profile
     * doesn't show isn't part of it.
     */
    private suspend fun hidden(user: LiveUserState): Sequence<LiveChannel> {
        repository.ensureLoaded()
        withTimeoutOrNull(10_000) { channelStore.displayChannels.first { it.isNotEmpty() } }
        return channelStore.displayChannels.value.asSequence().filter { (it.groupId in user.hiddenGroups || it.key in user.hiddenChannels) && !user.hidesPlaylistOf(it) }
    }

    private class Hidden(val id: String, val title: String, val playlist: String, val locked: Boolean) { var count = 0 }

    /** The hidden groups, under their playlists, with [OTHERS] for all of them together in front. */
    suspend fun otherGroups(): JSONObject = withContext(Dispatchers.Default) {
        val user = prefs.userState.first()
        val settings = prefs.currentSettings()
        val names = prefs.playlists.first().associate { it.id to it.name }
        val found = LinkedHashMap<String, Hidden>()
        for (c in hidden(user)) found.getOrPut(c.groupId) { Hidden(c.groupId, c.group, c.sourceId, ParentalControls.isLocked(c.groupId, c.group, settings, user.lockedGroups)) }.count++
        val place = user.groupOrder.withIndex().associate { (i, id) -> id to i }
        val groups = found.values.sortedBy { place[it.id] ?: Int.MAX_VALUE }.groupBy { it.playlist }.values.flatten()
        JSONObject().put("selected", (groups.firstOrNull { !it.locked })?.id).put("groups", JSONArray().apply {
            if (groups.size > 1) put(JSONObject().put("id", OTHERS).put("title", "All of them").put("count", groups.filter { !it.locked }.sumOf { it.count }).put("locked", false))
            groups.forEach { put(JSONObject().put("id", it.id).put("title", it.title).put("count", it.count).put("locked", it.locked).put("section", names[it.playlist])) }
        })
    }

    /** As [channels], of a group of [otherGroups]. */
    suspend fun otherChannels(group: String, query: String, offset: Int, limit: Int, catchup: Boolean = false): JSONObject {
        val user = prefs.userState.first()
        val settings = prefs.currentSettings()
        return page(otherList(group, user, settings) { it.name.contains(query, true) && (!catchup || it.catchup != null) }, offset, limit, user, settings, emptyMap())
    }

    private suspend fun otherList(group: String, user: LiveUserState, settings: LiveTvSettings, wanted: (LiveChannel) -> Boolean = { true }): List<LiveChannel> =
        withContext(Dispatchers.Default) {
            val locked = HashMap<String, Boolean>()
            val list = hidden(user).filter { (group == OTHERS || it.groupId == group) && wanted(it) }
                .filter { c -> !locked.getOrPut(c.groupId) { ParentalControls.isLocked(c.groupId, c.group, settings, user.lockedGroups) } }.toList()
            sortLiveTvChannels(list, settings.channelSort)
        }

    /**
     * Where [key]'s channel is in the lists: in [group] of the page's when it's there, else in its own group, which can be
     * one that's hidden on the TV. Nothing when it isn't in any (or is too far down to go to).
     */
    suspend fun place(key: String, group: String, others: Boolean): JSONObject {
        val base = ChannelPlacement.baseKeyOf(key)
        fun List<LiveChannel>.found(inOthers: Boolean, group: String): JSONObject? {
            val at = indexOfFirst { it.key == key }.let { i -> if (i >= 0) i else indexOfFirst { ChannelPlacement.baseKeyOf(it.key) == base } }
            return if (at !in 0 until FAR) null else JSONObject().put("others", inOthers).put("group", group).put("index", at).put("key", this[at].key)
        }
        val (ui, user, settings) = list(null)
        val shown = ui.groups.filter { !isLocked(it) }.mapTo(HashSet()) { it.id }
        suspend fun own(g: String) = if (g in shown) list(g).first.channels.found(false, g) else null
        if (group.isNotEmpty()) (if (others) otherList(group, user, settings).found(true, group) else own(group))?.let { return it }
        val c = channelStore.displayedChannel(key) ?: channelStore.displayedChannel(base) ?: return JSONObject()
        if (c.groupId in user.hiddenGroups || c.key in user.hiddenChannels) return otherList(c.groupId, user, settings).found(true, c.groupId) ?: JSONObject()
        return own(c.groupId) ?: ui.selectedGroupId?.let { own(it) } ?: JSONObject()
    }

    private fun json(list: List<FavoriteSeparator>?) = JSONArray().apply { list?.forEach { put(JSONObject().put("text", it.text).put("icon", it.icon)) } }

    private fun json(c: LiveChannel) = JSONObject().put("key", c.key).put("name", c.name).put("number", c.number).put("group", c.group).put("playlist", c.sourceName)
        .put("logo", (c.logo?.takeIf { it.isNotBlank() } ?: c.logoBackup)?.takeIf { it.startsWith("http") })

    private fun json(p: EpgProgram) = JSONObject().put("title", titleMarks(p.title).title).put("start", p.startMs).put("stop", p.stopMs).put("episode", p.episode)

    /** The movie or episode that's on, in Nuvio's player. Live TV isn't then, though its screen can still be open behind it. */
    internal fun film(): NowOnDemand.Source? = NowOnDemand.source?.takeIf { !LiveTvFullscreen.active.value }

    private fun playing(): LiveChannel? = if (film() != null) null else playback.state.value.channelKey?.let { key ->
        channelStore.displayedChannel(key) ?: channelStore.displayedChannel(ChannelPlacement.baseKeyOf(key)) ?: playback.playingChannel?.takeIf { it.key == key }
    }

    /** The picture and the sound of what's on: Stream info on the TV, without where it comes from. */
    suspend fun info(): JSONObject {
        val shapes = prefs.pictureShapes.first()
        val rows = withContext(Dispatchers.Main) {
            val film = film()
            val channel = playing()
            when {
                film != null -> filmRows(film)
                channel != null -> streamInfoRows(context, playback.player, channel, PictureShape.of(shapes[channel.key] ?: shapes[ChannelPlacement.baseKeyOf(channel.key)]),
                    playback.captionsInfo(), null, playback.averageBitrate(), source = false)
                else -> emptyList()
            }
        }
        return JSONObject().put("rows", JSONArray().apply { rows.forEach { (name, value) -> put(JSONObject().put("name", name).put("value", value)) } })
    }

    private fun filmRows(film: NowOnDemand.Source): List<Pair<String, String>> {
        val i = film.info
        val exo = film.player as? ExoPlayer
        val more = listOfNotNull(i.hdr.takeIf { it.isNotEmpty() }?.joinToString(" · "), i.bitDepth?.let { "$it bit" }).joinToString(" · ")
        val rows = if (exo != null) pictureAndSoundRows(context, exo, PictureShape.AUTO) else buildList {
            if (i.videoWidth != null && i.videoHeight != null) add(context.inAppLanguage().getString(R.string.stream_info_resolution) to "${i.videoWidth} × ${i.videoHeight}")
            add(context.inAppLanguage().getString(R.string.video_section) to (i.videoCodec ?: context.inAppLanguage().getString(R.string.iptv_player_not_known_yet)))
            i.audioCodec?.let { c -> add(context.inAppLanguage().getString(R.string.audio_section) to listOfNotNull(c, i.audioProfiles.joinToString(" · ").ifEmpty { null },
                i.audioChannels?.let { when (it) { 6 -> "5.1"; 8 -> "7.1"; else -> context.inAppLanguage().getString(R.string.iptv_player_channel_count, it) } }).joinToString(" · ")) }
        }
        return rows + listOfNotNull(
            more.takeIf { it.isNotEmpty() }?.let { "Color" to it },
            exo?.let { context.inAppLanguage().getString(R.string.iptv_player_buffered) to "${it.totalBufferedDuration / 1000} s" })
    }

    fun playingName(): String = playing()?.name.orEmpty()

    /** What was on before nothing was, to go on with; not when it's locked. */
    private suspend fun last(): LiveChannel? {
        val user = prefs.userState.first()
        val c = user.lastChannelKey?.let { channelStore.displayedChannel(it) ?: channelStore.displayedChannel(ChannelPlacement.baseKeyOf(it)) } ?: return null
        return c.takeIf { !user.hidesPlaylistOf(it) && !ParentalControls.isLocked(it.groupId, it.group, prefs.currentSettings(), user.lockedGroups) }
    }

    suspend fun state(): JSONObject {
        val s = playback.state.value
        val channel = playing()
        return JSONObject()
            .put("last", if (channel == null) last()?.let { JSONObject().put("key", it.key).put("name", it.name) } else null)
            .put("app", context.inAppLanguage().getString(R.string.app_name))
            .put("front", WebScreen.inFront())
            .put("time", System.currentTimeMillis())
            .put("use24h", prefs.currentSettings().use24HourClock)
            .put("channel", channel?.let { JSONObject().put("key", s.channelKey).put("name", it.name) })
            .put("title", s.catchupTitle)
            .put("saved", playback.savedRecordingId.takeIf { channel != null })
            .put("paused", s.userPaused).put("buffering", s.isBuffering).put("error", s.error)
            .put("stream", stream(channel != null, s.userPaused))
            .put("drive", WebDrive.json(System.currentTimeMillis()))
            .put("asleep", playback.asleep)
            .put("tv", TvPower.state.value.let { JSONObject().put("on", it.on).put("name", it.tv?.label).put("since", it.sinceMs) })
    }

    private fun stream(playing: Boolean, paused: Boolean): JSONObject {
        val format = WebStream.relay.format
        val local = WebStream.local != null
        val film = film() != null
        val ready = playing && format != null && !paused && !local
        return JSONObject().put("ready", ready).put("recording", film || playing && local).put("video", format?.video).put("audio", format?.audio).put("aac", WebSound.can(format?.audio)).put("why", when {
            ready -> null
            film -> "The TV is playing a movie or an episode, and that can't be streamed here."
            !playing -> "Nothing is playing on the TV. Pick a channel below."
            local -> "The TV is playing a recording from its drive, and that can't be streamed here."
            paused -> "The TV is paused."
            else -> "Waiting for this channel. If it stays like this, its stream isn't one that can be copied."
        })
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
        // The screen that is there takes the link, or else the one its icon opens (see AppCopies).
        val target = AppCopies.open.newest()?.componentName
            ?: runCatching { context.packageManager.getLaunchIntentForPackage(context.packageName)?.component }.getOrNull()
            ?: ComponentName(context.packageName, "com.nuvio.tv.MainActivity")
        if (WebScreen.inFront()) return runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, link).setComponent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }.isSuccess
        val quoted = link.toString().replace("'", "%27")
        return withContext(Dispatchers.IO) { RootShell.run("am start -a android.intent.action.VIEW -n '${target.flattenToString()}' -d '$quoted'") }
    }

    private companion object {
        const val KEPT = 4
        const val OTHERS = "__others__"
        const val FAR = 3_000
    }
}

/**
 * What's typed to find a channel: every word of it, anywhere in the name. Names are full of small raised letters and
 * accents ("ᴴᴰ", "Memória"), which count as the plain ones that a keyboard has.
 */
internal class ChannelWords(query: String) {
    private val words = plain(query).split(' ', '\u00a0').filter { it.isNotEmpty() }

    fun isIn(name: String): Boolean {
        if (words.isEmpty()) return true
        val text = plain(name)
        return words.all { it in text }
    }

    private companion object {
        val MARKS = Regex("\\p{Mn}+")
        fun plain(text: String): String =
            (if (text.all { it.code < 128 }) text else java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKD).replace(MARKS, "")).lowercase(java.util.Locale.ROOT)
    }
}
