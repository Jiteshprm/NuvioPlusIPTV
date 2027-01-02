package com.nuvio.tv.livetv.web

import android.app.Application
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The web view's server, asked over the network as a browser does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebViewServerTest {
    private val live = mockk<WebLiveTv>()
    private val recordings = mockk<WebRecordings>()
    private val sports = mockk<WebSports>()
    private val onDemand = mockk<WebOnDemand>()
    private val guide = mockk<WebGuide>()
    private val port = ServerSocket(0).use { it.localPort }
    private val server = WebViewServer(mockk(), "127.0.0.1", port, live, recordings, sports, onDemand, guide)

    @Before fun open() {
        coEvery { onDemand.playing() } returns null
        coEvery { live.state() } returns JSONObject().put("app", "TV")
        coEvery { live.channels(any(), any(), any(), any(), any()) } answers { JSONObject().put("asked", args.dropLast(2).joinToString("|")) }
        coEvery { live.zap("a|b c") } returns true
        coEvery { live.zap("gone") } returns false
        coEvery { live.zap("locked") } throws WebRemote.Refused("Locked")
        server.start(5_000, true)
    }

    @After fun close() = server.stop()

    private fun ask(path: String, method: String = "GET", fromPage: Boolean = true): Pair<Int, JSONObject> =
        (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).run {
            requestMethod = method
            if (fromPage) setRequestProperty("X-Nuvio-Web", "1")
            responseCode to JSONObject(String((if (responseCode < 400) inputStream else errorStream).readBytes()))
        }

    @Test fun `answers the page, and nobody without its header`() {
        assertEquals("TV", ask("/api/state").second.getString("app"))
        for (path in listOf("/api/state", "/api/key?key=ok")) assertEquals(403, ask(path, fromPage = false).first)
        assertEquals(404, ask("/api/other").first)
        assertEquals(404, ask("/../databases/x").first)
    }

    @Test fun `a game's channel, and a film, go on the TV only when asked with a post`() {
        coEvery { sports.watch("a", "g1") } returns true
        coEvery { onDemand.watch("movie:p:1", null, null) } returns Unit
        assertEquals(200, ask("/api/zap?channel=a&game=g1", "POST").first); assertEquals(200, ask("/api/watch?id=movie:p:1", "POST").first)
        assertEquals(405, ask("/api/watch?id=movie:p:1").first)
        coEvery { onDemand.link("series:p:1", 2, 5, 0, false) } returns JSONObject().put("url", "http://line/a b"); assertEquals(405, ask("/api/link?id=series:p:1&season=2&episode=5").first)
        assertEquals("http://line/a b", ask("/api/link?id=series:p:1&season=2&episode=5", "POST").second.getString("url"))
        coEvery { onDemand.link("movie:p:2", null, null, 1, false) } throws WebOnDemand.NoConnection("Mega", 1, 1, listOf("Watching A"))
        ask("/api/link?id=movie:p:2&before=1", "POST").let { (code, a) -> assertEquals(409, code); assertEquals("Mega", a.getJSONObject("full").getString("provider")); assertTrue(a.getString("error").contains("no more connections")) }
        coEvery { onDemand.page("movie:p:1") } throws WebRemote.Refused("No page"); assertEquals("No page", ask("/api/watch?id=movie:p:1&page=1", "POST").second.getString("error"))
        coEvery { onDemand.titles(any(), any(), any(), any(), any(), any()) } answers { JSONObject().put("asked", args.dropLast(1).joinToString("|")) }
        assertEquals("SERIES|g|a b|0|200|false", ask("/api/titles?kind=series&group=g&q=a%20b&offset=-3&limit=999").second.getString("asked"))
        assertEquals("MOVIE|||0|60|true", ask("/api/titles?kind=movie&others=1").second.getString("asked"))
    }

    @Test fun `what plays, where it is and what it looks like`() {
        assertFalse(ask("/api/state").second.has("ondemand"))
        coEvery { onDemand.playing() } returns JSONObject().put("name", "Film"); assertEquals("Film", ask("/api/state").second.getJSONObject("ondemand").getString("name"))
        coEvery { live.info() } returns JSONObject().put("rows", 2); assertEquals(2, ask("/api/info").second.getInt("rows"))
        coEvery { live.place("a|b", "g", true) } returns JSONObject().put("index", 7); assertEquals(7, ask("/api/place?channel=a%7Cb&group=g&others=1").second.getInt("index"))
    }

    @Test fun `the page tells whether it's used, and a press is use as well`() {
        WebUse.forget(); ask("/api/state"); assertFalse(WebUse.now()); ask("/api/state?idle=500"); assertFalse(WebUse.now())
        ask("/api/state?idle=3"); assertTrue(WebUse.now()); WebUse.forget(); ask("/api/zap?channel=a%7Cb%20c", "POST"); assertTrue(WebUse.now()); WebUse.forget()
    }

    @Test fun `what's done with a show is only done with a post`() {
        coEvery { guide.act("a", 5L, "record", "A b", 6L, 7L, setOf(2, 3)) } returns "Saving"
        assertEquals("Saving", ask("/api/act?channel=a&start=5&do=record&title=A%20b&from=6&to=7&days=2,3", "POST").second.getString("message"))
        assertEquals(405, ask("/api/act?channel=a&start=5&do=play").first)
        coEvery { guide.show("a", 5L) } returns JSONObject().put("title", "x"); assertEquals("x", ask("/api/show?channel=a&start=5").second.getString("title"))
    }

    @Test fun `a browser says why the stream didn't play`() {
        every { live.playingName() } returns "News"
        assertEquals(200, ask("/api/trouble?with=mpegts&why=no%0Apicture&played=0", "POST").first)
        assertTrue(com.nuvio.tv.livetv.model.LiveTvLoadReport.shortText(100_000).contains("\"News\" (null, null) didn't start in a browser with mpegts: nopicture"))
        assertEquals(405, ask("/api/trouble?why=x").first)
    }

    @Test fun `every file of the page is there to be asked for`() {
        val page = java.io.File("src/main/assets/webview")
        assertEquals(page.list()!!.toSet(), WebViewServer.FILES.keys)
        val used = Regex("(?:src|href)=\"([^\"#:]+)\"").findAll(java.io.File(page, "index.html").readText()).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("live.m3u", "certificate.crt"), used - WebViewServer.FILES.keys)
    }

    @Test fun `other players get a file with the stream's address, and a look at it doesn't start one`() {
        io.mockk.every { live.playingName() } returns "One"
        assertEquals("#EXTM3U\n#EXTINF:-1,One\nhttp://127.0.0.1:$port/stream.ts?follow=1\n", URL("http://127.0.0.1:$port/live.m3u").readText())
        (URL("http://127.0.0.1:$port/stream.ts?follow=1").openConnection() as HttpURLConnection).run { requestMethod = "HEAD"; assertEquals(200, responseCode); assertEquals("video/mp2t", contentType) }
        assertEquals(0, WebStream.relay.watching)
        assertEquals(404, ask("/hls/1/0.ts").first); assertEquals(404, ask("/hls/../x").first)
    }

    @Test fun `asks for channels within bounds`() {
        assertEquals("a group|é x|0|200", ask("/api/channels?group=a%20group&q=%C3%A9+x&offset=-5&limit=9999").second.getString("asked"))
        assertEquals("||0|100", ask("/api/channels").second.getString("asked"))
        coEvery { live.otherChannels("g", "", 0, 100, false) } returns JSONObject().put("asked", "others"); coEvery { live.otherChannels("g", "", 0, 100, true) } returns JSONObject().put("asked", "others with catch-up"); coEvery { live.otherGroups() } returns JSONObject().put("asked", "other groups")
        coEvery { live.search("g", "rtp 1", true, false, 0, 100) } returns JSONObject().put("asked", "all with catch-up"); coEvery { live.search("", "x", false, true, 50, 10) } returns JSONObject().put("asked", "all hidden")
        assertEquals("all with catch-up", ask("/api/channels?all=1&group=g&q=rtp+1&catchup=1").second.getString("asked")); assertEquals("all hidden", ask("/api/channels?all=1&others=1&q=x&offset=50&limit=10").second.getString("asked"))
        assertEquals("others with catch-up", ask("/api/channels?group=g&others=1&catchup=1").second.getString("asked"))
        assertEquals("others", ask("/api/channels?group=g&others=1").second.getString("asked")); assertEquals("other groups", ask("/api/groups?others=1").second.getString("asked"))
    }

    @Test fun `recordings are read with a GET and changed with a POST`() {
        coEvery { recordings.list(true) } returns JSONObject().put("recorded", 3)
        coEvery { recordings.recording("r 1", "rename", "A & B") } returns null
        io.mockk.every { recordings.schedule("s", "change", "T", 5L, 9L, setOf(2, 4), true) } returns "Saving"
        io.mockk.every { recordings.rule("x", "keep", 3) } returns null
        coEvery { recordings.add("c", "", 5L, 9L, emptySet()) } throws WebRemote.Refused("In the past")
        assertEquals(3, ask("/api/recordings?opened=1").second.getInt("recorded"))
        for (path in listOf("recording?id=r&do=delete", "schedule?id=s&do=cancel", "rule?id=x&do=stop", "record?channel=c")) assertEquals(path, 405, ask("/api/$path").first)
        assertEquals(403, ask("/api/recording?id=r&do=delete", "POST", fromPage = false).first)
        assertEquals(200, ask("/api/recording?id=r+1&do=rename&title=A+%26+B", "POST").first)
        assertEquals("Saving", ask("/api/schedule?id=s&do=change&title=T&start=5&stop=9&days=2,4,x&all=1", "POST").second.getString("message"))
        assertEquals(200, ask("/api/rule?id=x&do=keep&value=3", "POST").first)
        coEvery { recordings.recording("r", "end", "", 9L) } returns "Until nine"; assertEquals("Until nine", ask("/api/recording?id=r&do=end&stop=9", "POST").second.getString("message"))
        coEvery { guide.recordNow("c", "Mine", 9L) } returns "On"; assertEquals("On", ask("/api/recordnow?channel=c&title=Mine&to=9", "POST").second.getString("message")); assertEquals(405, ask("/api/recordnow?channel=c&to=9").first)
        assertEquals("In the past", ask("/api/record?channel=c&start=5&stop=9", "POST").second.getString("error"))
    }

    @Test fun `changes only on a POST, and says why it couldn't`() {
        assertEquals(405, ask("/api/zap?channel=gone").first)
        assertEquals(405, ask("/api/key?key=ok").first)
        assertEquals(200, ask("/api/zap?channel=a%7Cb+c", "POST").first)
        assertEquals(409, ask("/api/zap?channel=gone", "POST").first)
        assertEquals("Locked", ask("/api/zap?channel=locked", "POST").second.getString("error"))
        assertEquals("Unknown key", ask("/api/key?key=reboot;rm&action=down", "POST").second.getString("error"))
        coEvery { guide.channelShows("a") } throws IllegalStateException("broken")
        assertEquals(500, ask("/api/guide?channel=a").first)
    }
}
