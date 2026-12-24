package com.nuvio.tv.livetv.record

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.R
import com.nuvio.tv.livetv.model.ChannelPlacement
import com.nuvio.tv.livetv.mui.Mui
import kotlinx.coroutines.flow.StateFlow

/**
 * The channels being recorded right now, by their original tag. A recording counts once something is
 * saved: not while it's only scheduled, or still trying to connect.
 */
internal fun recordingChannelKeys(recordings: List<LiveTvRecording>): Set<String> =
    recordings.asSequence()
        .filter { it.isRecording && (it.durationSec > 0 || it.sizeBytes > 0) }
        .mapTo(HashSet()) { ChannelPlacement.baseKeyOf(it.channelKey) }

/** Whether the channel (or the original of a copied one) is in [recordingChannelKeys]. */
internal fun Set<String>.isRecordingChannel(channelKey: String): Boolean =
    isNotEmpty() && ChannelPlacement.baseKeyOf(channelKey) in this

/** [recordingChannelKeys], changing only when a channel starts or stops: a recording's progress never redraws a list. */
@Composable
internal fun rememberRecordingChannelKeys(recordings: StateFlow<List<LiveTvRecording>>): State<Set<String>> {
    val list by recordings.collectAsStateWithLifecycle()
    return remember(recordings) { derivedStateOf { recordingChannelKeys(list) } }
}

/** The red mark beside a channel that is being recorded. */
@Composable
internal fun RecordingMark(modifier: Modifier = Modifier) {
    Icon(Icons.Filled.FiberManualRecord, stringResource(R.string.iptv_rec_info_recording_now), tint = Mui.Live, modifier = modifier)
}
