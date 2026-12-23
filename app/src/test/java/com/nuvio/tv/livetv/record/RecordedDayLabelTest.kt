package com.nuvio.tv.livetv.record

import java.util.Calendar
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** The Recordings list always gives a recording's date, never "Today", "Yesterday" or only the weekday. */
class RecordedDayLabelTest {
    private val locale = Locale.getDefault()

    @Before fun english() = Locale.setDefault(Locale.UK)
    @After fun restore() = Locale.setDefault(locale)

    private fun at(year: Int, month: Int, day: Int): Long = Calendar.getInstance().apply {
        clear(); set(year, month, day, 20, 30)
    }.timeInMillis

    private fun daysAgo(days: Int): Calendar = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -days) }

    @Test fun `weekday, day and month`() = assertEquals("Sun 29 Nov", recordedDayLabel(at(2026, Calendar.NOVEMBER, 29)))

    @Test fun `today, yesterday and the last week are dates too`() {
        val days = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
        for (n in 0..7) {
            val c = daysAgo(n)
            val label = recordedDayLabel(c.timeInMillis).split(" ")
            assertEquals("$n days ago", 3, label.size)
            assertEquals(days[c.get(Calendar.DAY_OF_WEEK) - 1], label[0])
            assertEquals(c.get(Calendar.DAY_OF_MONTH).toString(), label[1])
        }
    }

    @Test fun `an episode with no number goes by its date`() {
        val ms = daysAgo(1).timeInMillis
        val rec = LiveTvRecording(
            id = "a", channelKey = "c", channelName = "Channel", channelLogo = null, title = "News",
            startedAtMs = ms, stopAtMs = ms + 1, status = RecordingStatus.DONE, dir = "/a"
        )
        assertEquals(recordedDayLabel(ms), episodeLabel(rec))
    }
}
