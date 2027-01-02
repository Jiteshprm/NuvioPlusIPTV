package com.nuvio.tv.livetv.web

import com.nuvio.tv.livetv.inAppLanguage
import android.content.Context
import android.net.Uri
import com.nuvio.tv.R
import com.nuvio.tv.livetv.calendar.CalendarRepository
import com.nuvio.tv.livetv.calendar.SideMenuPages
import com.nuvio.tv.livetv.data.CatchupUrlBuilder
import com.nuvio.tv.livetv.data.LiveTvChannelStore
import com.nuvio.tv.livetv.data.LiveTvPosterResolver
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.LiveTvRepository
import com.nuvio.tv.livetv.data.ProviderConnections
import com.nuvio.tv.livetv.model.ChannelPlacement
import com.nuvio.tv.livetv.model.EpgProgram
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.Reminder
import com.nuvio.tv.livetv.model.descriptionText
import com.nuvio.tv.livetv.parental.ParentalControls
import com.nuvio.tv.livetv.player.LiveTvPlayerHooks
import com.nuvio.tv.livetv.record.LiveTvRecorder
import com.nuvio.tv.livetv.record.LiveTvRecordingScheduler
import com.nuvio.tv.livetv.record.PickedTimes
import com.nuvio.tv.livetv.record.RecordingLaunch
import com.nuvio.tv.livetv.record.RecordingPriority
import com.nuvio.tv.livetv.record.RecordingStatus
import com.nuvio.tv.livetv.sports.SportsLaunch
import com.nuvio.tv.livetv.ui.LiveTvFullscreen
import com.nuvio.tv.livetv.ui.formatClock
import com.nuvio.tv.livetv.ui.guideSeasonEpisode
import com.nuvio.tv.livetv.ui.titleMarks
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * One channel's guide for the web page: every show there is, back to what the provider still has on channels with
 * catch-up, and for each show what OK on it offers in the TV's own list over full screen.
 */
