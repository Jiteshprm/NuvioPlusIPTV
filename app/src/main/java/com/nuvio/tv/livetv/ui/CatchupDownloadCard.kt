package com.nuvio.tv.livetv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.tv.R
import com.nuvio.tv.livetv.record.CatchupDownload
import com.nuvio.tv.livetv.record.RecordingStorage
import com.nuvio.tv.livetv.record.durationLabel
import com.nuvio.tv.livetv.record.recordingProgress
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

/**
 * In the middle of the screen while a past show is saved with the player stopped: how far it is. Back carries on
 * without it ([onBackground]); [onClose]: after a failure, back to what was playing.
 */
@Composable
internal fun CatchupDownloadCard(
    download: CatchupDownload,
    use24h: Boolean,
    onBackground: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val state = download.state
    val failed = state is CatchupDownload.State.Failed
    val stopping = state is CatchupDownload.State.Stopping
    val rec = (state as? CatchupDownload.State.Running)?.recording
    val first = remember(failed) { FocusRequester() }
    LiveDialog(onDismiss = { if (failed) onClose() else if (!stopping) onBackground() }, width = 560.dp) {
        LiveText(
            stringResource(if (failed) R.string.iptv_catchup_download_failed else R.string.iptv_catchup_download_title),
            size = 14.sp, color = NuvioTheme.colors.TextSecondary
        )
        LiveText(download.title, size = 22.sp, weight = FontWeight.Bold, maxLines = 2)
        LiveText(download.channelName, size = 14.sp, color = NuvioTheme.colors.TextSecondary)
        Spacer(Modifier.height(16.dp))
        if (state is CatchupDownload.State.Failed) {
            LiveText(
                state.retryAtMs?.let { stringResource(R.string.iptv_catchup_download_retry, formatClock(it, use24h)) }
                    ?: state.problem ?: stringResource(R.string.iptv_catchup_download_no_reason),
                size = 15.sp, maxLines = 4
            )
        } else {
            val fraction = if (stopping) 0f else rec?.let { recordingProgress(it, 0L) } ?: 0f
            Box(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.18f)).testTag("catchup-progress")) {
                Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(NuvioTheme.colors.Secondary))
            }
            Spacer(Modifier.height(8.dp))
            LiveText(
                when {
                    stopping -> stringResource(R.string.iptv_catchup_download_stopping)
                    rec == null || rec.durationSec <= 0.0 -> stringResource(R.string.iptv_catchup_download_connecting)
                    else -> listOf("${(fraction * 100).toInt()}%", durationLabel(context, rec.durationSec), RecordingStorage.sizeLabel(rec.sizeBytes)).joinToString(" · ")
                },
                size = 16.sp, weight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(10.dp))
            LiveText(stringResource(R.string.iptv_catchup_download_why, download.providerName), size = 13.sp, color = NuvioTheme.colors.TextSecondary, maxLines = 4)
        }
        Spacer(Modifier.height(16.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (failed) MenuItem(stringResource(R.string.action_close), Modifier.focusRequester(first), onClick = onClose)
            else {
                MenuItem(stringResource(R.string.iptv_catchup_download_background), Modifier.focusRequester(first)) { if (!stopping) onBackground() }
                MenuItem(stringResource(R.string.livetv_backups_cancel_recording)) { if (!stopping) onCancel() }
            }
        }
    }
    LaunchedEffect(failed) { delay(80); runCatching { first.requestFocus() } }
}
