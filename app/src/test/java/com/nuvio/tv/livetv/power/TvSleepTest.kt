package com.nuvio.tv.livetv.power

import android.content.Context
import android.content.SharedPreferences
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.model.LiveTvSettings
import com.nuvio.tv.livetv.player.LiveTvPlaybackController
import com.nuvio.vpn.android.VpnPlaybackProtection
import io.mockk.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** "Stop when the TV is off". */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class TvSleepTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val temporary = TemporaryFolder()
    private val settings = MutableStateFlow(LiveTvSettings(stopWhenTvOff = true, tvOffMinutes = 15))
    private val tv = MutableStateFlow<Boolean?>(true)
    private var inUse = false
    private var on: String? = "a"
    private var stops = 0
    private val playback = mockk<LiveTvPlaybackController>(relaxed = true) { every { onNow } answers { on }; every { stopForTvOff() } answers { stops++; on = null } }

    private fun following(test: TestScope.() -> Unit) = runTest {
        val job = backgroundScope.launch { TvSleep.follow(playback, mockk<LiveTvPreferences> { every { settings } returns this@TvSleepTest.settings }, { currentTime }, tv) { inUse } }
        runCurrent(); test(); job.cancel()
    }
    private fun TestScope.wait(minutes: Double) { advanceTimeBy((minutes * 60_000).toLong()); runCurrent() }

    @Test fun `it stops after the time set, once`() = following {
        wait(60.0); assertEquals("The TV is on", 0, stops)
        tv.value = false; wait(14.8); assertEquals(0, stops)
        wait(0.4); assertEquals(1, stops); wait(60.0); assertEquals(1, stops)
        verify(atLeast = 1) { playback.tvIsOn() }
        // Started again from the web page, and nobody watches.
        on = "b"; wait(14.8); assertEquals(1, stops); wait(0.4); assertEquals(2, stops)
    }

    @Test fun `off for a moment, or not known, isn't off`() = following {
        tv.value = false; wait(14.0); tv.value = true; wait(1.0); tv.value = false; wait(14.0); assertEquals(0, stops)
        tv.value = null; wait(60.0); assertEquals(0, stops)
    }

    @Test fun `a recording, or someone at the web page, keeps it on, and the time starts after that`() = following {
        inUse = true; tv.value = false; wait(90.0); assertEquals(0, stops)
        inUse = false; wait(14.8); assertEquals(0, stops); wait(0.4); assertEquals(1, stops)
    }

    @Test fun `another channel starts the time again`() = following {
        tv.value = false; wait(10.0); on = "b"; wait(10.0); assertEquals(0, stops); wait(5.2); assertEquals(1, stops)
    }

    @Test fun `it can be off, and the time changed`() = following {
        settings.value = LiveTvSettings(); tv.value = false; wait(90.0); assertEquals("Off unless turned on", 0, stops)
        settings.value = LiveTvSettings(stopWhenTvOff = true, tvOffMinutes = 5); wait(4.8); assertEquals(0, stops); wait(0.4); assertEquals(1, stops)
    }

    @Test fun `the player stops as it does for the sleep timer, until something plays or the TV is on`() = runTest {
        mockkStatic(VpnPlaybackProtection::class); every { VpnPlaybackProtection.observeSettings(any()) } returns AutoCloseable { }
        val context = mockk<Context>(relaxed = true) {
            every { cacheDir } returns temporary.root; every { applicationContext } returns this
            every { getSharedPreferences(any(), any()) } returns mockk<SharedPreferences>(relaxed = true)
        }
        val c = LiveTvPlaybackController(context, mockk(relaxed = true))
        fun get(o: Any, name: String): Any = o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o)!!
        fun set(name: String, value: Any?) = c.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(c, value)
        try {
            set("_player", mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true))
            val channel = LiveChannel("c", "s", "S", "TLC", null, null, null, "g", "G", 1, "http://tv.test/1.ts")
            assertNull(c.onNow); c.play(channel); assertEquals("c\nnull", c.onNow)
            val fired = c.sleepFired.value
            c.stopForTvOff(); assertTrue(c.asleep); assertNull(c.onNow); assertNull(c.state.value.channelKey); assertEquals(fired + 1, c.sleepFired.value)
            c.play(channel); assertFalse(c.asleep)
            c.stopForTvOff(); c.tvIsOn(); assertFalse(c.asleep)
            c.multiviewOpen = true; assertEquals("multiview", c.onNow)
        } finally {
            c.releaseNow(); listOf(c, get(c, "timeshift"), get(c, "replayCache")).forEach { (get(it, "scope") as CoroutineScope).cancel() }
            unmockkStatic(VpnPlaybackProtection::class)
        }
    }
}
