package com.nuvio.tv.livetv.record

import android.content.Context
import com.nuvio.tv.R
import io.mockk.every
import io.mockk.mockk
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Days in the Recorded, Scheduled and Series tabs always come with their date. */
class RecordingDayLabelTest {
    private val locale = Locale.getDefault()
    private val zone = TimeZone.getDefault()
    private val context = mockk<Context> {
        every { getString(R.string.iptv_manual_recording_today) } returns "Today"
        every { getString(R.string.iptv_manual_recording_tomorrow) } returns "Tomorrow"
        every { getString(R.string.calendar_yesterday) } returns "Yesterday"
    }

    @Before fun setUp() { Locale.setDefault(Locale.UK); TimeZone.setDefault(TimeZone.getTimeZone("Europe/London")) }
    @After fun restore() { Locale.setDefault(locale); TimeZone.setDefault(zone) }

    private fun at(year: Int, month: Int, day: Int, hour: Int = 20, minute: Int = 30): Long =
        Calendar.getInstance().apply { clear(); set(year, month - 1, day, hour, minute) }.timeInMillis

    private val now = at(2026, 12, 23, 23, 17)
    private fun label(ms: Long, nowMs: Long = now) = shortDayLabel(context, ms, nowMs)

    @Test fun `today, tomorrow and yesterday come with their date`() {
        assertEquals("Today 23 Dec", label(at(2026, 12, 23)))
        assertEquals("Tomorrow 24 Dec", label(at(2026, 12, 24)))
        assertEquals("Yesterday 22 Dec", label(at(2026, 12, 22)))
    }

    @Test fun `any other day is a weekday and date, also within the week`() {
        assertEquals("Mon 21 Dec", label(at(2026, 12, 21)))
        assertEquals("Sun 20 Dec", label(at(2026, 12, 20)))
        assertEquals("Fri 25 Dec", label(at(2026, 12, 25)))
        assertEquals("Sun 29 Nov", label(at(2026, 11, 29)))
    }

    @Test fun `the day changes at midnight`() {
        assertEquals("Today 23 Dec", label(at(2026, 12, 23, 0, 0)))
        assertEquals("Yesterday 22 Dec", label(at(2026, 12, 22, 23, 59)))
        assertEquals("Tomorrow 24 Dec", label(at(2026, 12, 24, 0, 0)))
    }

    @Test fun `it holds over New Year and a clock change`() {
        assertEquals("Tomorrow 1 Jan", label(at(2027, 1, 1), at(2026, 12, 31)))
        assertEquals("Yesterday 31 Dec", label(at(2026, 12, 31), at(2027, 1, 1)))
        assertEquals("Tomorrow 29 Mar", label(at(2026, 3, 29, 23), at(2026, 3, 28, 0, 30)))
        assertEquals("Yesterday 29 Mar", label(at(2026, 3, 29, 0, 15), at(2026, 3, 30, 0, 15)))
    }

    @Test fun `the Scheduled tab's headings`() {
        fun heading(day: Int) = dayHeading(context, at(2026, 12, day, 0, 0), now)
        assertEquals("Yesterday 22 Dec", heading(22))
        assertEquals("Today 23 Dec", heading(23))
        assertEquals("Tomorrow 24 Dec", heading(24))
        assertEquals("Friday 25 Dec", heading(25))
    }
}
