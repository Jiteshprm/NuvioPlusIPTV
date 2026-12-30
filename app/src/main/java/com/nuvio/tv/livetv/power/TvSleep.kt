package com.nuvio.tv.livetv.power

import android.content.Context
import android.os.SystemClock
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.model.LiveTvLoadReport
import com.nuvio.tv.livetv.player.LiveTvPlaybackController
import com.nuvio.tv.livetv.record.LiveTvRecorder
import com.nuvio.tv.livetv.web.WebStream
import com.nuvio.tv.livetv.web.WebUse
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface TvSleepEntryPoint {
    fun preferences(): LiveTvPreferences
    fun playback(): LiveTvPlaybackController
    fun recorder(): LiveTvRecorder
}

/** Settings › Live TV › Playback, "Stop when the TV is off": a channel nobody sees isn't left playing for hours. */
object TvSleep {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false

    /** Main thread. */
    fun start(context: Context) {
        if (started) return
        started = true
        TvPower.start(context)
        val entry = EntryPointAccessors.fromApplication(context.applicationContext, TvSleepEntryPoint::class.java)
        scope.launch {
            val playback = entry.playback()
            follow(playback, entry.preferences()) { WebStream.relay.watching > 0 || WebUse.now() || entry.recorder().recordings.value.any { it.isRecording && !it.fromOtherTv } }
        }
    }

    internal suspend fun follow(
        playback: LiveTvPlaybackController, prefs: LiveTvPreferences,
        now: () -> Long = SystemClock::elapsedRealtime, tv: Flow<Boolean?> = TvPower.state.map { it.on },
        /** Someone watches or uses the web page, or something is being recorded. */
        inUse: () -> Boolean,
    ) {
        combine(prefs.settings.map { if (it.stopWhenTvOff) it.tvOffMinutes else 0 }.distinctUntilChanged(), tv.distinctUntilChanged()) { minutes, on -> minutes to on }
            .collectLatest { (minutes, on) ->
                if (on != false) { playback.tvIsOn(); return@collectLatest }
                if (minutes <= 0) return@collectLatest
                val quiet = Quiet(minutes * 60_000L, now())
                while (true) {
                    if (quiet.longEnough(now(), playback.onNow, inUse())) {
                        LiveTvLoadReport.add("The TV has been off for $minutes min: stopped what was playing")
                        playback.stopForTvOff()
                    }
                    delay(LOOK_EVERY_MS)
                }
            }
    }

    private const val LOOK_EVERY_MS = 5_000L

    /** Has something been playing for [forMs] with nobody there to see it? Counted anew whenever something else starts, or it's in use. */
    internal class Quiet(private val forMs: Long, private var sinceMs: Long) {
        private var playing: String? = null
        private var first = true

        fun longEnough(nowMs: Long, plays: String?, inUse: Boolean): Boolean {
            if (plays == null || inUse || (plays != playing && !first)) sinceMs = nowMs
            playing = plays
            first = false
            if (plays == null || nowMs - sinceMs < forMs) return false
            sinceMs = nowMs
            return true
        }
    }
}
