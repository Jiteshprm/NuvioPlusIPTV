package com.nuvio.tv.livetv.record

import com.nuvio.tv.ui.navigation.Screen

/**
 * A recording picked to play (Recordings, the Calendar): Live TV opens full screen and plays it
 * in its own player; Back goes back to the screen it was picked on.
 */
object RecordingLaunch {
    /**
     * [poster]: the one Recordings showed for it, so the play bar shows the same. [live]: not the recording
     * itself but its channel, live.
     */
    data class Request(val recordingId: String, val fromStart: Boolean, val poster: String? = null, val live: Boolean = false)

    @Volatile private var request: Request? = null
    @Volatile private var returnTo: String? = null
    @Volatile private var liveId: String? = null

    fun open(recordingId: String, fromStart: Boolean, returnRoute: String, poster: String? = null) {
        request = Request(recordingId, fromStart, poster)
        returnTo = returnRoute
        liveId = null
    }

    /** The channel of a recording that's running, live; Back comes back to it the same way. */
    fun openLive(recordingId: String, returnRoute: String) {
        request = Request(recordingId, fromStart = false, live = true)
        returnTo = returnRoute
        liveId = recordingId
    }

    /** A recording that began playing in Live TV itself: Back goes to Recordings, as if it was picked there. */
    fun playedHere() {
        RecordingsReturn.picked(openShow = null)
        returnTo = Screen.Recordings.route
        liveId = null
    }

    /** The recording whose channel was opened live, once; null when a recording itself was played. */
    fun takeLive(): String? = liveId.also { liveId = null }

    val waiting: Boolean get() = request != null

    fun take(): Request? = request.also { request = null }

    /** Where Back goes (the screen the recording was picked on), once; null if not from there. */
    fun takeReturn(): String? = returnTo.also { returnTo = null }

    fun clearReturn() { returnTo = null }

    /** Something else is opened: neither the recording that may still wait, nor where Back from one goes, is about that. */
    fun forget() { request = null; returnTo = null; liveId = null }
}

/** The show folder Recordings opens on when a Home row card sends you there (taken once). */
object RecordingsLaunch {
    @Volatile private var showKey: String? = null

    fun openShow(key: String) { showKey = key }

    /** A show is waiting to be opened. */
    val pending: Boolean get() = showKey != null

    fun takeShow(): String? = showKey.also { showKey = null }
}

/**
 * Back from playing a recording: which one was on last (the next episode, when it went on to that), and the
 * show's page it was picked on. Kept outside the Recordings page, which is made anew when it was opened from
 * Live TV (the player takes its place), so what the page remembers itself is gone by then.
 */
internal object RecordingsReturn {
    /** The recording that was playing when the player closed; null when nothing has just come back. */
    @Volatile var recordingId: String? = null
        private set
    /** The show's page that was open when it was picked, or null for the list. */
    @Volatile var showKey: String? = null
        private set

    fun picked(openShow: String?) { recordingId = null; showKey = openShow }

    /** The player closed and [route] is where it goes back to; other pages than Recordings have no use for it. */
    fun closed(lastPlayed: String?, route: String) {
        recordingId = lastPlayed.takeIf { route == Screen.Recordings.route || route == Screen.RecordingsOpened.route }
    }

    fun clear() { recordingId = null; showKey = null }
}

/**
 * What was highlighted in Recordings, so it's selected again when you come back from another menu: the page is made
 * anew each time it's opened. Kept while the app is open.
 */
internal object RecordingsHighlight {
    /** A recording in the Recorded tab: its row (for a show, the show's), or with [episode] the episode itself. */
    data class Recorded(val id: String, val episode: Boolean)

    /** The tab picked, or -1 (the first one that has anything). */
    @Volatile var tab: Int = -1
    @Volatile var recorded: Recorded? = null
    @Volatile var scheduledId: String? = null
    @Volatile var ruleId: String? = null

    fun clear() { tab = -1; recorded = null; scheduledId = null; ruleId = null }
}
