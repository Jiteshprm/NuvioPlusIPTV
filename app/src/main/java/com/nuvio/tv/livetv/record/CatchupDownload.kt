package com.nuvio.tv.livetv.record

/**
 * A past show being saved from catch-up while the player waits: what was playing held the provider's last free
 * connection, so it was stopped for the download. When it's saved, the recording plays.
 */
data class CatchupDownload(
    val title: String,
    val channelName: String,
    val channelKey: String,
    val startMs: Long,
    val providerName: String,
    /** Recordings that were there before it: an older one of the same show isn't this download. */
    val before: Set<String> = emptySet(),
    val state: State = State.Waiting,
) {
    sealed interface State {
        /** Set, but nothing has come in yet. */
        data object Waiting : State
        data class Running(val recording: LiveTvRecording) : State
        data class Saved(val recordingId: String, val problem: String?) : State
        /** [retryAtMs]: when the scheduler tries again by itself, or null when it doesn't. */
        data class Failed(val problem: String?, val retryAtMs: Long?) : State
        /** Canceled; the connection is being let go. */
        data object Stopping : State
    }

    /** Where it has got to, from the scheduler's and the recorder's lists; null when it's in neither (for a moment, as it starts). */
    fun stateIn(schedules: List<RecordingSchedule>, recordings: List<LiveTvRecording>, nowMs: Long): State? {
        val rec = recordings.filter {
            it.fromCatchup && !it.fromOtherTv && it.id !in before && it.channelKey == channelKey && it.programStartMs == startMs
        }.maxByOrNull { it.startedAtMs }
        when (rec?.status) {
            RecordingStatus.RECORDING -> return State.Running(rec)
            RecordingStatus.DONE -> return State.Saved(rec.id, rec.problem)
            else -> Unit
        }
        val set = scheduledIn(schedules)
        return when {
            // A failed try is taken out of the list and set again for later.
            set != null && (set.attempts > 0 || set.nextTryMs > nowMs + LiveTvRecordingScheduler.QUEUE_WAIT_MS) -> State.Failed(null, set.nextTryMs)
            set != null -> State.Waiting
            rec != null -> State.Failed(rec.problem, null)
            else -> null
        }
    }

    fun scheduledIn(schedules: List<RecordingSchedule>): RecordingSchedule? =
        schedules.firstOrNull { it.channel.key == channelKey && it.listedStartMs == startMs }
}
