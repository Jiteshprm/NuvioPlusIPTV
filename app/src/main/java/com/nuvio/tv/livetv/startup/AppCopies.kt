package com.nuvio.tv.livetv.startup

import android.content.ContentResolver
import android.os.SystemClock
import com.nuvio.tv.MainActivity
import java.lang.ref.WeakReference

/** The copies of something that are open, oldest first. [alive]: whether one can still be used. */
internal class OpenCopies<T : Any>(private val alive: (T) -> Boolean) {
    private val copies = ArrayList<WeakReference<T>>()

    @Synchronized fun add(copy: T) { remove(copy); copies += WeakReference(copy) }

    @Synchronized fun remove(copy: T) { copies.removeAll { ref -> ref.get().let { it == null || it === copy } } }

    /** The one opened last, leaving out [but]. */
    @Synchronized fun newest(but: T? = null): T? = copies.asReversed().firstNotNullOfOrNull { ref -> ref.get()?.takeIf { it !== but && alive(it) } }
}

/**
 * The app's screen on the TV. Each icon in the launcher is a class of its own, so a link that names
 * [MainActivity] (the web page's, or a home screen row's) isn't taken for the screen that is there already:
 * Android put a second app on top of the first, with its own guide and player.
 */
internal object AppCopies {
    val open = OpenCopies<MainActivity> { !it.isFinishing && !it.isDestroyed }

    /**
     * The screen that [new] was opened on top of, to be given what it was opened with; null when [new] is the only one.
     * Not for a file, which only the screen it was opened with may read, nor one Android makes again after a change.
     */
    fun under(new: MainActivity, restored: Boolean): MainActivity? =
        if (restored || new.isTaskRoot || new.intent?.data?.scheme == ContentResolver.SCHEME_CONTENT) null
        else open.newest(but = new)?.takeIf { it.taskId == new.taskId }
}

/**
 * A Live TV link the app was opened with, until what it points at is on. The app's own start (the last channel, in full
 * screen or in the preview) leaves the TV to it: both began at once, and the last channel took the picked one's place.
 */
internal object OpeningLink {
    private const val LINK = "nuvio://livetv/"
    private const val SETTLE_MS = 1_500L
    @Volatile private var waiting: String? = null
    @Volatile private var openedAt: Long? = null

    /** The app opens anew, with [url] or without any. */
    fun startOver(url: String?) { waiting = null; openedAt = null; asked(url) }

    fun asked(url: String?) { if (url != null && url.length > LINK.length && url.startsWith(LINK)) waiting = url }

    /** [url] is open. Its page is still taking the first one's place for a moment. */
    fun opened(url: String, now: Long = SystemClock.uptimeMillis()) {
        if (waiting != url) return
        openedAt = now
        waiting = null
    }

    fun inProgress(now: Long = SystemClock.uptimeMillis()): Boolean = waiting != null || openedAt?.let { now - it < SETTLE_MS } == true
}
