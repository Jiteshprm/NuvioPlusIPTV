package com.nuvio.tv.livetv.ui

import android.content.Context
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.navigation.NavController
import com.nuvio.tv.livetv.sports.SportsEntryPoint
import com.nuvio.tv.livetv.sports.SportsLaunch
import com.nuvio.tv.livetv.sports.openLiveTvFullscreen
import com.nuvio.tv.ui.navigation.Screen
import dagger.hilt.android.EntryPointAccessors

/**
 * Play / Pause in the side menu: full screen on the channel that's playing, as in the guide. Nothing there took it, so
 * Android gave it to the player, which paused. True when it's taken; false with nothing playing.
 */
internal fun playPauseToFullscreen(event: KeyEvent, context: Context, navController: NavController, route: String?): Boolean {
    if (event.key != Key.MediaPlayPause && event.key != Key.MediaPlay) return false
    val playback = runCatching { EntryPointAccessors.fromApplication(context.applicationContext, SportsEntryPoint::class.java).sportsPlayback() }.getOrNull() ?: return false
    val channel = playback.state.value.channelKey ?: return false
    if (event.type != KeyEventType.KeyDown || event.nativeKeyEvent.repeatCount > 0) return true
    if (route == Screen.LiveTv.route) LiveTvFullscreen.request()
    else {
        // Back from full screen goes back to Sports, as when it's opened from the page itself.
        if (route == Screen.Sports.route) SportsLaunch.openedFromSports(SportsLaunch.pickedGame(channel))
        openLiveTvFullscreen(navController)
    }
    return true
}
