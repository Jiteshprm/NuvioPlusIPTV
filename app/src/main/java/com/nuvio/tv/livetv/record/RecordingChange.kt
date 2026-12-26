package com.nuvio.tv.livetv.record

import java.util.Calendar

/**
 * What Schedule a Recording starts from when it changes a recording that's already set, instead of the
 * next quarter hour. [days]: the days it repeats on (Calendar.SUNDAY..SATURDAY), empty for just once.
 * [canRepeat]: whether Repeat is offered (not for one airing of a series or of a repeating recording).
 */
internal data class RecordingChange(
    val title: String,
    val startMs: Long,
    val stopMs: Long,
    val days: Set<Int> = emptySet(),
    val canRepeat: Boolean = true,
    /** Not set yet: a show from the guide, to look over before it is. */
    val isNew: Boolean = false,
) {
    private val start: Calendar get() = Calendar.getInstance().apply { timeInMillis = startMs }

    val minuteOfDay: Int get() = start.let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
    val lengthMin: Int get() = ((stopMs - startMs) / 60_000L).toInt().coerceAtLeast(1)

    /** Days from today to its day (-1: it began yesterday). */
    fun dayOffset(nowMs: Long): Int {
        fun noon(ms: Long) = Calendar.getInstance().apply {
            timeInMillis = ms
            set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        return Math.round((noon(startMs) - noon(nowMs)) / 86_400_000.0).toInt()
    }

    /** Its place in the Repeat choices: once, every day, weekdays, weekends, or picked days. */
    val repeatChoice: Int
        get() = when (RepeatRule.daysKind(days).takeIf { days.isNotEmpty() }) {
            null -> 0
            RepeatRule.DaysKind.EVERY_DAY -> 1
            RepeatRule.DaysKind.WEEKDAYS -> 2
            RepeatRule.DaysKind.WEEKENDS -> 3
            RepeatRule.DaysKind.LIST -> 4
        }

    /** The times picked, to the second as they were when they weren't changed (guides use odd seconds). */
    fun times(pickedStartMs: Long, pickedLengthMin: Int): Pair<Long, Long> {
        val from = if (pickedStartMs == startMs - Math.floorMod(startMs, 60_000L)) startMs else pickedStartMs
        val length = if (pickedLengthMin == lengthMin) stopMs - startMs else pickedLengthMin * 60_000L
        return from to from + length
    }

    companion object {
        /** Shows start and end at any minute, so a set recording moves in small steps. */
        const val STEP_MIN = 5
        const val MIN_LENGTH_MIN = 5
        const val MAX_LENGTH_MIN = 8 * 60

        /** The next multiple of [step] up or down from [value] (from 63, up is 65 and down is 60). */
        fun step(value: Int, by: Int, step: Int = STEP_MIN): Int = when {
            by > 0 -> (Math.floorDiv(value, step) + by) * step
            else -> (Math.floorDiv(value + step - 1, step) + by) * step
        }

        fun of(s: RecordingSchedule) = RecordingChange(s.title, s.startMs, s.stopMs, canRepeat = s.seriesId == null)

        /** All of a repeating recording, starting from the airing [s] of it. */
        fun of(rule: RepeatRule, s: RecordingSchedule) = RecordingChange(rule.title, s.listedStartMs, s.listedStartMs + rule.lengthMin * 60_000L, rule.days)
    }
}

/**
 * This recording with a new name and times. While it still overlaps the show it was set for, it stays that
 * show's recording: the guide marks it, and its series doesn't set the airing again. Moved somewhere else
 * altogether, it's a recording of its own, without that show's episode and description.
 */
internal fun RecordingSchedule.changedTo(title: String, startMs: Long, stopMs: Long): RecordingSchedule {
    val listedStop = listingStopMs ?: this.stopMs
    val moved = startMs != this.startMs || stopMs != this.stopMs
    val back = startMs == listedStartMs && stopMs == listedStop
    val fresh = copy(
        title = title.trim().ifEmpty { this.title }, startMs = startMs, stopMs = stopMs,
        attempts = 0, nextTryMs = 0L, tried = emptyList(),
        // A portal's archive only has whole shows, so other times are recorded live.
        useCatchup = useCatchup && (channel.stalkerRef == null || !moved || back),
    )
    return when {
        back -> fresh.copy(listingStartMs = null, listingStopMs = null)
        startMs < listedStop && stopMs > listedStartMs -> fresh.copy(listingStartMs = listedStartMs, listingStopMs = listedStop)
        else -> fresh.copy(
            listingStartMs = null, listingStopMs = null, guideStartMs = null, seriesId = null, episode = null, description = null,
            isNew = null, providerProgramId = null, providerSourceIdentity = null,
        )
    }
}
