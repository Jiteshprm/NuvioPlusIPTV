package com.nuvio.tv.livetv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.R
import com.nuvio.tv.livetv.record.ManualRecordingDialog
import com.nuvio.tv.livetv.record.PickTimesDialog
import com.nuvio.tv.livetv.record.PickedTimes
import com.nuvio.tv.livetv.record.RecordingChange
import com.nuvio.tv.livetv.record.TimesRequest

/**
 * The times screen, over whatever asked for it ([LiveTvViewModel.askToRecord] and the like): a show still to
 * come opens Schedule a Recording on its own name and times, anything else a start and an end.
 */
@Composable
internal fun RecordTimesHost(viewModel: LiveTvViewModel) {
    val request by viewModel.timesRequest.collectAsStateWithLifecycle()
    val r = request ?: return
    val use24h = remember { viewModel.settings.value.use24HourClock }
    key(r) {
        val show = r.program
        if (r.kind == TimesRequest.Kind.SCHEDULE && show != null) {
            val change = remember { RecordingChange(titleMarks(show.title).title, r.startMs, r.stopMs, isNew = true) }
            val save: (String, Long, Long, Set<Int>) -> Unit = { title, start, stop, days ->
                viewModel.scheduleAt(r, PickedTimes(title, start, stop), days)
            }
            if (ModernLook.on) com.nuvio.tv.livetv.mui.MuiChangeRecording(r.channel.name, use24h, change, save, viewModel::closeTimes, showChannel = !r.channelKnown)
            else ManualRecordingDialog(r.channel, use24h, onSchedule = save, onKeyword = null, onDismiss = viewModel::closeTimes, change = change, showChannel = !r.channelKnown)
        } else if (ModernLook.on) com.nuvio.tv.livetv.mui.MuiPickTimes(r, use24h, viewModel::startTimes, viewModel::closeTimes)
        else PickTimesDialog(r, use24h, viewModel::startTimes, viewModel::closeTimes)
    }
}

/** The times screen's title and its button. */
@Composable
internal fun timesTitle(kind: TimesRequest.Kind): String = stringResource(when (kind) {
    TimesRequest.Kind.PLAY_BETWEEN -> R.string.iptv_times_play_between_title
    TimesRequest.Kind.RECORD_BETWEEN -> R.string.iptv_times_record_between_title
    else -> R.string.iptv_times_record_title
})

@Composable
internal fun timesConfirm(kind: TimesRequest.Kind): String =
    stringResource(if (kind == TimesRequest.Kind.PLAY_BETWEEN) R.string.iptv_times_play else R.string.livetv_backups_record)

/** The line under the times: how long it is, and what happens around it. */
@Composable
internal fun timesNote(kind: TimesRequest.Kind, lengthMs: Long): String {
    val min = ((lengthMs + 30_000L) / 60_000L).toInt()
    val length = when {
        min < 60 -> stringResource(R.string.iptv_manual_recording_length_min, min)
        min % 60 == 0 -> stringResource(R.string.iptv_manual_recording_length_h, min / 60)
        else -> stringResource(R.string.iptv_manual_recording_length_h_min, min / 60, min % 60)
    }
    return stringResource(when (kind) {
        TimesRequest.Kind.PLAY_BETWEEN -> R.string.iptv_times_length
        TimesRequest.Kind.NOW -> R.string.iptv_times_padding_after
        else -> R.string.iptv_times_padding
    }, length)
}
