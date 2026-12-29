package com.nuvio.tv.livetv.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import androidx.core.content.ContextCompat
import com.nuvio.tv.livetv.model.LiveTvLoadReport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Whether the TV is on, as far as the HDMI connection tells. Many TVs let go of the connection when they're off, and
 * something between the box and the TV (a sound adapter, a splitter, a receiver) often gives the TV's name while it's
 * on, and its own when it isn't. Where neither happens it's not known, and nothing acts on it.
 */
object TvPower {
    /** What's at the other end of the cable: the name it gives, and its maker's three letters. */
    data class Sink(val name: String, val maker: String) {
        val label: String get() = name.ifBlank { maker }
    }

    /** [on]: null when it's not known. [sinceMs]: since when, by the clock. [tv]: the one taken for the TV. */
    data class State(val on: Boolean? = null, val sinceMs: Long = 0L, val tv: Sink? = null)

    /** Everything seen at the other end so far, and which of them is the TV. */
    data class Known(
        val seen: List<Sink> = emptyList(),
        /** Picked in settings; null: the one from a TV maker. */
        val picked: Sink? = null,
        /** The connection has been gone for a while before: this TV lets go of it when it's off. */
        val letsGo: Boolean = false,
    ) {
        val tv: Sink? get() = picked?.takeIf { it in seen } ?: seen.lastOrNull { it.maker in TV_MAKERS } ?: seen.singleOrNull()?.takeIf { letsGo }

        /** Is the TV on, with [sink] at the other end ([gone]: nothing is)? */
        fun on(sink: Sink?, gone: Boolean): Boolean? = when {
            gone -> false
            // No names on this device: there again is on again.
            sink == null -> if (letsGo && seen.isEmpty()) true else null
            tv == null -> null
            sink != tv -> false
            // It could be saying its name while it's off, too, until something else has been seen.
            seen.size > 1 || letsGo -> true
            else -> null
        }

        fun with(sink: Sink?): Known = if (sink == null || sink in seen) this else copy(seen = (seen + sink).takeLast(MOST_SEEN))

        fun toJson(): JSONObject = JSONObject().put("seen", JSONArray().apply { seen.forEach { put(json(it)) } }).put("picked", picked?.let(::json)).put("letsGo", letsGo)

        companion object {
            private fun json(s: Sink) = JSONObject().put("name", s.name).put("maker", s.maker)
            private fun sink(o: JSONObject) = Sink(o.optString("name"), o.optString("maker"))
            fun fromJson(o: JSONObject): Known = Known(
                seen = o.optJSONArray("seen")?.let { a -> (0 until a.length()).map { sink(a.getJSONObject(it)) } }.orEmpty(),
                picked = o.optJSONObject("picked")?.let(::sink), letsGo = o.optBoolean("letsGo"),
            )
        }
    }

    private const val PREFS = "livetv_tv_power"
    private const val MOST_SEEN = 6
    /** Turning on or off, the connection is gone for a few seconds and may show something else: only what stays counts. */
    private const val SETTLED_MS = 8_000L
    /** LG, Samsung, Sony, Philips, Toshiba, Panasonic, Sharp, Vizio, Hisense, TCL, Xiaomi, Vestel, Loewe. */
    private val TV_MAKERS = setOf("GSM", "SAM", "SNY", "PHL", "TSB", "MEI", "SHP", "VIZ", "HEC", "TCL", "XMI", "VES", "LOE")

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val _known = MutableStateFlow(Known())
    val known: StateFlow<Known> = _known

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var app: Context? = null
    /** The last word of the connection: null when it never said it was there. */
    private var plugged: Boolean? = null
    private val settle = Runnable { settled() }

    /** Main thread. */
    fun start(context: Context) {
        if (app != null) return
        val c = context.applicationContext
        app = c
        val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        runCatching { prefs.getString("known", null)?.let { _known.value = Known.fromJson(JSONObject(it)) } }
        runCatching {
            ContextCompat.registerReceiver(c, object : BroadcastReceiver() {
                override fun onReceive(context: Context, i: Intent) {
                    val there = i.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 0) == 1
                    // A screen without sound says it's not there from the start.
                    if (there || plugged != null) { plugged = there; changed() }
                }
            }, IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        runCatching {
            c.getSystemService(DisplayManager::class.java).registerDisplayListener(object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(id: Int) = changed()
                override fun onDisplayRemoved(id: Int) = changed()
                override fun onDisplayChanged(id: Int) = changed()
            }, main)
        }
        read(first = true)
    }

    private var heard: Pair<Sink?, Boolean?>? = null

    /** Waits until it has stayed the same for a moment. The display also changes for other reasons, which don't count. */
    private fun changed() {
        val now = sink() to plugged
        if (now == heard) return
        heard = now
        main.removeCallbacks(settle)
        main.postDelayed(settle, SETTLED_MS)
    }

    private fun settled() = read(first = false)

    private fun read(first: Boolean) {
        val c = app ?: return
        val sink = sink()
        heard = sink to plugged
        val gone = plugged == false
        val known = _known.value.with(sink.takeUnless { gone }).let { if (gone && !it.letsGo) it.copy(letsGo = true) else it }
        if (known != _known.value) { _known.value = known; save(c) }
        publish(c, known.on(sink, gone), known.tv, first)
    }

    private fun publish(c: Context, on: Boolean?, tv: Sink?, first: Boolean) {
        val before = _state.value
        val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // The app started again: it has been like this since before.
        val since = when {
            first && on != null && prefs.getString("on", null) == on.toString() -> prefs.getLong("since", 0L).takeIf { it > 0 } ?: System.currentTimeMillis()
            !first && before.on == on -> before.sinceMs
            else -> System.currentTimeMillis()
        }
        _state.value = State(on, since, tv)
        if (first || before.on != on) {
            prefs.edit().putString("on", on.toString()).putLong("since", since).apply()
            LiveTvLoadReport.add("TV: ${when (on) { true -> "on"; false -> "off"; null -> "can't tell" }} (${sink()?.label ?: "no name"}${if (plugged == false) ", not connected" else ""}; the TV is ${tv?.label ?: "not known"})")
        }
    }

    /** Which of the ones seen is the TV; null: by its maker. */
    fun pick(sink: Sink?) {
        val c = app ?: return
        _known.value = _known.value.copy(picked = sink)
        save(c)
        main.post { publish(c, _known.value.on(sink(), plugged == false), _known.value.tv, first = false) }
    }

    private fun save(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("known", _known.value.toJson().toString()).apply()

    private fun sink(): Sink? {
        if (Build.VERSION.SDK_INT < 31) return null
        return runCatching {
            app?.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.deviceProductInfo
                ?.let { Sink(it.name.orEmpty().trim(), it.manufacturerPnpId.trim()) }?.takeIf { it.label.isNotBlank() }
        }.getOrNull()
    }
}
