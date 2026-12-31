package com.nuvio.tv.livetv.web

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** The app's own windows: whether it's on the TV, and a picture of what it shows. */
internal object WebScreen {
    private const val WIDTH = 1280
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** Every window of the app, the lowest first (its page, then dialogs over it). Main thread. */
    fun windows(): List<View> = runCatching {
        if (Build.VERSION.SDK_INT >= 29) android.view.inspector.WindowInspector.getGlobalWindowViews()
        else {
            val type = Class.forName("android.view.WindowManagerGlobal")
            val all = type.getMethod("getInstance").invoke(null)
            @Suppress("UNCHECKED_CAST")
            (type.getDeclaredField("mViews").apply { isAccessible = true }.get(all) as List<View>).toList()
        }
    }.getOrDefault(emptyList()).filter { it.isAttachedToWindow && (it.windowVisibility == View.VISIBLE || it.hasWindowFocus()) && it.visibility == View.VISIBLE }

    /** The window the remote's keys go to; null when another app is on the TV. Main thread. */
    fun focused(): View? = windows().lastOrNull { it.hasWindowFocus() }

    suspend fun inFront(): Boolean = withContext(Dispatchers.Main) { focused() != null }

    /** A JPEG of the TV, or null when it can't be taken (another app is on it, and the box isn't rooted). */
    suspend fun picture(context: Context): ByteArray? {
        if (!inFront()) return withContext(Dispatchers.IO) { RootShell.read("screencap -p")?.let(::toJpeg) }
        val shot = withContext(Dispatchers.Main) { compose(context) } ?: return null
        return withContext(Dispatchers.Default) { jpeg(shot) }
    }

    private fun jpeg(b: Bitmap): ByteArray = ByteArrayOutputStream(200 * 1024).also { b.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()

    private fun toJpeg(png: ByteArray): ByteArray? =
        BitmapFactory.decodeByteArray(png, 0, png.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565; inSampleSize = 1 })?.let(::jpeg)