@Singleton
class WebGuide @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: LiveTvRepository,
    private val channelStore: LiveTvChannelStore,
    private val prefs: LiveTvPreferences,
    private val recorder: LiveTvRecorder,
    private val scheduler: LiveTvRecordingScheduler,
    private val hooks: LiveTvPlayerHooks,
    private val calendar: CalendarRepository,
    private val titles: LiveTvPosterResolver,
    private val liveTv: WebLiveTv,
) {
    private fun refuse(why: String): Nothing = throw WebRemote.Refused(why)
    private fun refuse(why: Int): Nothing = refuse(context.inAppLanguage().getString(why))

    private suspend fun locked(c: LiveChannel) = ParentalControls.isLocked(c.groupId, c.group, prefs.currentSettings(), prefs.userState.first().lockedGroups)

    private suspend fun channel(key: String): LiveChannel {
        val c = channelStore.displayedChannel(key) ?: channelStore.displayedChannel(ChannelPlacement.baseKeyOf(key)) ?: refuse(R.string.iptv_sports_channel_gone)
        if (locked(c)) refuse("This channel is locked. Open it on the TV with the PIN.")
        return c
    }

    /** The guide's own times are moved by the Time shift setting, as everywhere on the TV. */
    private suspend fun shift() = prefs.currentSettings().epgOffsetMinutes * 60_000L

    private suspend fun listed(c: LiveChannel, from: Long, to: Long): List<EpgProgram> {
        val shift = shift()
        return repository.listingsBetween(c.key, from - shift, to - shift).filter { !LiveTvRepository.isPlaceholderTitle(it.title) }
            .map { if (shift == 0L) it else it.copy(startMs = it.startMs + shift, stopMs = it.stopMs + shift) }.sortedBy { it.startMs }.distinctBy { it.startMs }
    }

    private suspend fun about(c: LiveChannel, p: EpgProgram): EpgProgram =
        if (p.descriptionText.isNullOrBlank()) p.copy(description = repository.programDetails(c.key, p.startMs - shift())?.description) else p

    private fun recordingOf(base: String, p: EpgProgram) =
        recorder.recordings.value.filter { it.channelKey == base && it.programStartMs == p.startMs && it.status != RecordingStatus.FAILED }
            // Recorded before and recording again: the one that's running.
            .let { l -> l.firstOrNull { it.isRecording } ?: l.firstOrNull() }

    /** What's being recorded on this channel as it airs, whichever show it began with. */
    private fun running(base: String) = recorder.recordings.value.firstOrNull { it.channelKey == base && it.isRecording && !it.fromOtherTv && !it.fromCatchup }

    /** Every show of [key]'s channel: from the one on now, or with catch-up from as far back as the provider keeps them. */
    suspend fun channelShows(key: String): JSONObject {
        val c = channel(key)
        val settings = prefs.currentSettings()
        val base = ChannelPlacement.baseKeyOf(c.key)
        val now = System.currentTimeMillis()
        val recordingNow = running(base) != null
        val from = c.catchup?.let { now - it.days.coerceAtLeast(1) * DAY } ?: now
        val set = scheduler.schedules.value.filter { it.channel.key == base }.mapTo(HashSet()) { it.listedStartMs }
        val reminders = prefs.userState.first().reminders.filter { it.channelKey == base }.mapTo(HashSet()) { it.startMs }
        return JSONObject().put("key", c.key).put("name", c.name).put("number", c.number).put("group", c.group)
            .put("logo", (c.logo?.takeIf { it.isNotBlank() } ?: c.logoBackup)?.takeIf { it.startsWith("http") })
            .put("catchup", c.catchup != null).put("extra", settings.recordPostMinutes.coerceAtLeast(0))
            .put("running", running(base)?.let { json(it) })
            .put("shows", JSONArray().apply {
                listed(c, from, now + settings.epgFutureDays.coerceAtLeast(1) * DAY).forEach { p ->
                    val rec = recordingOf(base, p)
                    put(JSONObject().put("title", titleMarks(p.title).title).put("episode", p.episode?.takeIf { it.isNotBlank() }).put("start", p.startMs).put("stop", p.stopMs)
                        .put("replay", (p.stopMs <= now && CatchupUrlBuilder.isAvailable(c, p, now)).orNull())
                        .put("mark", when {
                            rec?.isRecording == true || (recordingNow && p.isLive(now)) -> "recording"
                            rec != null -> "recorded"
                            p.startMs in set -> "scheduled"
                            p.startMs in reminders -> "reminder"
                            else -> null
                        })
                        .put("description", if (p.isLive(now)) about(c, p).descriptionText?.takeIf { it.isNotBlank() } else null))
                }
            })
    }

    private fun json(r: com.nuvio.tv.livetv.record.LiveTvRecording) = JSONObject().put("id", r.id).put("title", r.title).put("stop", r.stopAtMs).put("untilStopped", r.recordsUntilStopped)

    private fun Boolean.orNull() = if (this) true else null

    private suspend fun find(key: String, start: Long): Pair<LiveChannel, EpgProgram> {
        val c = channel(key)
        return c to (listed(c, start, start + 1).firstOrNull { it.startMs == start } ?: refuse("That show isn't in the guide any more."))
    }

    /** One show, and what can be done with it: the same, in the same order, as on OK in the TV's list. */
    suspend fun show(key: String, start: Long): JSONObject {
        val (c, listing) = find(key, start)
        val p = about(c, listing)
        val now = System.currentTimeMillis()
        val options = JSONArray()
        fun option(what: String, label: Int, more: JSONObject = JSONObject()) { options.put(more.put("do", what).put("label", context.inAppLanguage().getString(label))) }
        val past = p.stopMs <= now
        val base = ChannelPlacement.baseKeyOf(c.key)
        val saved = if (past) recordingOf(base, p) else null
        fun recording() = when {
            saved?.isRecording == true -> option("stop", R.string.livetv_backups_stop_recording, JSONObject().put("id", saved.id))
            saved != null -> option("recording", R.string.iptv_calendar_play_recording, JSONObject().put("id", saved.id))
            scheduler.isScheduled(c.key, p) -> option("cancel", R.string.livetv_backups_cancel_recording)
            else -> option("record", R.string.livetv_backups_record)
        }
        when {
            past -> if (CatchupUrlBuilder.isAvailable(c, p, now)) {
                option("play", R.string.mui_watch_from_the_start)
                recording()
                // A portal's archive only has whole shows: there's nothing to pick.
                if (c.stalkerRef == null) { option("playbetween", R.string.iptv_times_play_between); option("recordbetween", R.string.iptv_times_record_between) }
            }
            p.startMs <= now -> {
                option("watch", R.string.mui_watch_now)
                val running = running(base)
                if (running == null) option("record", R.string.livetv_backups_record) else {
                    option("stop", R.string.livetv_backups_stop_recording, JSONObject().put("id", running.id))
                    option("end", R.string.iptv_recording_stop_time_change, json(running))
                }
                copies(c).takeIf { it.isNotEmpty() }?.let { l ->
                    val names = prefs.playlists.first().associate { it.id to it.name }
                    option("copies", R.string.mpb_backups, JSONObject().put("copies", JSONArray().apply {
                        l.forEach { put(JSONObject().put("key", it.key).put("name", it.name).put("playlist", names[it.sourceId]).put("logo", it.logo?.takeIf { l -> l.startsWith("http") })) }
                    }))
                }
            }
            else -> {
                option("find", R.string.iptv_guide_find_stream)
                recording()
                val remind = prefs.userState.first().reminders.any { it.channelKey == base && it.startMs == p.startMs }
                option(if (remind) "unremind" else "remind", if (remind) R.string.iptv_guide_cancel_reminder else R.string.iptv_guide_remind_me)
                bell(c, p)?.let { option("bell", it) }
                option("watch", R.string.iptv_guide_watch_this_channel_now)
            }
        }
        return JSONObject().put("title", titleMarks(p.title).title).put("episode", p.episode?.takeIf { it.isNotBlank() }).put("start", p.startMs).put("stop", p.stopMs)
            .put("channel", c.name).put("description", p.descriptionText?.takeIf { it.isNotBlank() }).put("past", past).put("extra", prefs.currentSettings().recordPostMinutes.coerceAtLeast(0))
            // A portal's archive is saved as it is, so there are no times to ask for.
            .put("whole", past && c.stalkerRef != null).put("options", options)
    }

    /** The channel's other copies, in the TV's order, without those this profile doesn't get to see. */
    private suspend fun copies(c: LiveChannel): List<LiveChannel> {
        val base = ChannelPlacement.baseKeyOf(c.key)
        val user = prefs.userState.first()
        return hooks.copiesOf(c).filter { it.key != base && !user.hidesPlaylistOf(it) && !locked(it) }.distinctBy { it.key }
    }

    /** The Calendar's bell, as the TV offers it: not for news and sports, nor without the Calendar. Null: none. */
    private suspend fun bell(c: LiveChannel, p: EpgProgram): Int? {
        if (SideMenuPages.CALENDAR in SideMenuPages.hidden(calendar.settings.value.sideMenuHidden)) return null
        val found = calendar.knownLiveTitle(p, c).let { (title, known) -> if (known) title to true else withTimeoutOrNull(BELL_MS) { calendar.liveTitle(p, c) to true } ?: (null to false) }
        val title = found.first ?: return if (found.second) null else R.string.iptv_calendar_bell_on
        val on = calendar.isLiveBellOn(title, p, c)
        return when {
            title.kind != "series" -> if (on) R.string.iptv_calendar_bell_movie_off else R.string.iptv_calendar_bell_movie_on
            on -> R.string.iptv_calendar_bell_show_off
            else -> R.string.iptv_calendar_bell_show_on
        }
    }

    /** Does [what] with a show; [title], [from], [to] and [days] are what was filled in for it. Returns what to say. */
    suspend fun act(key: String, start: Long, what: String, title: String, from: Long, to: Long, days: Set<Int>): String? {
        val (c, p) = find(key, start)
        val now = System.currentTimeMillis()
        val past = p.stopMs <= now
        val name = title.trim().take(MAX_NAME).ifEmpty { titleMarks(p.title).title }
        when (what) {
            "play" -> return replay(c, p, between = false)
            "playbetween" -> { check(c, from, to, now, aired = true); return replay(c, EpgProgram(startMs = from, stopMs = to, title = name), between = true) }
            "record", "recordbetween" -> {
                if (past || what == "recordbetween") {
                    if (c.stalkerRef != null) return save(c, about(c, p), null)
                    check(c, from, to, now, aired = what == "recordbetween")
                    return save(c, about(c, p), PickedTimes(name, from, to))
                }
                if (p.startMs <= now) return recordNow(c, about(c, p), name, to)
                if (days.any { it !in 1..7 }) refuse("Unknown day")
                length(from, to)
                if (to <= now) refuse("That's in the past.")
                return if (days.isEmpty()) scheduler.add(c, about(c, p), times = PickedTimes(name, from, to)) else scheduler.addManual(c, name, from, to, days)
            }
            "cancel" -> { scheduler.cancel(c.key, p.startMs); return "It won't be recorded." }
            "remind" -> { prefs.addReminder(Reminder(ChannelPlacement.baseKeyOf(c.key), c.name, p.title, p.startMs)); return "The TV will remind you when it starts." }
            "unremind" -> { prefs.removeReminder(ChannelPlacement.baseKeyOf(c.key), p.startMs); return "The reminder is off." }
            "bell" -> {
                val found = calendar.liveTitle(p, c) ?: return context.inAppLanguage().getString(R.string.iptv_calendar_bell_not_found, p.title)
                return calendar.toggleLiveBell(found, p, c)
            }
            "find" -> { search(c, about(c, p)); return null }
            else -> refuse("Unknown action")
        }
    }

    /** Records [key]'s channel from now until [to]: what's on, when the guide knows it. */
    suspend fun recordNow(key: String, title: String, to: Long): String {
        val c = channel(key)
        val now = System.currentTimeMillis()
        val show = listed(c, now, now + 1).firstOrNull { it.isLive(now) }?.let { about(c, it) }
        return recordNow(c, show, title.trim().take(MAX_NAME).ifEmpty { show?.let { titleMarks(it.title).title } ?: c.name }, to)
    }

    /** As Record on the TV: the end that's picked and the extra minutes of its settings, with the connection that's playing it. */
    private suspend fun recordNow(c: LiveChannel, show: EpgProgram?, name: String, to: Long): String {
        val now = System.currentTimeMillis()
        if (to - now < 60_000L) refuse("It has to end after now.")
        if (to - maxOf(now, show?.stopMs ?: now) > MAX_MS) refuse("That's ${MAX_MS / 3_600_000} hours at most.")
        val base = ChannelPlacement.baseKeyOf(c.key)
        if (running(base) != null) refuse(R.string.iptv_guide_already_recording)
        val settings = prefs.currentSettings()
        val stop = to + settings.recordPostMinutes.coerceAtLeast(0) * 60_000L
        val said = Channel<String>(Channel.UNLIMITED)
        if (withContext(Dispatchers.Main) { hooks.recordFromWeb(c, show, name, stop) { said.trySend(it) } }) {
            // First that it's starting, then how that went: a drive that sleeps takes a while.
            val first = withTimeoutOrNull(SAID_MS) { said.receive() }
            val then = withTimeoutOrNull(START_MS) { said.receive() }
            if (then != null && running(base) == null) refuse(then)
            return then ?: first ?: context.inAppLanguage().getString(R.string.iptv_rec_starting_recording_now, name)
        }
        // No Live TV screen is open.
        val room = RecordingPriority.makeRoom(c)
        val rec = try {
            withContext(Dispatchers.IO) {
                recorder.start(c, c.url, name, show?.episode, show?.description, show?.startMs ?: 0L, show?.stopMs ?: 0L, stop, startDelayMs = room?.delayMs ?: 0L)
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            room?.giveBack()
            refuse(context.inAppLanguage().getString(R.string.iptv_rec_couldnt_start_recording, name, e.message ?: context.inAppLanguage().getString(R.string.iptv_rec_start_failure_storage)))
        }
        room?.recording(context, recorder, rec)
        if (!rec.isRecording) refuse(rec.problem ?: context.inAppLanguage().getString(R.string.iptv_guide_recording_could_not_start))
        return context.inAppLanguage().getString(R.string.iptv_guide_recording_until_time, name, formatClock(stop, settings.use24HourClock))
    }

    private fun length(from: Long, to: Long) {
        if (to - from < 60_000L) refuse("It has to end after it starts.")
        if (to - from > MAX_MS) refuse("That's ${MAX_MS / 3_600_000} hours at most.")
    }

    /** Only what the provider still has; [aired]: and nothing that's still to come. */
    private fun check(c: LiveChannel, from: Long, to: Long, now: Long, aired: Boolean) {
        length(from, to)
        val kept = c.catchup ?: refuse(R.string.iptv_times_cant_play)
        if (!CatchupUrlBuilder.isAvailable(kept, from, now)) refuse(if (from >= now) "That hasn't been on yet." else "The provider keeps ${kept.days.coerceAtLeast(1)} days of this channel. Pick a later start.")
        if (aired && to > now) refuse("That hasn't been on yet.")
    }

    private suspend fun replay(c: LiveChannel, p: EpgProgram, between: Boolean): String? {
        if (between && c.stalkerRef != null || !CatchupUrlBuilder.isAvailable(c, p, System.currentTimeMillis())) refuse(R.string.iptv_times_cant_play)
        if (WebScreen.inFront() && LiveTvFullscreen.active.value && withContext(Dispatchers.Main) { hooks.replayFromWeb(c, p, between) }) return null
        // Anywhere else in the app: Live TV opens on it, as for a replay from Sports.
        RecordingLaunch.clearReturn()
        SportsLaunch.clearReturn()
        SportsLaunch.catchup(SportsLaunch.Catchup(c.key, p, between))
        if (!liveTv.open(link("replay", "now"))) { SportsLaunch.takeCatchup(); refuse("Open the app on the TV first.") }
        return null
    }

    /**
     * Saves a past show. It goes on in the background with a connection to the provider free. When what the TV plays holds
     * the last one, the TV does as when it's asked there: stops that, shows how far the download is, and plays it.
     */
    private suspend fun save(c: LiveChannel, p: EpgProgram, times: PickedTimes?): String {
        if (!CatchupUrlBuilder.isAvailable(c, p.copy(startMs = times?.startMs ?: p.startMs), System.currentTimeMillis())) refuse(R.string.iptv_times_cant_save)
        val next = ProviderConnections.recordingToken("next")
        val denied = ProviderConnections.check(next, c.sourceId)
        val waits = System.currentTimeMillis() < (times?.stopMs ?: p.stopMs) + LiveTvRecordingScheduler.CATCHUP_DELAY_MS || recorder.catchupBusy(c.sourceId)
        if (denied == null || waits) return scheduler.add(c, p, times = times)
        val byTv = ProviderConnections.check(next, c.sourceId, without = ProviderConnections.PLAYER) == null && WebScreen.inFront() && LiveTvFullscreen.active.value &&
            withContext(Dispatchers.Main) { hooks.savePastFromWeb(c, p, times) }
        return if (byTv) "The TV stopped the channel to save it, and plays it when it's done." else refuse(ProviderConnections.message(context, denied))
    }

    /** "Find & stream in Nuvio": the title's page when it's clear which one it is, else the search with its name. */
    private suspend fun search(c: LiveChannel, p: EpgProgram) {
        val hit = if (LiveTvPosterResolver.isSports(c, p)) null else withTimeoutOrNull(FIND_MS) {
            runCatching { titles.titleFor(p.title, LiveTvPosterResolver.typeHint(p, c), LiveTvPosterResolver.Clues(year = p.year, people = p.people, description = p.description), urgent = true) }.getOrNull()
        }?.takeIf { it.meta.id.isNotBlank() }
        val link = if (hit == null) link("search", LiveTvPosterResolver.searchTitleFor(p, c)) else {
            val type = hit.meta.rawType.ifBlank { hit.type }
            val episode = if (type.equals("movie", ignoreCase = true)) null else guideSeasonEpisode(p.episode, p.title)
            link("title", hit.meta.id).buildUpon().appendQueryParameter("type", type).appendQueryParameter("addon", hit.addonBaseUrl)
                .apply { episode?.let { (s, e) -> appendQueryParameter("season", "$s").appendQueryParameter("episode", "$e") } }.build()
        }
        if (!liveTv.open(link)) refuse("Open the app on the TV first.")
    }

    private fun link(kind: String, arg: String): Uri = Uri.Builder().scheme("nuvio").authority("livetv").appendPath(kind).appendPath(arg).build()

    private companion object {
        const val DAY = 24 * 60 * 60_000L
        const val MAX_NAME = 200
        /** As on the TV's times screen. */
        const val MAX_MS = 8 * 60 * 60_000L
        const val BELL_MS = 2_500L
        const val FIND_MS = 6_000L
        const val SAID_MS = 1_000L
        const val START_MS = 15_000L
    }
}
