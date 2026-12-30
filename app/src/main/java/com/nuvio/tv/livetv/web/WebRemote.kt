package com.nuvio.tv.livetv.web

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Commands on a rooted box. Asking for them the first time brings up the root app's question on the TV. */
internal object RootShell {
    val available: Boolean by lazy {
        (System.getenv("PATH").orEmpty().split(':') + listOf("/system/xbin", "/system/bin", "/sbin", "/product/bin"))
            .any { it.isNotEmpty() && File(it, "su").exists() }
    }

    fun run(command: String): Boolean = read(command) != null

    fun read(command: String): ByteArray? {
        if (!available) return null
        return runCatching {
            val p = ProcessBuilder("su", "-c", "$command 2>/dev/null").start()
            // A question nobody answers mustn't hold the request for ever.
            val guard = java.util.Timer(true).apply { schedule(object : java.util.TimerTask() { override fun run() = p.destroy() }, 20_000L) }
            val out = try { p.outputStream.close(); p.inputStream.use { it.readBytes() } } finally { guard.cancel() }
            out.takeIf { p.waitFor() == 0 }
        }.getOrNull()
    }
}

/**
 * The remote on the web page. In the app a key goes to the window in front, exactly as the remote's own: down, repeated
 * while it's held, then up, so holding OK opens menus. Android keeps other apps' windows, Home and Power to itself; those
 * need a rooted box.
 */
internal object WebRemote {
    open class Refused(message: String) : Exception(message)

    val KEYS: Map<String, Int> = mapOf(
        "up" to KeyEvent.KEYCODE_DPAD_UP, "down" to KeyEvent.KEYCODE_DPAD_DOWN, "left" to KeyEvent.KEYCODE_DPAD_LEFT, "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
        "ok" to KeyEvent.KEYCODE_DPAD_CENTER, "back" to KeyEvent.KEYCODE_BACK, "home" to KeyEvent.KEYCODE_HOME, "menu" to KeyEvent.KEYCODE_MENU,
        "power" to KeyEvent.KEYCODE_POWER, "info" to KeyEvent.KEYCODE_INFO, "guide" to KeyEvent.KEYCODE_GUIDE, "last" to KeyEvent.KEYCODE_LAST_CHANNEL,
        "volup" to KeyEvent.KEYCODE_VOLUME_UP, "voldown" to KeyEvent.KEYCODE_VOLUME_DOWN, "mute" to KeyEvent.KEYCODE_VOLUME_MUTE,
        "chup" to KeyEvent.KEYCODE_CHANNEL_UP, "chdown" to KeyEvent.KEYCODE_CHANNEL_DOWN,
        "rew" to KeyEvent.KEYCODE_MEDIA_REWIND, "ff" to KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, "playpause" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        "stop" to KeyEvent.KEYCODE_MEDIA_STOP, "record" to KeyEvent.KEYCODE_MEDIA_RECORD,
        "captions" to KeyEvent.KEYCODE_CAPTIONS, "audio" to KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK,
        "red" to KeyEvent.KEYCODE_PROG_RED, "green" to KeyEvent.KEYCODE_PROG_GREEN, "yellow" to KeyEvent.KEYCODE_PROG_YELLOW, "blue" to KeyEvent.KEYCODE_PROG_BLUE,
    ) + (0..9).associate { "$it" to KeyEvent.KEYCODE_0 + it }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private class Held(val code: Int, val window: View, val downAt: Long, val repeating: Job)
    private var held: Held? = null

