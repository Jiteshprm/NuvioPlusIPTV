package com.nuvio.tv.livetv.web

import com.nuvio.tv.livetv.inAppLanguage
import android.content.Context
import android.net.Uri
import com.nuvio.tv.R
import com.nuvio.tv.livetv.data.LiveTvChannelStore
import com.nuvio.tv.livetv.data.LiveTvPosterResolver
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.TitleMatchFixes
import com.nuvio.tv.livetv.model.ChannelPlacement
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.parental.ParentalControls
import com.nuvio.tv.livetv.player.LiveTvPlayerHooks
import com.nuvio.tv.livetv.record.LiveTvRecorder
import com.nuvio.tv.livetv.record.LiveTvRecording
import com.nuvio.tv.livetv.record.LiveTvRecordingScheduler
import com.nuvio.tv.livetv.record.RecordedShow
import com.nuvio.tv.livetv.record.RecordingChange
import com.nuvio.tv.livetv.record.RecordingResume
import com.nuvio.tv.livetv.record.RecordingStatus
import com.nuvio.tv.livetv.record.RepeatRule
import com.nuvio.tv.livetv.record.SeriesRule
import com.nuvio.tv.livetv.record.SingleRecording
import com.nuvio.tv.livetv.record.catchupNote
import com.nuvio.tv.livetv.record.durationLabel
import com.nuvio.tv.livetv.record.groupRecorded
import com.nuvio.tv.livetv.record.posterKey
import com.nuvio.tv.livetv.record.recordingAbout
import com.nuvio.tv.livetv.record.recordingProgress
import com.nuvio.tv.livetv.record.repeatTime
import com.nuvio.tv.livetv.record.shortDayLabel
import com.nuvio.tv.livetv.record.sizeLabel
import com.nuvio.tv.livetv.ui.LiveTvFullscreen
import com.nuvio.tv.livetv.ui.LiveTvSearchBridge
import com.nuvio.tv.livetv.ui.formatClock
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Recordings for the web page: what the Recordings page shows (recording now, recorded, scheduled, series), and what
 * can be done there. Everything goes through the same recorder and scheduler, so the TV and the page always agree.
 */
