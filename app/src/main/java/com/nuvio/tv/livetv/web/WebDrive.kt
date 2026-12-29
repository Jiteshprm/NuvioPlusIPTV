package com.nuvio.tv.livetv.web

import org.json.JSONObject

/**
 * Whether the hard drive is turning, for the page. Asking a disk that takes root, and it mustn't wake it, so a small
 * script on the box does it (github.com/Jiteshprm/android-usb-disk-sleep) and leaves the answer in a system property
 * every app may read: "asleep 1798575600" or "awake 1798575600", with when it looked. Without it the page has no sign.
 */
internal object WebDrive {
    private const val PROPERTY = "debug.disk-sleep.state"
    private const val FRESH_SEC = 180L

    private val get by lazy {
        runCatching { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java) }.getOrNull()
    }

    fun json(nowMs: Long): JSONObject? = asleep(runCatching { get?.invoke(null, PROPERTY) as? String }.getOrNull(), nowMs)?.let { JSONObject().put("asleep", it) }

    /** Null: not known, or it isn't being looked at any more. */
    fun asleep(text: String?, nowMs: Long): Boolean? {
        val parts = text.orEmpty().trim().split(' ')
        val at = parts.getOrNull(1)?.toLongOrNull() ?: return null
        if (nowMs / 1000 - at !in -FRESH_SEC..FRESH_SEC) return null
        return when (parts[0]) { "asleep" -> true; "awake" -> false; else -> null }
    }
}
