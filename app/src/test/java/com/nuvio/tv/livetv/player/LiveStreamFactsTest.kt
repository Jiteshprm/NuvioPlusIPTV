package com.nuvio.tv.livetv.player

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What Stream info says about a stream. The headers are from ffmpeg's encoders, one interlaced and one not of each. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LiveStreamFactsTest {
    private fun video(mime: String, hex: String) = Format.Builder().setSampleMimeType(mime)
        .setInitializationData(listOf(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())).build()

    @Test fun `the end of the link, never the login`() {
        for ((url, id) in listOf(
            "http://tv.test:8080/live/user/pass/234.ts" to "234.ts", "http://tv.test/user/pass/234" to "234", "https://tv.test/user/pass/234.m3u8?token=abc" to "234.m3u8",
            "http://tv.test/timeshift/u/p/60/2026-12-29:20-00/234.ts" to "234.ts", "http://tv.test/u/p/234.ts|User-Agent=VLC/3.0" to "234.ts",
            "http://tv.test/play/live.php?mac=00:1A&stream=234&extension=ts&play_token=x" to "234.ts", "ffrt http://tv.test/ch/77.ts" to "77.ts",
            "http://tv.test/news/index.m3u8" to "index.m3u8", "http://tv.test/stream" to null, "http://tv.test" to null, "http://tv.test/" to null, "file:///sdcard/rec/1.ts" to null, "http://127.0.0.1:900/5.ts" to null, "" to null, null to null,
        )) assertEquals(url, id, LiveStreamFacts.id(url))
        assertNull("A long one is no name", LiveStreamFacts.id("http://tv.test/" + "a1".repeat(60)))
    }

    @Test fun `interlaced or not, as the video itself says`() {
        assertEquals(true, LiveStreamFacts.interlaced(video(MimeTypes.VIDEO_H264, "0000000167640028acd94078044fde0220000003004000000643e2c5b2c0")))
        assertEquals(false, LiveStreamFacts.interlaced(video(MimeTypes.VIDEO_H264, "0000000167640028acd940780227e5c044000003000400000300c83c60c658")))
        assertEquals(true, LiveStreamFacts.interlaced(video(MimeTypes.VIDEO_H265, "0000000140010c01ffff01600000030040000003000003007895980900000001420101016000000300400000030000030078a003c08010e596566924caf0168680000003008000000c84000000014401c172b46240")))
        assertEquals(false, LiveStreamFacts.interlaced(video(MimeTypes.VIDEO_H265, "0000000140010c01ffff01600000030090000003000003007895980900000001420101016000000300900000030000030078a003c08010e596566924caf0168080000003008000000c84000000014401c172b46240")))
        assertEquals(true, LiveStreamFacts.interlaced(video(MimeTypes.VIDEO_MPEG2, "000001b378043833ffffe018000001b514420001")))
        assertEquals(false, LiveStreamFacts.interlaced(video(MimeTypes.VIDEO_MPEG2, "000001b378043833ffffe018000001b5144a0001")))
    }

    @Test fun `nothing is made up`() {
        assertNull(LiveStreamFacts.interlaced(null)); assertNull(LiveStreamFacts.interlaced(video(MimeTypes.VIDEO_H264, "00000001")))
        assertNull(LiveStreamFacts.interlaced(video(MimeTypes.VIDEO_H265, "0000000142"))); assertNull(LiveStreamFacts.interlaced(video(MimeTypes.VIDEO_VP9, "0000000167640028acd94078044fde0220000003004000000643e2c5b2c0")))
    }
}
