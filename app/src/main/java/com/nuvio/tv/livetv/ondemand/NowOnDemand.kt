package com.nuvio.tv.livetv.ondemand

import androidx.media3.common.Player
import com.nuvio.tv.ui.screens.player.PlayerMediaInfo

/** The movie or episode in Nuvio's own player, for as long as its screen is open: the web view tells what it is. */
internal object NowOnDemand {
    interface Source {
        /** The link it plays, as it was asked for. */
        val url: String
        val contentId: String?
        val name: String
        val season: Int?
        val episode: Int?
        /** Main thread; null with the other engine, which only has [info]. */
        val player: Player?
        /** Main thread. */
        val info: PlayerMediaInfo
    }

    @Volatile var source: Source? = null
        private set

    fun opened(it: Source) { source = it }

    /** Its screen closed; another one can be open already. */
    fun closed(it: Source) { if (source === it) source = null }
}
