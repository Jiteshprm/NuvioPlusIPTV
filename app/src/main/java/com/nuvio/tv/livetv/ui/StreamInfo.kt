package com.nuvio.tv.livetv.ui

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.livetv.model.LiveChannel

/** Stream info: what is known about the channel or recording that plays. Main thread. */
internal fun streamInfoRows(
    context: Context,
    player: androidx.media3.common.Player?,
    channel: LiveChannel,
    shape: com.nuvio.tv.livetv.player.PictureShape,
    captions: String?,
    streamId: String?,
    bitrate: String?,
    /** Whose server it comes from. */
    source: Boolean = true,
): List<Pair<String, String>> {
    val exo = player as? androidx.media3.exoplayer.ExoPlayer
    return buildList {
        add(context.getString(R.string.iptv_manual_recording_channel) to "${channel.number}  ${channel.name}")
        addAll(pictureAndSoundRows(context, exo, shape))
        captions?.let { add(context.getString(R.string.iptv_player_captions) to it) }
        exo?.let { p -> add(context.getString(R.string.iptv_player_buffered) to "${p.totalBufferedDuration / 1000} s") }
        if (source) add(context.getString(R.string.stream_info_source) to (runCatching { android.net.Uri.parse(channel.url).host }.getOrNull() ?: "—"))
        bitrate?.let { add(context.getString(R.string.iptv_player_average_bitrate) to it) }
        streamId?.let { add(context.getString(R.string.iptv_player_stream_id) to it) }
    }
}

/** The part of it about the picture and the sound, which a movie has as well. */
internal fun pictureAndSoundRows(context: Context, exo: androidx.media3.exoplayer.ExoPlayer?, shape: com.nuvio.tv.livetv.player.PictureShape): List<Pair<String, String>> {
    val v = exo?.videoFormat
    val a = exo?.audioFormat
    val onlySound = v == null && a != null && exo?.currentTracks?.containsType(androidx.media3.common.C.TRACK_TYPE_VIDEO) == false
    return buildList {
        v?.let { f ->
            if (f.width > 0) add(context.getString(R.string.stream_info_resolution) to "${f.width} × ${f.height}" +
                when (com.nuvio.tv.livetv.player.LiveStreamFacts.interlaced(f)) { true -> "i"; false -> "p"; null -> "" } + qualityName(f.height)?.let { "  ($it)" }.orEmpty())
            val size = exo?.videoSize ?: androidx.media3.common.VideoSize.UNKNOWN
            val par = if (size.width > 0) size.pixelWidthHeightRatio else f.pixelWidthHeightRatio
            val w = if (size.width > 0) size.width else f.width
            val h = if (size.height > 0) size.height else f.height
            com.nuvio.tv.livetv.player.LivePictureShape.aspect(w, h, par, shape)?.let { aspect ->
                val pic = com.nuvio.tv.livetv.player.LivePictureShape
                val note = when {
                    pic.ignoresFlag(w, par, shape) -> context.getString(R.string.iptv_player_shape_ignored, pic.ratioText(w * par / h))
                    pic.hasFlag(par) -> context.getString(R.string.iptv_player_shape_stream)
                    else -> ""
                }
                add(context.getString(R.string.iptv_player_shape) to "${pic.ratioText(aspect)}$note")
            }
            if (f.frameRate > 0f) add(context.getString(R.string.iptv_player_frame_rate) to "%.2f fps".format(f.frameRate).replace(".00", ""))
            add(context.getString(R.string.video_section) to listOfNotNull(f.sampleMimeType?.substringAfter('/'), f.codecs).joinToString(" · ").ifBlank { context.getString(R.string.type_unknown) })
            val br = if (f.bitrate > 0) f.bitrate else f.averageBitrate
            if (br > 0) add(context.getString(R.string.iptv_player_video_bitrate) to "%.1f Mbps".format(br / 1_000_000f))
        } ?: add(context.getString(R.string.video_section) to context.getString(if (onlySound) R.string.iptv_player_only_sound else R.string.iptv_player_not_known_yet))
        a?.let { f ->
            add(
                context.getString(R.string.audio_section) to listOfNotNull(
                    f.sampleMimeType?.substringAfter('/'),
                    f.channelCount.takeIf { it > 0 }?.let { c -> when (c) { 1 -> context.getString(R.string.iptv_player_mono); 2 -> context.getString(R.string.iptv_player_stereo); 6 -> "5.1"; 8 -> "7.1"; else -> context.getString(R.string.iptv_player_channel_count, c) } },
                    f.sampleRate.takeIf { it > 0 }?.let { r -> "${r / 1000} kHz" },
                    f.language
                ).joinToString(" · ")
            )
        }
    }
}

private fun qualityName(height: Int): String? = when {
    height >= 1800 -> "4K"
    height >= 1000 -> "Full HD"
    height >= 700 -> "HD"
    height > 0 -> "SD"
    else -> null
}
