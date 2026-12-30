package com.nuvio.tv.livetv.player

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes

/** What Stream info says about the stream itself: the provider's name for it, and whether it's interlaced. */
internal object LiveStreamFacts {
    private const val MOST = 80
    private val ASKED_FOR = Regex("""(?:^|&)(?:stream|stream_id|channel|ch|id)=(\d+)(?=&|$)""", RegexOption.IGNORE_CASE)
    private val EXTENSION = Regex("""(?:^|&)extension=(\w{1,5})(?=&|$)""", RegexOption.IGNORE_CASE)
    private val SCHEME = Regex("""^[a-z][a-z0-9+.-]*://""", RegexOption.IGNORE_CASE)

    /**
     * The end of the link, "234.ts": never the login in front of it, nor what comes after a "?". Links that name the
     * channel there ("live.php?mac=…&stream=234&extension=ts") give the same. Null when it says nothing.
     */
    fun id(url: String?): String? {
        // Playlists can have headers after a bar ("…/234.ts|User-Agent=…"), portals a word in front ("ffrt http://…").
        val link = url.orEmpty().trim().substringAfterLast(' ').substringBefore('|').substringBefore('#')
        if (!SCHEME.containsMatchIn(link) || link.startsWith("file:", true) || "://127.0.0.1" in link || "://localhost" in link) return null
        val query = link.substringAfter('?', "")
        val last = link.substringBefore('?').replace(SCHEME, "").trimEnd('/').let { if ('/' in it) it.substringAfterLast('/') else "" }
        ASKED_FOR.find(query)?.takeIf { last.none(Char::isDigit) }?.let { asked ->
            return asked.groupValues[1] + EXTENSION.find(query)?.groupValues?.get(1)?.let { ".$it" }.orEmpty()
        }
        return last.takeIf { l -> l.isNotEmpty() && l.length <= MOST && l.any { it.isDigit() || it == '.' } }
    }

    /** Whether the video comes as fields, half a picture at a time ("1080i"); null when it doesn't say. */
    fun interlaced(format: Format?): Boolean? {
        val data = format?.initializationData?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            when (format.sampleMimeType) {
                MimeTypes.VIDEO_H264 -> data.firstNotNullOfOrNull(LiveH264Cadence::interlaced)
                MimeTypes.VIDEO_H265 -> data.firstNotNullOfOrNull(::h265)
                MimeTypes.VIDEO_MPEG2 -> data.firstNotNullOfOrNull(::mpeg2)
                else -> null
            }
        }.getOrNull()
    }

    /** The profile in an SPS says how the pictures were made: progressive, or interlaced. Both or neither says nothing. */
    private fun h265(data: ByteArray): Boolean? {
        val at = starts(data).firstOrNull { it + 1 < data.size && (data[it].toInt() shr 1 and 0x3F) == 33 } ?: return null
        // After its header: a byte of ids, one of the profile and four of what it's compatible with.
        val body = unescaped(data, at + 2, 7)
        if (body.size < 7) return null
        val progressive = body[6].toInt() and 0x80 != 0
        val interlaced = body[6].toInt() and 0x40 != 0
        return if (progressive == interlaced) null else interlaced
    }

    /** progressive_sequence, in the sequence extension. */
    private fun mpeg2(data: ByteArray): Boolean? {
        val at = starts(data).firstOrNull { it + 2 < data.size && data[it] == 0xB5.toByte() && (data[it + 1].toInt() shr 4 and 0xF) == 1 } ?: return null
        return data[at + 2].toInt() and 0x08 == 0
    }

    /** Where each part begins, after its 00 00 01. */
    private fun starts(d: ByteArray): List<Int> =
        (0 until d.size - 3).filter { d[it] == 0.toByte() && d[it + 1] == 0.toByte() && d[it + 2] == 1.toByte() }.map { it + 3 }

    /** [count] bytes from [from] on, without the 03 that keeps 00 00 0x from looking like a start. */
    private fun unescaped(d: ByteArray, from: Int, count: Int): ByteArray {
        val out = ArrayList<Byte>(count)
        var i = from
        while (i < d.size && out.size < count) {
            if (d[i] == 3.toByte() && i - from >= 2 && d[i - 1] == 0.toByte() && d[i - 2] == 0.toByte()) { i++; continue }
            out += d[i++]
        }
        return out.toByteArray()
    }
}
