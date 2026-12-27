package com.nuvio.tv.livetv.record

import com.nuvio.tv.livetv.model.EpgProgram
import com.nuvio.tv.livetv.model.LiveChannel
import java.util.Calendar

/** A start and an end picked by hand, and the name to save it under. */
data class PickedTimes(val title: String, val startMs: Long, val stopMs: Long) {
    /** The start the guide knows the recording by: the show's own while it still overlaps it (see [changedTo]). */
    fun listedStartMs(show: EpgProgram): Long = if (overlaps(show)) show.startMs else startMs

    fun overlaps(show: EpgProgram): Boolean = startMs < show.stopMs && stopMs > show.startMs
}

/** What the times screen is asked for, and by which show. Guides are often a few minutes off, so nothing starts before it. */
data class TimesRequest(
    val channel: LiveChannel,
    val program: EpgProgram?,
    val kind: Kind,
    val startMs: Long,
    val stopMs: Long,
    /** Asked for in that channel's own list of shows: there's no need to say which channel it is. */
    val channelKnown: Boolean = false,
    /** Called when playing it (or a download that took the player over) has begun: menus over the video close. */
    val onStarted: () -> Unit = {},
) {
    enum class Kind {
        /** A show still to come: Schedule a Recording, on that show's name and times. */
        SCHEDULE,
        /** A show the provider keeps: saved from catch-up. */
        SAVE,
        /** From now on, as it airs: only the end can be picked. */
        NOW,
        PLAY_BETWEEN,
        RECORD_BETWEEN,
    }
}

/**
 * The start and end on the times screen. They move in five-minute steps, stay between [earliestMs] (what the
 * provider still keeps) and [latestMs], and never cross each other.
 */
internal data class TimeRange(val startMs: Long, val stopMs: Long, val earliestMs: Long, val latestMs: Long) {

    fun stepStart(by: Int): TimeRange =
        copy(startMs = step(startMs, by).coerceIn(maxOf(earliestMs, stopMs - MAX_MS), maxOf(earliestMs, stopMs - MIN_MS)))

    fun stepStop(by: Int): TimeRange =
        copy(stopMs = step(stopMs, by).coerceIn(minOf(latestMs, startMs + MIN_MS), minOf(latestMs, startMs + MAX_MS)))

    /** The same clock times [by] days on; unchanged when that isn't in range. */
    fun stepDay(by: Int): TimeRange {
        fun moved(ms: Long) = Calendar.getInstance().apply { timeInMillis = ms; add(Calendar.DAY_OF_YEAR, by) }.timeInMillis
        val start = moved(startMs)
        val stop = moved(stopMs)
        return if (start < earliestMs || stop > latestMs || stop <= start) this else copy(startMs = start, stopMs = stop)
    }

    companion object {
        const val MIN_MS = 5 * 60_000L
        const val MAX_MS = 8 * 60 * 60_000L

        private fun step(ms: Long, by: Int): Long =
            if (by > 0) (Math.floorDiv(ms, MIN_MS) + by) * MIN_MS else (Math.floorDiv(ms + MIN_MS - 1, MIN_MS) + by) * MIN_MS

        /** What can be picked for [r]: only what has aired, except the end of a show that may still be running. */
        fun of(r: TimesRequest, nowMs: Long): TimeRange {
            val kept = nowMs - (r.channel.catchup?.days ?: 1).coerceAtLeast(1) * 24 * 60 * 60_000L
            val earliest = if (r.kind == TimesRequest.Kind.NOW) r.startMs else kept + 60_000L
            val latest = when (r.kind) {
                TimesRequest.Kind.PLAY_BETWEEN, TimesRequest.Kind.RECORD_BETWEEN -> nowMs
                TimesRequest.Kind.NOW, TimesRequest.Kind.SAVE, TimesRequest.Kind.SCHEDULE -> maxOf(r.stopMs, nowMs) + MAX_MS
            }
            val stop = r.stopMs.coerceIn(minOf(earliest + MIN_MS, latest), latest)
            return TimeRange(r.startMs.coerceIn(earliest, maxOf(earliest, stop - MIN_MS)), stop, earliest, latest)
        }
    }
}
