package com.nuvio.tv.livetv.web

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import com.nuvio.tv.livetv.ondemand.VodKind
import fi.iki.elonen.NanoHTTPD
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** The web view's page and what it asks for. Only answers its own page (see [WebAccess]). */
internal class WebViewServer(
    private val context: Context, host: String, port: Int, private val liveTv: WebLiveTv, private val recordings: WebRecordings,
    private val sports: WebSports, private val onDemand: WebOnDemand, private val guide: WebGuide,
    /** Every way the page is open, this one included. */
    private val doors: Doors = Doors(http = port),
    /** The certificate to install for https without warnings, or null without https. */
    private val issuer: (() -> ByteArray)? = null,
    /** Answers https with this; null: http. */
    private val tls: SSLSocketFactory? = null,
    /** The first byte someone sends, left where it is; -1 when nothing comes. */
    private val firstByte: (Socket) -> Int = ::peek,
) : NanoHTTPD(host, port) {
    /** The ports for http and https; null where that isn't on. */
    data class Doors(val http: Int? = null, val https: Int? = null)


    override fun createClientHandler(accepted: Socket, input: InputStream): ClientHandler =
        if (tls == null) super.createClientHandler(accepted, input) else SecureHandler(accepted, input, tls)

    /** Who types the address without "https://" asks in plain http: they're sent on, instead of getting nothing at all. */
    private inner class SecureHandler(private val socket: Socket, private val input: InputStream, private val tls: SSLSocketFactory) : ClientHandler(input, socket) {
        @Volatile private var secure: SSLSocket? = null

        override fun close() {
            runCatching { secure?.close() }
            super.close()
        }

        override fun run() {
            try {
                val first = firstByte(socket)
                if (first == TLS_HELLO) {
                    val s = tls.createSocket(socket, socket.inetAddress.hostAddress, socket.port, true) as SSLSocket
                    secure = s
                    s.useClientMode = false
                    s.enabledProtocols = s.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
                    s.startHandshake()
                    super@WebViewServer.createClientHandler(s, s.inputStream).run()
                } else if (first >= 0) sendOn()
            } catch (e: IOException) {
                // A browser that doesn't trust the certificate (yet) hangs up here.
                Log.d(TAG, "https: $e")
            } finally {
                close()
                asyncRunner.closed(this)
            }
        }

        private fun sendOn() {
            val lines = ArrayList<String>()
            val line = StringBuilder()
            var left = 8_192
            while (left-- > 0) {
                val c = input.read()
                if (c < 0) break
                if (c == '\r'.code) continue
                if (c != '\n'.code) { line.append(c.toChar()); continue }
                if (line.isEmpty()) break
                lines += line.toString()
                line.setLength(0)
            }
            val to = WebAccess.secureAddress(lines, listeningPort)
            val answer = if (to != null) "HTTP/1.1 307 Temporary Redirect\r\nLocation: $to\r\n" else "HTTP/1.1 400 Bad Request\r\n"
            socket.getOutputStream().run { write("${answer}Cache-Control: no-store\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); flush() }
        }
    }

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.orEmpty()
        val api = path.startsWith("/api/")
        if (!WebAccess.allowed(session.headers["host"], session.headers["x-nuvio-web"], api)) return failed(Response.Status.FORBIDDEN, "Not allowed")
        return try {
            when {
                api -> answer(session, path.removePrefix("/api/"))
                session.method != Method.GET && session.method != Method.HEAD -> failed(Response.Status.METHOD_NOT_ALLOWED, "Not allowed")
                path == "/stream.ts" -> stream(session)
                path == "/live.m3u8" -> WebStream.hls.list(sound(session))?.let { file(it.toByteArray(), HLS) } ?: failed(Response.Status.SERVICE_UNAVAILABLE, "Nothing to stream right now")
                path.startsWith("/hls/") -> piece(path)
                path == "/live.m3u" -> playlist(session)
                path == "/certificate.crt" -> issuer?.let { file(it(), "application/x-x509-ca-cert") }
                    ?: failed(Response.Status.NOT_FOUND, "https is off")
                else -> file(path)
            }
        } catch (e: WebOnDemand.NoConnection) {
            failed(Response.Status.CONFLICT, e.message.orEmpty(), JSONObject().put("full", e.json()))
        } catch (e: WebRemote.Refused) {
            failed(Response.Status.CONFLICT, e.message.orEmpty())
        } catch (e: Exception) {
            Log.w(TAG, "$path: $e")
            failed(Response.Status.INTERNAL_ERROR, "The app couldn't do that (${e.javaClass.simpleName})")
        }
    }

    private fun answer(session: IHTTPSession, what: String): Response = runBlocking {
        val q = session.parms
        val changes = what in CHANGES
        if (session.method != if (changes) Method.POST else Method.GET) return@runBlocking failed(Response.Status.METHOD_NOT_ALLOWED, "Not allowed")
        // What's asked for by pressing something. The tablet app's own playing has nothing to do with the TV's.
        if (changes && what != "trouble" && what != "link") WebUse.seen(0)
        when (what) {
            "state" -> { q["idle"]?.toLongOrNull()?.let { WebUse.seen(it) }; json(liveTv.state().put("ondemand", onDemand.playing()).put("http", doors.http).put("https", doors.https)) }
            "info" -> json(liveTv.info())
            "place" -> json(liveTv.place(q["channel"].orEmpty(), q["group"].orEmpty(), others = q["others"] == "1"))
            "groups" -> json(if (q["others"] == "1") liveTv.otherGroups() else liveTv.groups())
            "channels" -> {
                val offset = (q["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
                val limit = (q["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 200)
                val group = q["group"].orEmpty()
                val text = q["q"].orEmpty().trim()
                val catchup = q["catchup"] == "1"
                json(when {
                    q["all"] == "1" -> liveTv.search(group, text, catchup, others = q["others"] == "1", offset = offset, limit = limit)
                    q["others"] == "1" -> liveTv.otherChannels(group, text, offset, limit, catchup)
                    else -> liveTv.channels(group, text, offset, limit, catchup)
                })
            }
            "guide" -> json(guide.channelShows(q["channel"].orEmpty()))
            "show" -> json(guide.show(q["channel"].orEmpty(), time(q["start"])))
            "act" -> said(guide.act(q["channel"].orEmpty(), time(q["start"]), q["do"].orEmpty(), q["title"].orEmpty(), time(q["from"]), time(q["to"]), days(q["days"])))
            "shot.jpg" -> WebScreen.picture(context)?.let { bytes ->
                newFixedLengthResponse(Response.Status.OK, "image/jpeg", bytes.inputStream(), bytes.size.toLong()).fresh()
            } ?: failed(Response.Status.CONFLICT, "Another app is on the TV, so there's no picture of it.")
            "key" -> { WebRemote.press(context, q["key"].orEmpty(), q["action"].orEmpty()); json(JSONObject()) }
            "zap" -> if (q["game"].isNullOrEmpty()) zapped(liveTv.zap(q["channel"].orEmpty())) else zapped(sports.watch(q["channel"].orEmpty(), q["game"].orEmpty()))
            "sports" -> json(sports.games(all = q["show"] == "all", day = q["day"]?.toIntOrNull() ?: 0, sport = q["sport"].orEmpty()))
            "game" -> json(sports.game(q["id"].orEmpty()))
            "ondemand" -> json(onDemand.groups(kind(q["kind"]), others = q["others"] == "1"))
            "titles" -> json(onDemand.titles(kind(q["kind"]), q["group"].orEmpty(), q["q"].orEmpty().trim(),
                (q["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0), (q["limit"]?.toIntOrNull() ?: 60).coerceIn(1, 200), others = q["others"] == "1"))
            "title" -> json(onDemand.title(q["id"].orEmpty()))
            "watch" -> if (q["page"] == "1") { onDemand.page(q["id"].orEmpty()); json(JSONObject()) } else { onDemand.watch(q["id"].orEmpty(), q["season"]?.toIntOrNull(), q["episode"]?.toIntOrNull()); json(JSONObject()) }
            "link" -> json(onDemand.link(q["id"].orEmpty(), q["season"]?.toIntOrNull(), q["episode"]?.toIntOrNull(), before = q["before"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0, anyway = q["anyway"] == "1"))
            "trouble" -> { trouble(session); json(JSONObject()) }
            "recordings" -> json(recordings.list(opened = q["opened"] == "1"))
            "recording" -> said(recordings.recording(q["id"].orEmpty(), q["do"].orEmpty(), q["title"].orEmpty(), time(q["stop"])))
            "recordnow" -> said(guide.recordNow(q["channel"].orEmpty(), q["title"].orEmpty(), time(q["to"])))
            "schedule" -> said(recordings.schedule(q["id"].orEmpty(), q["do"].orEmpty(), q["title"].orEmpty(), time(q["start"]), time(q["stop"]), days(q["days"]), q["all"] == "1"))
            "rule" -> said(recordings.rule(q["id"].orEmpty(), q["do"].orEmpty(), q["value"]?.toIntOrNull() ?: Int.MIN_VALUE))
            "record" -> said(recordings.add(q["channel"].orEmpty(), q["title"].orEmpty(), time(q["start"]), time(q["stop"]), days(q["days"])))
            else -> failed(Response.Status.NOT_FOUND, "Not found")
        }
    }

    /** A browser couldn't play the stream, or it stopped: kept where it can be looked up, since only that browser knows why. */
    private fun trouble(session: IHTTPSession) {
        fun clean(text: String?, most: Int) = text.orEmpty().filter { !it.isISOControl() }.take(most)
        val format = WebStream.relay.format
        com.nuvio.tv.livetv.model.LiveTvLoadReport.add("Web page: \"${liveTv.playingName()}\" (${format?.let { it.video ?: "no picture" }}, ${format?.audio}) " +
            (if (session.parms["played"] == "1") "stopped" else "didn't start") + " in a browser with ${clean(session.parms["with"], 10)}: ${clean(session.parms["why"], 160)} · ${clean(session.headers["user-agent"], 160)}")
    }

    private fun zapped(done: Boolean) = if (done) json(JSONObject()) else failed(Response.Status.CONFLICT, "Open the app on the TV first.")
    private fun kind(text: String?) = if (text == VodKind.SERIES.key) VodKind.SERIES else VodKind.MOVIE
    private fun said(message: String?) = json(JSONObject().put("message", message))
    private fun time(text: String?): Long = text?.toLongOrNull() ?: 0L
    /** "2,4,6": Monday, Wednesday and Friday. */
    private fun days(text: String?): Set<Int> = text.orEmpty().split(',').mapNotNull { it.toIntOrNull() }.toSet()

    private fun sound(session: IHTTPSession) = when (session.parms["audio"]) { "0" -> TsRelay.Sound.NONE; "aac" -> TsRelay.Sound.AAC; else -> TsRelay.Sound.SENT }

    /** The stream as it comes in, for the page and for other apps. With follow=1 it goes on when the TV changes channel. */
    private fun stream(session: IHTTPSession): Response {
        // Some players ask what it is first: that mustn't start one.
        if (session.method == Method.HEAD) return file(ByteArray(0), TS)
        return newChunkedResponse(Response.Status.OK, TS, WebStream.relay.watch(sound(session), follow = session.parms["follow"] == "1")).fresh()
    }

    private fun piece(path: String): Response {
        val (show, id) = PIECE.matchEntire(path)?.destructured ?: return failed(Response.Status.NOT_FOUND, "Not found")
        return WebStream.hls.piece(show.toIntOrNull() ?: 0, id.toIntOrNull() ?: 0)?.let { file(it, TS) } ?: failed(Response.Status.NOT_FOUND, "That piece is gone")
    }

    /** A small file that opens the stream in VLC and the like. [WebAccess] has seen to it that the address is only an address. */
    private fun playlist(session: IHTTPSession): Response {
        // Plain http where that's open: few players take a certificate the box made itself.
        val host = WebAccess.nameOf(session.headers["host"]).orEmpty().let { if (':' in it) "[$it]" else it }
        val address = if (doors.http != null) "http://$host:${doors.http}" else "https://$host:${doors.https}"
        val name = liveTv.playingName().ifEmpty { "Live TV" }.replace(Regex("[\\r\\n]"), " ")
        return file("#EXTM3U\n#EXTINF:-1,$name\n$address/stream.ts?follow=1\n".toByteArray(), "audio/x-mpegurl").apply { addHeader("Content-Disposition", "attachment; filename=\"live-tv.m3u\"") }
    }

    private fun file(bytes: ByteArray, type: String): Response = newFixedLengthResponse(Response.Status.OK, type, bytes.inputStream(), bytes.size.toLong()).fresh()

    private fun file(path: String): Response {
        val name = if (path == "/") "index.html" else path.removePrefix("/")
        val type = FILES[name] ?: return failed(Response.Status.NOT_FOUND, "Not found")
        val bytes = context.assets.open("webview/$name").use { it.readBytes() }
        return file(bytes, type)
    }

    private fun json(o: JSONObject): Response = newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", o.toString()).fresh()

    private fun failed(status: Response.Status, why: String, more: JSONObject = JSONObject()): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", more.put("error", why).toString()).fresh()

    private fun Response.fresh(): Response = apply {
        addHeader("Cache-Control", "no-store")
        addHeader("X-Content-Type-Options", "nosniff")
        addHeader("X-Frame-Options", "DENY")
    }

    internal companion object {
        /** How every TLS connection starts. */
        private const val TLS_HELLO = 0x16
        private const val PEEK_MS = 30_000

        private fun peek(socket: Socket): Int {
            val fd = ParcelFileDescriptor.fromSocket(socket) ?: return -1
            return fd.use {
                try {
                    val wait = StructPollfd().apply { this.fd = it.fileDescriptor; events = OsConstants.POLLIN.toShort() }
                    val one = ByteArray(1)
                    if (Os.poll(arrayOf(wait), PEEK_MS) <= 0 || Os.recvfrom(it.fileDescriptor, one, 0, 1, OsConstants.MSG_PEEK, null) <= 0) -1 else one[0].toInt() and 0xFF
                } catch (e: ErrnoException) { throw IOException(e) }
            }
        }

        private const val TAG = "WebViewServer"
        private const val TS = "video/mp2t"
        /** What changes something, or gives away what a page's address bar shouldn't hold: only on a POST. */
        private val CHANGES = setOf("key", "zap", "recording", "schedule", "rule", "record", "recordnow", "watch", "act", "trouble", "link")
        private const val HLS = "application/vnd.apple.mpegurl"
        private val PIECE = Regex("/hls/(\\d+)/(\\d+)\\.ts")
        val FILES = mapOf(
            "index.html" to "text/html; charset=utf-8", "style.css" to "text/css; charset=utf-8",
            "app.js" to "text/javascript; charset=utf-8", "guide.js" to "text/javascript; charset=utf-8", "recordings.js" to "text/javascript; charset=utf-8", "sports.js" to "text/javascript; charset=utf-8", "ondemand.js" to "text/javascript; charset=utf-8",
            "logo.png" to "image/png", "icon.png" to "image/png", "tidy.js" to "text/javascript; charset=utf-8", "mpegts.js" to "text/javascript; charset=utf-8",
        )
    }
}

/**
 * Who may ask. Anyone on the network the server is open to can open the page, but a website open in the same browser
 * must not be able to work the remote behind it: it can't add the page's own header, and it can't pass itself off as
 * the box by pointing its name at it, because only addresses and home network names are answered.
 */
internal object WebAccess {
    fun allowed(host: String?, pageHeader: String?, api: Boolean): Boolean {
        val name = nameOf(host) ?: return false
        val here = name.matches(V4) || (':' in name) || '.' !in name || HOME.any(name::endsWith)
        return here && name.isNotEmpty() && (!api || pageHeader == "1")
    }

    /** The host someone asked for, without its port. */
    fun nameOf(host: String?): String? = host?.trim()?.lowercase()?.let { if (it.startsWith("[")) it.substringBefore(']').drop(1) else it.substringBefore(':') }

    /** Where on https the plain request with these [lines] should go; null when it doesn't say who it asked. */
    fun secureAddress(lines: List<String>, port: Int): String? {
        val path = lines.firstOrNull()?.split(' ')?.getOrNull(1)?.takeIf { it.startsWith("/") } ?: return null
        val host = lines.drop(1).firstOrNull { it.startsWith("host:", true) }?.substringAfter(':')
        if (!allowed(host, null, api = false)) return null
        val name = nameOf(host).orEmpty().let { if (':' in it) "[$it]" else it }
        return "https://$name:$port$path"
    }

    private val V4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    private val HOME = listOf(".local", ".lan", ".home", ".home.arpa", ".internal")
}
