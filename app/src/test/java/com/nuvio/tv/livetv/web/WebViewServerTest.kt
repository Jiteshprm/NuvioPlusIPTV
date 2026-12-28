package com.nuvio.tv.livetv.web

import android.app.Application
import io.mockk.coEvery
import io.mockk.mockk
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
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
    private val port = ServerSocket(0).use { it.localPort }
    private val server = WebViewServer(mockk(), "127.0.0.1", port, live)

    @Before fun open() {
        coEvery { live.state() } returns JSONObject().put("app", "TV")
        coEvery { live.channels(any(), any(), any(), any()) } answers { JSONObject().put("asked", args.dropLast(1).joinToString("|")) }
        coEvery { live.zap("a|b c") } returns true
        coEvery { live.zap("gone") } returns false
        coEvery { live.zap("locked") } throws WebRemote.Refused("Locked")
        coEvery { live.info() } throws IllegalStateException("broken")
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
    }

    @Test fun `changes only on a POST, and says why it couldn't`() {
        assertEquals(405, ask("/api/zap?channel=gone").first)
        assertEquals(405, ask("/api/key?key=ok").first)
        assertEquals(200, ask("/api/zap?channel=a%7Cb+c", "POST").first)
        assertEquals(409, ask("/api/zap?channel=gone", "POST").first)
        assertEquals("Locked", ask("/api/zap?channel=locked", "POST").second.getString("error"))
        assertEquals("Unknown key", ask("/api/key?key=reboot;rm&action=down", "POST").second.getString("error"))
        assertEquals(500, ask("/api/info").first)
    }
}
