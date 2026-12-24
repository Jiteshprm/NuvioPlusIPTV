package com.nuvio.tv.livetv.ui

/**
 * The channel Live TV was on when you left it for another menu (Recordings, settings…), so it's selected again when
 * you come back. Kept while the app is open.
 */
internal data class LiveTvHighlight(
    val profile: Int,
    val key: String,
    /** The group it was highlighted in; null for a channel watched full screen (its own group is looked up). */
    val group: String?,
) {
    /** Only for the same profile, and in the list only while that's still the group on screen. */
    fun valid(activeProfile: Int, currentGroup: String?): Boolean =
        profile == activeProfile && (group == null || group == currentGroup)
}
