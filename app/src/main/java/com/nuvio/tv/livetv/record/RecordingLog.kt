package com.nuvio.tv.livetv.record

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * log.txt in a recording's folder: how it was made, a line at a time, so a recording that came out wrong can be
 * looked into later (the box's own log only goes back a few hours, often less). Never a login or an address.
 */
internal class RecordingLog(private val dir: File) {
    private val file = File(dir, NAME)
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private var lines = 0
    private var before = ""
    private var repeats = 0

    /** Adds a line. The same thing over and over is kept as a count. */
    @Synchronized fun add(text: String) {
        if (text == before) { repeats++; return }
        flush()
        before = text
        if (lines == MAX_LINES) write("(more left out)")
        if (lines++ < MAX_LINES) write(text)
    }

    /** The last line, which always gets in. */
    @Synchronized fun end(text: String) { flush(); before = ""; write(text) }

    private fun flush() {
        if (repeats > 0 && lines <= MAX_LINES) write("(again $repeats times)")
        repeats = 0
    }

    private fun write(text: String) {
        // Deleted meanwhile, or the drive taken out: nothing to keep it for.
        if (dir.isDirectory) runCatching { file.appendText("${stamp.format(Date())}  ${text.replace('\n', ' ')}\n") }
    }

    companion object {
        const val NAME = "log.txt"
        private const val MAX_LINES = 1_000
        private val REPLAY = Regex("""/timeshift/[^/]+/[^/]+/(\d+)/([0-9:-]+)/(\d+)(\.\w+)?""")

        /** What kind of link [url] is, without the address or the login in it. */
        fun link(url: String): String {
            val path = url.substringBefore('?')
            fun ask(name: String) = Regex("[?&]$name=([0-9:-]+)").find(url)?.groupValues?.get(1)
            REPLAY.find(path)?.destructured?.let { (minutes, from, id, ext) -> return "replay link${if (ext.isEmpty()) "" else " ($ext)"}, channel $id, $minutes min from $from" }
            if (path.endsWith("timeshift.php", true)) return "replay link (timeshift.php), channel ${ask("stream")}, ${ask("duration")} min from ${ask("start")}"
            val ext = path.substringAfter("://").substringAfter('/', "").substringAfterLast('/').substringAfterLast('.', "").takeIf { it.length in 1..5 && it.all(Char::isLetterOrDigit) }
            return "link" + (ext?.let { " (.$it)" } ?: "")
        }

        /** [text] with no addresses in it: errors like to quote them. */
        fun clean(text: String): String = text.replace(Regex("""\w+://\S+"""), "(link)").replace(ADDRESS, "(address)")

        /** "tv.example.com", "10.0.0.5:80", with the slash Java likes to put before one. */
        private val ADDRESS = Regex("""/?\b(?:\d{1,3}(?:\.\d{1,3}){3}|(?:[a-z0-9-]+\.)+[a-z]{2,})(?::\d+)?\b(?:/\d{1,3}(?:\.\d{1,3}){3}(?::\d+)?)?""")
    }
}