    private suspend fun compose(context: Context): Bitmap? {
        val windows = windows()
        val page = windows.maxByOrNull { it.width.toLong() * it.height } ?: return null
        if (page.width < 2 || page.height < 2) return null
        val scale = WIDTH.toFloat() / page.width
        val out = Bitmap.createBitmap(WIDTH, (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)
        val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
        for (w in windows) {
            (w.layoutParams as? WindowManager.LayoutParams)?.let { lp ->
                if (lp.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0) canvas.drawColor(Color.argb((lp.dimAmount * 255).toInt().coerceIn(0, 255), 0, 0, 0))
            }
            val videos = surfaces(w)
            for (v in videos) {
                val copy = copyOf(v)
                val local = WebStream.local
                val at = local?.positionMs?.invoke() ?: 0L
                val picture = copy ?: withContext(Dispatchers.IO) {
                    withTimeoutOrNull(6_000) { if (local != null) WebStream.still(local.playlist, at, WIDTH, WIDTH * 9 / 16) else WebStream.still(context, WIDTH, WIDTH * 9 / 16) }
                } ?: continue
                canvas.drawBitmap(picture, null, fitted(picture, place(v, scale), keepShape = copy == null), smooth)
            }
            val face = copyOf(w, scale) ?: continue
            if (videos.isNotEmpty()) seeThrough(face)
            canvas.drawBitmap(face, null, place(w, scale), smooth)
        }
        return out
    }

    private fun place(v: View, scale: Float): RectF {
        val at = IntArray(2).also(v::getLocationOnScreen)
        // Drawn smaller than it's laid out, as Live TV's preview is.
        var x = 1f; var y = 1f; var up: View? = v
        while (up != null) { x *= up.scaleX; y *= up.scaleY; up = up.parent as? View }
        return RectF(at[0] * scale, at[1] * scale, (at[0] + v.width * x) * scale, (at[1] + v.height * y) * scale)
    }

    private fun fitted(b: Bitmap, into: RectF, keepShape: Boolean): RectF {
        if (!keepShape) return into
        val k = minOf(into.width() / b.width, into.height() / b.height)
        val w = b.width * k / 2
        val h = b.height * k / 2
        return RectF(into.centerX() - w, into.centerY() - h, into.centerX() + w, into.centerY() + h)
    }

    /** The video's place in the page is a hole; where the copy came back without one, it's plain black there. */
    private fun seeThrough(b: Bitmap) {
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        if (px.any { it ushr 24 != 0xFF }) return
        for (i in px.indices) if (px[i] == Color.BLACK) px[i] = 0
        b.setPixels(px, 0, b.width, 0, 0, b.width, b.height)
    }

    private fun surfaces(v: View): List<SurfaceView> = when {
        v.visibility != View.VISIBLE -> emptyList()
        v is SurfaceView -> if (v.width > 1 && v.height > 1 && v.holder.surface.isValid) listOf(v) else emptyList()
        v is ViewGroup -> (0 until v.childCount).flatMap { surfaces(v.getChildAt(it)) }
        else -> emptyList()
    }

    /** What a video is showing, or null where the TV's chip keeps it to itself (it comes back all one colour). */
    private suspend fun copyOf(v: SurfaceView): Bitmap? {
        if (Build.VERSION.SDK_INT < 24) return null
        val b = Bitmap.createBitmap(WIDTH, (WIDTH.toLong() * v.height / v.width).toInt().coerceIn(1, WIDTH), Bitmap.Config.ARGB_8888)
        if (!copied { done -> PixelCopy.request(v, b, done, main) }) return null
        val small = Bitmap.createScaledBitmap(b, 32, 18, true)
        val px = IntArray(32 * 18).also { small.getPixels(it, 0, 32, 0, 0, 32, 18) }
        return b.takeIf { px.any { it != px[0] } }
    }

    /** What a window shows over its videos. */
    private suspend fun copyOf(window: View, scale: Float): Bitmap? {
        val w = (window.width * scale).toInt()
        val h = (window.height * scale).toInt()
        if (w < 1 || h < 1) return null
        if (Build.VERSION.SDK_INT >= 34) {
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val ok = withTimeoutOrNull(COPY_MS) {
                suspendCancellableCoroutine<Boolean> { c ->
                    runCatching {
                        PixelCopy.request(PixelCopy.Request.Builder.ofWindow(window).setDestinationBitmap(b).build(), { main.post(it) }) { r ->
                            if (c.isActive) c.resume(r.status == PixelCopy.SUCCESS)
                        }
                    }.onFailure { if (c.isActive) c.resume(false) }
                }
            }
            if (ok == true) return b
        } else if (Build.VERSION.SDK_INT >= 26) {
            val activity = activityOf(window)
            if (activity != null && activity.window.peekDecorView() === window) {
                val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                if (copied { done -> PixelCopy.request(activity.window, b, done, main) }) return b
            }
        }
        // Drawn again by hand; pictures kept in the graphics chip can't be, and then there's no copy.
        return runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b -> window.draw(Canvas(b).apply { scale(scale, scale) }) } }.getOrNull()
    }

    private suspend fun copied(ask: (PixelCopy.OnPixelCopyFinishedListener) -> Unit): Boolean = withTimeoutOrNull(COPY_MS) {
        suspendCancellableCoroutine<Boolean> { c ->
            runCatching { ask(PixelCopy.OnPixelCopyFinishedListener { r -> if (c.isActive) c.resume(r == PixelCopy.SUCCESS) }) }
                .onFailure { if (c.isActive) c.resume(false) }
        }
    } == true

    private fun activityOf(window: View): Activity? {
        var c: Context? = (window as? ViewGroup)?.getChildAt(0)?.context ?: window.context
        while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
        return null
    }

    private const val COPY_MS = 1_500L
}
