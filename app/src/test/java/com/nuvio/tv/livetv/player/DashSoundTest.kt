package com.nuvio.tv.livetv.player

import org.junit.Assert.*
import org.junit.Test

/** The list of pieces of a radio channel that comes as DASH. */
class DashSoundTest {
    private val url = "http://station/live/radio.mpd"
    private fun mpd(inside: String, head: String = """type="dynamic" availabilityStartTime="1969-12-31T23:59:44Z"""") =
        """<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" $head><BaseURL>http://cdn/dash/</BaseURL><Period id="1" start="PT0S">$inside</Period></MPD>"""
    private val sounds = """<Representation id="audio=48000" bandwidth="48000"/><Representation id="audio=96000" bandwidth="96000"/>"""

    @Test fun `numbered pieces up to what's out by now, of the best sound`() {
        val m = DashSound.parse(mpd("""<AdaptationSet contentType="audio"><SegmentTemplate timescale="48000" duration="307200" startNumber="1" initialization="r-${'$'}RepresentationID${'$'}.dash" media="r-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s"/>$sounds</AdaptationSet>"""), url, 1_000_000_000L * 1000)
        assertEquals("http://cdn/dash/r-audio=96000.dash", m.mapUri); assertEquals(6.4, m.pieces[0].dur, 0.0); assertEquals(7, m.target); assertFalse(m.ended); assertEquals(12, m.pieces.size)
        // (1000000000 + 16) / 6.4 = 156250002.5 pieces: the last whole one but one.
        assertEquals("http://cdn/dash/r-audio=96000-156250001.m4s", m.pieces.last().uri); assertEquals(156_250_001L, m.pieces.last().seq)
    }

    @Test fun `pieces listed by their times`() {
        val m = DashSound.parse(mpd("""<AdaptationSet mimeType="audio/mp4"><SegmentTemplate timescale="1000" initialization="i.mp4" media="${'$'}Bandwidth${'$'}/${'$'}Time${'$'}.m4s"><SegmentTimeline><S t="5000" d="2000" r="2"/><S d="3000"/></SegmentTimeline></SegmentTemplate>$sounds</AdaptationSet>"""), url, 0)
        assertEquals(listOf("http://cdn/dash/96000/5000.m4s", "http://cdn/dash/96000/7000.m4s", "http://cdn/dash/96000/9000.m4s", "http://cdn/dash/96000/11000.m4s"), m.pieces.map { it.uri })
        assertEquals(listOf(2.0, 2.0, 2.0, 3.0), m.pieces.map { it.dur }); assertEquals(3, m.target)
    }

    @Test fun `a picture, a lock or a list of another kind isn't recorded`() {
        val template = """<SegmentTemplate duration="2" initialization="i" media="${'$'}Number${'$'}"/>"""
        for (inside in listOf("""<AdaptationSet contentType="video">$template$sounds</AdaptationSet>""", """<AdaptationSet>$template<Representation id="v" mimeType="video/mp4"/></AdaptationSet>""",
            """<AdaptationSet contentType="audio"><ContentProtection/>$template$sounds</AdaptationSet>""", """<AdaptationSet contentType="audio">$sounds</AdaptationSet>""", ""))
            assertTrue(inside, runCatching { DashSound.parse(mpd(inside), url, 1_000_000) }.exceptionOrNull() is DashSound.NotRecordable)
        assertTrue(runCatching { DashSound.parse("<MPD", url, 0) }.exceptionOrNull() is DashSound.NotRecordable)
    }

    @Test fun `known by its link and by its text`() {
        assertTrue(DashSound.isDashLink("http://a/b.MPD?x=1")); assertFalse(DashSound.isDashLink("http://a/b.m3u8?c=x.mpd")); assertTrue(DashSound.isDash(mpd(""))); assertFalse(DashSound.isDash("#EXTM3U"))
    }
}
