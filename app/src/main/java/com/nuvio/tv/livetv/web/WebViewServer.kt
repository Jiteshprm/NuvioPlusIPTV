package com.nuvio.tv.livetv.web

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** The web view's page and what it asks for. Only answers its own page (see [WebAccess]). */
internal class WebViewServer(private val context: Context, host: String, port: Int, private val liveTv: WebLiveTv) : NanoHTTPD(host, port) {

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.orEmpty()
        val api = path.startsWith("/api/")
        if (!WebAccess.allowed(session.headers["host"], session.headers["x-nuvio-web"], api)) return failed(Response.Status.FORBIDDEN, "Not allowed")
        return try {
            when {
                api -> answer(session, path.removePrefix("/api/"))
                path == "/stream.ts" -> newChunkedResponse(Response.Status.OK, "video/mp2t", WebStream.relay.watch(sound = session.parms["audio"] != "0")).fresh()
                session.method != Method.GET -> failed(Response.Status.METHOD_NOT_ALLOWED, "Not allowed")
                else -> file(path)
            }
        } catch (e: WebRemote.Refused) {
            failed(Response.Status.CONFLICT, e.message.orEmpty())
        } catch (e: Exception) {
            Log.w(TAG, "$path: $e")
            failed(Response.Status.INTERNAL_ERROR, "The app couldn't do that (${e.javaClass.simpleName})")
        }
    }

    private fun answer(session: IHTTPSession, what: String): Response = runBlocking {
        val q = session.parms
        val changes = what == "key" || what == "zap"
        if (session.method != if (changes) Method.POST else Method.GET) return@runBlocking failed(Response.Status.METHOD_NOT_ALLOWED, "Not allowed")
        when (what) {
            "state" -> json(liveTv.state())
            "groups" -> json(liveTv.groups())
            "channels" -> json(liveTv.channels(q["group"].orEmpty(), q["q"].orEmpty().trim(),
                (q["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0), (q["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 200)))
            "info" -> json(liveTv.info())
            "shot.jpg" -> WebScreen.picture(context)?.let { bytes ->
                newFixedLengthResponse(Response.Status.OK, "image/jpeg", bytes.inputStream(), bytes.size.toLong()).fresh()
            } ?: failed(Response.Status.CONFLICT, "Another app is on the TV, so there's no picture of it.")
            "key" -> { WebRemote.press(context, q["key"].orEmpty(), q["action"].orEmpty()); json(JSONObject()) }
            "zap" -> if (liveTv.zap(q["channel"].orEmpty())) json(JSONObject()) else failed(Response.Status.CONFLICT, "Open the app on the TV first.")
            else -> failed(Response.Status.NOT_FOUND, "Not found")
        }
    }

    private fun file(path: String): Response {
        val name = if (path == "/") "index.html" else path.removePrefix("/")
        val type = FILES[name] ?: return failed(Response.Status.NOT_FOUND, "Not found")
        val bytes = context.assets.open("webview/$name").use { it.readBytes() }
        return newFixedLengthResponse(Response.Status.OK, type, bytes.inputStream(), bytes.size.toLong()).fresh()
    }

    private fun json(o: JSONObject): Response = newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", o.toString()).fresh()

    private fun failed(status: Response.Status, why: String): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", JSONObject().put("error", why).toString()).fresh()

    private fun Response.fresh(): Response = apply {
        addHeader("Cache-Control", "no-store")
        addHeader("X-Content-Type-Options", "nosniff")
        addHeader("X-Frame-Options", "DENY")
    }

    internal companion object {
        private const val TAG = "WebViewServer"
        val FILES = mapOf(
            "index.html" to "text/html; charset=utf-8", "style.css" to "text/css; charset=utf-8",
            "app.js" to "text/javascript; charset=utf-8", "tidy.js" to "text/javascript; charset=utf-8", "mpegts.js" to "text/javascript; charset=utf-8",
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
        val name = host?.trim()?.lowercase()?.let { if (it.startsWith("[")) it.substringBefore(']').drop(1) else it.substringBefore(':') } ?: return false
        val here = name.matches(V4) || (':' in name) || '.' !in name || HOME.any(name::endsWith)
        return here && name.isNotEmpty() && (!api || pageHeader == "1")
    }

    private val V4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    private val HOME = listOf(".local", ".lan", ".home", ".home.arpa", ".internal")
}