    /** [action] is "down", "up", or anything else for a short press. Throws [Refused] with why it did nothing. */
    suspend fun press(context: Context, key: String, action: String) {
        val code = KEYS[key] ?: throw Refused("Unknown key")
        when (code) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> {
                if (action != "up") volume(context, code)
                return
            }
            KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_POWER -> {
                if (action == "up") return
                if (code == KeyEvent.KEYCODE_HOME && WebScreen.inFront()) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { throw Refused("The box didn't open its home screen") }
                } else root(code, long = false)
                return
            }
        }
        val inApp = withContext(Dispatchers.Main) {
            when (action) {
                "down" -> down(code)
                "up" -> up(code)
                else -> down(code) && up(code)
            }
        }
        if (inApp) return
        // Another app is on the TV. How long the key was held only shows once it's let go.
        when (action) {
            "down" -> outside = code to SystemClock.uptimeMillis()
            "up" -> outside?.takeIf { it.first == code }?.let { outside = null; root(code, long = SystemClock.uptimeMillis() - it.second > 500) }
            else -> root(code, long = false)
        }
    }

    @Volatile private var outside: Pair<Int, Long>? = null

    private suspend fun root(code: Int, long: Boolean) {
        val ok = withContext(Dispatchers.IO) { RootShell.run("input keyevent ${if (long) "--longpress " else ""}$code") }
        if (!ok) throw Refused(if (RootShell.available) "The box didn't allow it: this key needs root access for the app." else "Only a rooted box lets the app press this key here.")
    }

    private fun volume(context: Context, code: Int) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val change = when (code) { KeyEvent.KEYCODE_VOLUME_UP -> AudioManager.ADJUST_RAISE; KeyEvent.KEYCODE_VOLUME_DOWN -> AudioManager.ADJUST_LOWER; else -> AudioManager.ADJUST_TOGGLE_MUTE }
        runCatching { audio.adjustSuggestedStreamVolume(change, AudioManager.STREAM_MUSIC, AudioManager.FLAG_SHOW_UI) }
            .onFailure { throw Refused("The box didn't change its volume") }
    }

    /** False when no window of the app has the remote. */
    private fun down(code: Int): Boolean {
        held?.let { letGo(it) }
        val window = WebScreen.focused() ?: return false
        val at = SystemClock.uptimeMillis()
        val repeating = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            delay(FIRST_REPEAT_MS)
            var n = 1
            while (n <= MAX_REPEATS) { dispatch(window, KeyEvent.ACTION_DOWN, code, at, n++); delay(REPEAT_MS) }
            // The page went away without letting go.
            held?.let { letGo(it) }
        }
        held = Held(code, window, at, repeating)
        dispatch(window, KeyEvent.ACTION_DOWN, code, at, 0)
        repeating.start()
        return true
    }

    private fun up(code: Int): Boolean {
        val h = held ?: return WebScreen.focused() != null
        if (h.code == code) letGo(h)
        return true
    }

    /** The key goes up where the remote is now: a menu opened by holding it gets the end of the press. */
    private fun letGo(h: Held) {
        held = null
        h.repeating.cancel()
        dispatch(WebScreen.focused() ?: h.window, KeyEvent.ACTION_UP, h.code, h.downAt, 0)
    }

    private fun dispatch(window: View, action: Int, code: Int, downAt: Long, repeat: Int) {
        val target = if (window.isAttachedToWindow) window else WebScreen.focused() ?: return
        val event = KeyEvent(downAt, SystemClock.uptimeMillis(), action, code, repeat, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
            if (action == KeyEvent.ACTION_DOWN && repeat > 0 && SystemClock.uptimeMillis() - downAt >= 500) KeyEvent.FLAG_LONG_PRESS or KeyEvent.FLAG_FROM_SYSTEM else KeyEvent.FLAG_FROM_SYSTEM,
            InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD)
        if (target.dispatchKeyEvent(event)) return
        if (action != KeyEvent.ACTION_DOWN) {
            // From Android 16, Back no longer goes through the windows as a key.
            if (code == KeyEvent.KEYCODE_BACK) runCatching { (target.findFocus() ?: target).findViewTreeOnBackPressedDispatcherOwner()?.onBackPressedDispatcher?.onBackPressed() }
            return
        }
        // Android moves the highlight itself for keys no view wanted.
        val direction = when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP; KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT; KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            else -> return
        }
        val from = target.findFocus() ?: return
        from.focusSearch(direction)?.takeIf { it !== from }?.requestFocus(direction)
    }

    private const val FIRST_REPEAT_MS = 400L
    private const val REPEAT_MS = 50L
    private const val MAX_REPEATS = 200
}
