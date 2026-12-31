package com.nuvio.tv.livetv.player

import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Radio channels that come as DASH (the BBC's do): their list of pieces, read as [HlsPieces] reads an HLS one, so a
 * recording saves it the same way. Only sound; a channel with a picture isn't recorded from DASH.
 */
internal object DashSound {
    /** It can be read, but not recorded: it has a picture, is locked, or lists its pieces some other way. */
    class NotRecordable : java.io.IOException("This DASH stream can't be recorded")

    fun isDashLink(link: String): Boolean = link.substringBefore('?').substringBefore('#').endsWith(".mpd", ignoreCase = true)
    fun isDash(text: String): Boolean = text.take(4_000).contains("<MPD")

    /** The pieces of [text] that are out by [nowMs]: the newest [MOST] of a live one, all of a finished one. */
    fun parse(text: String, url: String, nowMs: Long): HlsPieces.Media {
        val mpd = runCatching {
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false; isExpandEntityReferences = false }
            factory.newDocumentBuilder().parse(ByteArrayInputStream(text.trim().toByteArray())).documentElement
        }.getOrNull() ?: throw NotRecordable()
        val live = mpd.getAttribute("type") == "dynamic"
        val period = mpd.children("Period").lastOrNull() ?: throw NotRecordable()
        val sets = period.children("AdaptationSet")
        if (sets.any { it.isPicture() } || mpd.getElementsByTagName("ContentProtection").length > 0) throw NotRecordable()
        val (set, sound) = sets.flatMap { s -> s.children("Representation").map { s to it } }
            .maxByOrNull { it.second.getAttribute("bandwidth").toLongOrNull() ?: 0L } ?: throw NotRecordable()

        var base = url
        for (level in listOf(mpd, period, set, sound)) level.children("BaseURL").firstOrNull()?.let { base = HlsPieces.resolve(base, it.textContent.trim()) }
        val templates = listOf(sound, set, period).mapNotNull { it.children("SegmentTemplate").firstOrNull() }
        fun of(name: String) = templates.firstNotNullOfOrNull { t -> t.getAttribute(name).takeIf { it.isNotEmpty() } }
        val media = of("media") ?: throw NotRecordable()
        val scale = (of("timescale")?.toLongOrNull() ?: 1L).coerceAtLeast(1L)
        val firstNumber = of("startNumber")?.toLongOrNull() ?: 1L
        fun link(pattern: String, number: Long, time: Long) = HlsPieces.resolve(base, fill(pattern, sound.getAttribute("id"), sound.getAttribute("bandwidth"), number, time))

        val began = if (live) (java.time.OffsetDateTime.parse(mpd.getAttribute("availabilityStartTime").let { if (it.endsWith("Z") || it.drop(10).contains('+')) it else it + "Z" })
            .toInstant().toEpochMilli() + (seconds(period.getAttribute("start")) * 1000).toLong()) else 0L
        val pieces = ArrayList<HlsPieces.Piece>()
        val timeline = templates.firstNotNullOfOrNull { it.children("SegmentTimeline").firstOrNull() }
        if (timeline != null) {
            var time = 0L; var number = firstNumber
            val byTime = media.contains("\$Time")
            val rows = timeline.children("S")
            val offset = of("presentationTimeOffset")?.toLongOrNull() ?: 0L
            rows.forEachIndexed { i, s ->
                s.getAttribute("t").toLongOrNull()?.let { time = it }
                val d = s.getAttribute("d").toLongOrNull()?.takeIf { it > 0 } ?: throw NotRecordable()
                var times = (s.getAttribute("r").toLongOrNull() ?: 0L) + 1
                // Open-ended: up to the next row, or to now.
                if (times <= 0) {
                    val until = rows.getOrNull(i + 1)?.getAttribute("t")?.toLongOrNull()
                        ?: if (live) offset + (nowMs - began) * scale / 1000 else throw NotRecordable()
                    times = ((until - time) / d).coerceAtLeast(0)
                }
                val skip = if (live) (times - MOST).coerceAtLeast(0) else 0
                time += skip * d; number += skip
                repeat((times - skip).toInt()) {
                    pieces += HlsPieces.Piece(if (byTime) time else number, d.toDouble() / scale, link(media, number, time), false)
                    time += d; number++
                }
            }
        } else {
            val d = of("duration")?.toLongOrNull()?.takeIf { it > 0 } ?: throw NotRecordable()
            val sec = d.toDouble() / scale
            // One less than are out by the clock: this box's can be a little ahead of the station's.
            val count = if (live) ((nowMs - began) / 1000.0 / sec).toLong() - 1
                else kotlin.math.ceil(seconds(mpd.getAttribute("mediaPresentationDuration")) / sec).toLong()
            for (i in (if (live) (count - MOST).coerceAtLeast(0) else 0L) until count) {
                val number = firstNumber + i
                pieces += HlsPieces.Piece(number, sec, link(media, number, i * d), false)
            }
        }
        val kept = if (live) pieces.takeLast(MOST) else pieces
        return HlsPieces.Media(
            target = kotlin.math.ceil(kept.maxOfOrNull { it.dur } ?: 6.0).toInt().coerceAtLeast(1), pieces = kept,
            mapUri = of("initialization")?.let { link(it, 0, 0) }, ended = !live, encrypted = false)
    }

    private fun Element.children(name: String): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.filter { it.tagName.substringAfterLast(':') == name }

    private fun Element.isPicture(): Boolean {
        fun kind(e: Element) = e.getAttribute("contentType") + " " + e.getAttribute("mimeType")
        return (listOf(this) + children("Representation") + children("ContentComponent")).any { kind(it).contains("video") }
    }

    /** "$RepresentationID$-$Number%05d$.m4s" with what belongs in it. */
    private fun fill(pattern: String, id: String, bandwidth: String, number: Long, time: Long): String =
        NAME.replace(pattern) { m ->
            val value = when (m.groupValues[1]) {
                "RepresentationID" -> return@replace id
                "Bandwidth" -> bandwidth.toLongOrNull() ?: 0L
                "Number" -> number
                else -> time
            }
            m.groupValues[2].toIntOrNull()?.let { value.toString().padStart(it, '0') } ?: value.toString()
        }.replace("$$", "$")

    /** "PT1H2M3.5S" in seconds. */
    private fun seconds(text: String): Double = LENGTH.matchEntire(text)?.destructured?.let { (d, h, m, s) ->
        (d.toDoubleOrNull() ?: 0.0) * 86_400 + (h.toDoubleOrNull() ?: 0.0) * 3_600 + (m.toDoubleOrNull() ?: 0.0) * 60 + (s.toDoubleOrNull() ?: 0.0)
    } ?: 0.0

    private val NAME = Regex("""\$(RepresentationID|Number|Bandwidth|Time)(?:%0(\d+)d)?\$""")
    private val LENGTH = Regex("""P(?:([\d.]+)D)?(?:T(?:([\d.]+)H)?(?:([\d.]+)M)?(?:([\d.]+)S)?)?""")
    private const val MOST = 12
}