@Singleton
class WebRecordings @Inject constructor(
    @ApplicationContext private val context: Context,
    private val recorder: LiveTvRecorder,
    private val scheduler: LiveTvRecordingScheduler,
    private val prefs: LiveTvPreferences,
    private val channelStore: LiveTvChannelStore,
    private val posterResolver: LiveTvPosterResolver,
    private val matchFixes: TitleMatchFixes,
    private val hooks: LiveTvPlayerHooks,
    private val liveTv: WebLiveTv,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** [opened]: the tab was just opened, so what other TVs recorded is looked up too, as when the page opens on the TV. */
    suspend fun list(opened: Boolean): JSONObject {
        if (opened) { recorder.refreshLibrary(); scheduler.fireOverdue() }
        val settings = prefs.currentSettings()
        val playlists = prefs.playlists.first().associate { it.id to it.name }.takeIf { it.size > 1 }.orEmpty()
        val now = System.currentTimeMillis()
        val (running, done) = recorder.openRecordings.value.partition { it.isRecording }
        val posters = done.mapNotNull { r -> posterOf(r)?.let { r.id to it } }.toMap()
        val schedules = scheduler.schedules.value
        val series = scheduler.series.value
        val repeats = scheduler.repeats.value
        val keywords = series.filter { it.matchKeyword }.mapTo(HashSet()) { it.id }
        val free = withContext(Dispatchers.IO) { runCatching { recorder.freeBytes() }.getOrDefault(Long.MAX_VALUE) }
        return JSONObject()
            .put("free", if (free == Long.MAX_VALUE) null else context.inAppLanguage().getString(R.string.iptv_place_free, sizeLabel(free)))
            .put("recorded", done.size)
            .put("now", JSONArray().apply { running.forEach { put(json(it, now)) } })
            .put("shows", JSONArray().apply {
                groupRecorded(done, posters).forEach { e ->
                    val (title, episodes) = when (e) {
                        is RecordedShow -> e.title to e.listed(settings.recordingsDescending)
                        is SingleRecording -> e.rec.title to listOf(e.rec)
                    }
                    put(JSONObject().put("key", e.key).put("title", title).put("series", e is RecordedShow)
                        .put("poster", episodes.firstNotNullOfOrNull { posters[it.id] })
                        .put("size", episodes.sumOf { it.sizeBytes }.takeIf { it > 0 }?.let(::sizeLabel))
                        .put("episodes", JSONArray().apply { episodes.forEach { put(json(it, now)) } }))
                }
            })
            .put("scheduled", JSONArray().apply {
                schedules.forEach { s ->
                    val repeat = repeats.firstOrNull { it.id == s.seriesId }
                    val change = RecordingChange.of(s)
                    put(JSONObject().put("id", s.id).put("title", s.title).put("episode", s.episode?.takeIf { it.isNotBlank() })
                        .put("channel", s.channel.name).put("playlist", playlists[s.channel.sourceId]).put("logo", web(s.channel.logo))
                        .put("poster", posterOf(s.title, s.channel.name, !s.episode.isNullOrBlank(), null))
                        .put("start", s.startMs).put("stop", s.stopMs)
                        // Over already, and waiting for catch-up: there's nothing left to change.
                        .put("changes", s.stopMs > now).put("canRepeat", change.canRepeat)
                        .put("repeat", repeat?.let { rule ->
                            val all = RecordingChange.of(rule, s)
                            JSONObject().put("days", JSONArray(rule.days.sorted())).put("label", RepeatRule.daysLabel(context.inAppLanguage(), rule.days))
                                .put("title", all.title).put("start", all.startMs).put("stop", all.stopMs)
                        })
                        .put("note", when {
                            s.useCatchup -> catchupNote(context, scheduler, s)
                            s.seriesId in keywords && s.nextTryMs > 0L -> context.inAppLanguage().getString(R.string.iptv_keyword_recording_waiting)
                            else -> null
                        })
                        .put("badge", when {
                            s.seriesId in keywords -> context.inAppLanguage().getString(R.string.iptv_keyword_recording_badge)
                            s.seriesId != null -> context.inAppLanguage().getString(R.string.iptv_rec_tab_series)
                            else -> null
                        }))
                }
            })
            .put("rules", JSONArray().apply {
                fun next(id: String) = schedules.filter { it.seriesId == id && it.startMs > now }.minOfOrNull { it.startMs }
                series.forEach { put(json(it, settings).put("playlist", playlists[it.channel.sourceId]).put("next", next(it.id))) }
                repeats.forEach { r ->
                    put(JSONObject().put("id", r.id).put("kind", "repeat").put("title", r.title).put("channel", r.channel.name)
                        .put("playlist", playlists[r.channel.sourceId]).put("logo", web(r.channel.logo))
                        .put("poster", posterOf(r.title, r.channel.name, false, null)).put("next", next(r.id))
                        .put("line", RepeatRule.daysLabel(context.inAppLanguage(), r.days) + " " + repeatTime(r.minuteOfDay, settings.use24HourClock)))
                }
            })
    }

    private fun json(r: SeriesRule, settings: LiveTvSettings) = JSONObject().put("id", r.id).put("kind", if (r.matchKeyword) "keyword" else "series")
        .put("title", r.title).put("channel", r.channel.name).put("logo", web(r.channel.logo))
        .put("poster", if (r.matchKeyword) null else posterOf(r.title, r.channel.name, true, null))
        .put("newOnly", r.newOnly).put("keep", r.keepLast).put("pre", r.preMin).put("post", r.postMin)
        .put("defaultPre", settings.recordPreMinutes).put("defaultPost", settings.recordPostMinutes)
        .put("line", context.inAppLanguage().getString(when {
            r.matchKeyword -> R.string.iptv_keyword_recording_rule
            r.newOnly -> R.string.iptv_rec_new_episodes
            else -> R.string.iptv_rec_all_episodes
        }) + " · " + if (r.keepLast > 0) context.inAppLanguage().getString(R.string.iptv_rec_keep_last, r.keepLast) else context.inAppLanguage().getString(R.string.iptv_rec_keep_all))

    private fun json(r: LiveTvRecording, now: Long): JSONObject {
        val aired = r.programStartMs.takeIf { it > 0 } ?: r.startedAtMs
        val failed = r.status == RecordingStatus.FAILED
        val at = if (r.isRecording) null else RecordingResume.load(context, RecordingResume.contentIdFor(r.id))?.first
        return JSONObject().put("id", r.id).put("title", r.title).put("episode", r.episode?.takeIf { it.isNotBlank() })
            .put("description", recordingAbout(r, emptyMap())).put("channel", r.channelName).put("logo", web(r.channelLogo)).put("poster", posterOf(r))
            .put("start", aired).put("stop", r.shownStopMs).put("day", shortDayLabel(context, aired, now))
            .put("began", r.startedAtMs).put("ended", r.endedAtMs).put("ends", if (r.isRecording) r.stopAtMs else null)
            .put("seconds", r.durationSec).put("length", if (r.durationSec > 0) durationLabel(context.inAppLanguage(), r.durationSec) else null)
            .put("size", if (r.sizeBytes > 0) sizeLabel(r.sizeBytes) else null)
            .put("missing", r.missingNote(context)).put("recording", r.isRecording).put("failed", failed)
            .put("problem", r.note(context.inAppLanguage()) ?: if (failed) context.inAppLanguage().getString(R.string.iptv_rec_couldnt_record) else null)
            .put("untilStopped", r.isRecording && r.recordsUntilStopped).put("progress", if (r.isRecording) recordingProgress(r, now).toDouble() else null)
            .put("watched", !r.isRecording && RecordingResume.isWatched(context, r.id)).put("resume", at)
            .put("keep", r.keepForever).put("otherTv", r.fromOtherTv).put("catchup", r.fromCatchup)
    }

    private fun web(address: String?) = address?.takeIf { it.startsWith("http") }

    // ---------------------------------------------------------------- posters, looked up as the Recordings page does

    private val found = ConcurrentHashMap<String, String>()
    private val asked = ConcurrentHashMap.newKeySet<String>()
    private val oneByOne = Mutex()

    private fun posterOf(r: LiveTvRecording) = posterOf(r.title, r.channelName, !r.episode.isNullOrBlank(), r.description)

    /** The poster if it's known; else it's looked up, for the next time. */
    private fun posterOf(title: String, channel: String?, series: Boolean, description: String?): String? {
        // Game titles found random films: those show the channel's logo.
        if (title.isBlank() || LiveTvPosterResolver.isSportsRecording(channel, title)) return null
        matchFixes.fixes.value[TitleMatchFixes.recordingKey(title)]?.meta?.let { m -> web(m.rawPosterUrl ?: m.poster)?.let { return it } }
        val key = "${posterKey(title)}|$series|${TitleMatchFixes.countryOf(channel)}"
        found[key]?.let { return it }
        if (asked.add(key)) scope.launch {
            oneByOne.withLock {
                val hint = if (series) LiveTvPosterResolver.TypeHint(LiveTvPosterResolver.Kind.SERIES, strong = true) else null
                val byCountry = TitleMatchFixes.countryOf(channel)?.let { country ->
                    runCatching { matchFixes.byCountry(LiveTvSearchBridge.cleanTitle(title).ifBlank { title.trim() }, country)?.let { matchFixes.toHit(it) } }.getOrNull()
                }?.meta?.let { it.rawPosterUrl ?: it.poster }
                val poster = byCountry ?: runCatching { posterResolver.posterFor(title, hint, LiveTvPosterResolver.Clues(description = description), urgent = false) }.getOrNull()
                web(poster)?.let { found[key] = it }
            }
        }
        return null
    }

    // ---------------------------------------------------------------- what can be done

    private fun refuse(why: String): Nothing = throw WebRemote.Refused(why)
    private fun refuse(why: Int, vararg args: Any): Nothing = refuse(context.inAppLanguage().getString(why, *args))

    /** Does [what] with the recording [id]; says something back when there's something to say. */
    suspend fun recording(id: String, what: String, title: String, stop: Long = 0L): String? {
        val r = recorder.openRecordings.value.firstOrNull { it.id == id } ?: refuse("That recording isn't there any more.")
        when (what) {
            "play", "start" -> play(r, fromStart = what == "start")
            "live" -> if (r.fromCatchup || !liveTv.zap(r.channelKey)) refuse(R.string.iptv_sports_channel_gone)
            "stop" -> if (r.fromOtherTv) refuse(R.string.iptv_rec_other_tv_stop_there) else recorder.stop(id)
            "end" -> {
                if (!r.isRecording || r.fromOtherTv || r.fromCatchup) refuse(R.string.iptv_recording_stop_time_ended)
                val left = stop - System.currentTimeMillis()
                if (left < 60_000L) refuse("It has to end after now.")
                if (left > LiveTvRecording.UNTIL_STOPPED_MAX_MS) refuse("That's ${LiveTvRecording.UNTIL_STOPPED_MAX_MS / 3_600_000} hours from now at most.")
                if (!withContext(Dispatchers.IO) { recorder.extend(id, stop) }) refuse(R.string.iptv_recording_stop_time_ended)
                return context.inAppLanguage().getString(R.string.iptv_guide_recording_until_time, r.title, formatClock(stop, prefs.currentSettings().use24HourClock))
            }
            "delete" -> if (r.fromOtherTv && r.isRecording) refuse(R.string.iptv_rec_other_tv_delete_when_done) else recorder.delete(id)
            "keep", "unkeep" -> if (r.fromOtherTv || r.isRecording) refuse("This one can't be changed.") else recorder.setKeepForever(id, what == "keep")
            "watched" -> RecordingResume.markWatched(context, id)
            "unwatched" -> RecordingResume.clear(context, id)
            "rename" -> {
                if (r.isRecording) refuse("It can be renamed once it's done.")
                recorder.rename(r, named(title))?.let { refuse(it) }
            }
            else -> refuse("Unknown action")
        }
        return null
    }

    private suspend fun play(r: LiveTvRecording, fromStart: Boolean) {
        if (r.status == RecordingStatus.FAILED) refuse(R.string.iptv_guide_recording_cant_play)
        // Nothing saved yet: it's still connecting.
        if (r.durationSec <= 0) r.problem?.let { refuse(R.string.iptv_rec_nothing_yet_problem, r.title, it) } ?: refuse(R.string.iptv_rec_nothing_yet_wait, r.title)
        val here = WebScreen.inFront() && LiveTvFullscreen.active.value
        if (here && withContext(Dispatchers.Main) { hooks.playRecordingFromWeb(r.id, fromStart, posterOf(r)) }) return
        val link = Uri.Builder().scheme("nuvio").authority("livetv").appendPath("recording").appendPath(r.id).apply { if (fromStart) appendQueryParameter("start", "1") }.build()
        if (!liveTv.open(link)) refuse("Open the app on the TV first.")
    }

    /** Cancels the scheduled recording [id], or changes it; [all]: every one still to come of a repeating one. */
    fun schedule(id: String, what: String, title: String, start: Long, stop: Long, days: Set<Int>, all: Boolean): String? {
        val s = scheduler.schedules.value.firstOrNull { it.id == id } ?: refuse(R.string.iptv_change_recording_started)
        if (what == "cancel") { scheduler.cancel(id); return null }
        if (what != "change") refuse("Unknown action")
        check(start, stop, days, atLeast = s.stopMs - s.startMs)
        val rule = if (all) scheduler.repeats.value.firstOrNull { it.id == s.seriesId } ?: refuse(R.string.iptv_change_recording_started) else null
        return if (rule != null) scheduler.changeRepeat(rule.id, named(title), start, stop, days)
            else scheduler.change(id, named(title), start, stop, if (RecordingChange.of(s).canRepeat) days else emptySet())
    }

    /** Changes the series, keyword or repeating rule [id]. */
    fun rule(id: String, what: String, value: Int): String? {
        if (scheduler.repeats.value.any { it.id == id }) {
            if (what == "stop") scheduler.removeRepeat(id) else refuse("Unknown action")
            return null
        }
        val r = scheduler.series.value.firstOrNull { it.id == id } ?: refuse("That rule isn't there any more.")
        when (what) {
            "stop" -> scheduler.removeSeries(id)
            "new", "all" -> if (r.matchKeyword) refuse("Unknown action") else scheduler.setNewOnly(id, what == "new")
            "keep" -> if (value !in KEEP) refuse("Unknown action") else scheduler.setKeep(id, value)
            "pre" -> if (value !in PRE) refuse("Unknown action") else scheduler.setPadding(id, value, r.postMin)
            "post" -> if (value !in POST) refuse("Unknown action") else scheduler.setPadding(id, r.preMin, value)
            else -> refuse("Unknown action")
        }
        return null
    }

    /** New Recording: [channelKey] between two times, once or on [days] of the week. */
    suspend fun add(channelKey: String, title: String, start: Long, stop: Long, days: Set<Int>): String {
        val channel = channelStore.displayedChannel(channelKey) ?: channelStore.displayedChannel(ChannelPlacement.baseKeyOf(channelKey)) ?: refuse(R.string.iptv_sports_channel_gone)
        if (ParentalControls.isLocked(channel.groupId, channel.group, prefs.currentSettings(), prefs.userState.first().lockedGroups)) refuse("This channel is locked. Open it on the TV with the PIN.")
        check(start, stop, days)
        return scheduler.addManual(channel, title.trim().ifEmpty { channel.name }.take(MAX_NAME), start, stop, days)
    }

    private fun named(title: String) = title.trim().take(MAX_NAME).ifEmpty { refuse("Give it a name.") }

    /** [atLeast]: as long as it already is, it can stay. */
    private fun check(start: Long, stop: Long, days: Set<Int>, atLeast: Long = 0L) {
        if (days.any { it !in 1..7 }) refuse("Unknown day")
        if (stop - start < 60_000L) refuse("It has to end after it starts.")
        if (stop - start > maxOf(RecordingChange.MAX_LENGTH_MIN * 60_000L, atLeast)) refuse("A recording can be ${RecordingChange.MAX_LENGTH_MIN / 60} hours long at most.")
        if (stop <= System.currentTimeMillis()) refuse("That's in the past.")
    }

    private companion object {
        const val MAX_NAME = 200
        val KEEP = setOf(0, 1, 3, 5, 10)
        val PRE = setOf(-1, 0, 1, 2, 5, 10, 15, 30)
        val POST = setOf(-1, 0, 2, 5, 10, 15, 20, 30, 45, 60)
    }
}
