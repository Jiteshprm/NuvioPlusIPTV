package com.nuvio.tv.livetv.record

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.core.util.withAppLocale
import com.nuvio.tv.livetv.data.ProviderConnections
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.player.HlsPieces
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Recording has priority" (Settings > Live TV > Recordings, under Limit connections per provider): a recording that
 * finds the provider's last connection held by what's playing takes it, and the player goes over to the
 * channel being recorded. Off, what's playing keeps it and the recording fails.
 */
object RecordingPriority {
    /** What was on when a recording needed its connection; answered by the Live TV screen that's open. */
    interface Interrupted {
        /** Nothing came of the recording: plays what was on again. */
        fun bringBack()
        /** Goes over to [channel], which has something recorded to watch by now. */
        fun watch(channel: LiveChannel)
        /** A show being saved from catch-up isn't live: shows how far it is, then plays it. */
        fun follow(download: CatchupDownload)
    }

    /** Stops the player and waits until its connection is let go. Set by the player. */
    @Volatile var stopPlayer: (suspend () -> Unit)? = null
    /** Notes what's playing before it stops. Set for the newest Live TV screen; null when none is open. */
    @Volatile var interrupt: (() -> Interrupted?)? = null

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    /**
     * Before a recording on [channel] starts: takes the connection from the player if that's all that's in its
     * way. Null when there's nothing to take, which is always so with the option off, or when it's
     * [alreadyRecording] and needs no other connection.
     */
    suspend fun makeRoom(channel: LiveChannel, alreadyRecording: () -> Boolean = { false }): Room? {
        if (!ProviderConnections.playerInTheWay(channel.sourceId) || alreadyRecording()) return null
        return withContext(Dispatchers.Main.immediate) {
            val stop = stopPlayer ?: return@withContext null
            val was = interrupt?.invoke()
            stop()
            Room(channel, was)
        }
    }

    class Room(private val channel: LiveChannel, private val was: Interrupted?) {
        /** Accounts with one connection can refuse a new one while the old is still closing. */
        val delayMs: Long get() = 1_500L

        /** It started (or didn't): the player goes over to it once there's something to watch. */
        fun recording(context: Context, recorder: LiveTvRecorder, recording: LiveTvRecording) {
            scope.launch {
                fun now() = recorder.recordings.value.firstOrNull { it.id == recording.id }
                if (recording.isRecording) {
                    LiveTvNotice.show(context.withAppLocale().getString(R.string.iptv_recording_priority_switching, recording.title, channel.name))
                    val playlist = recorder.playlistFile(recording)
                    var waited = 0L
                    while (waited < WAIT_MS && now()?.isRecording == true && HlsPieces.savedSec(playlist) < ENOUGH_SEC) { delay(250); waited += 250 }
                }
                // Still trying to connect counts as recording: the channel is where it will show.
                if (recording.isRecording && now()?.isRecording == true) was?.watch(channel) else was?.bringBack()
            }
        }

        fun saving(download: CatchupDownload) { scope.launch { was?.follow(download) } }

        /** It never got as far as a recording. */
        fun giveBack() { scope.launch { was?.bringBack() } }
    }

    /** Enough saved to start watching without running dry straight away. */
    private const val ENOUGH_SEC = 10.0
    private const val WAIT_MS = 40_000L
}
