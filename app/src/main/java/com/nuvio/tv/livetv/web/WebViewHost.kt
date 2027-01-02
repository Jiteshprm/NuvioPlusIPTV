package com.nuvio.tv.livetv.web

import com.nuvio.tv.livetv.inAppLanguage
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.nuvio.tv.R
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.model.LiveTvLoadReport
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface WebViewEntryPoint {
    fun preferences(): LiveTvPreferences
    fun webLiveTv(): WebLiveTv
    fun webRecordings(): WebRecordings
    fun webSports(): WebSports
    fun webOnDemand(): WebOnDemand
    fun webGuide(): WebGuide
}

/** Opens and closes the web view's server as Settings › Live TV › WebView says. */
object WebViewHost {
    sealed interface Status {
        data object Off : Status
        /** Open; the addresses to type in a browser. */
        data class On(val addresses: List<String>) : Status
        /** The address or port can't be used right now; tried again by itself. */
        data class Failed(val reason: String) : Status
    }

    private const val TAG = "WebViewHost"
    const val ANY = "0.0.0.0"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow<Status>(Status.Off)
    val status: StateFlow<Status> = _status
    @Volatile private var started = false

    /** On: the app stays running when it's closed, so the page keeps working. */
    @Volatile var wanted = false
        private set

    @Synchronized fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        // The page says whether the TV is on.
        android.os.Handler(android.os.Looper.getMainLooper()).post { com.nuvio.tv.livetv.power.TvPower.start(app) }
        val entry = EntryPointAccessors.fromApplication(app, WebViewEntryPoint::class.java)
        scope.launch {
            entry.preferences().settings.map { Wanted(it.webView, it.webViewHost, it.webViewPort, it.webViewHttpsPort, it.webViewSecurity) }.distinctUntilChanged().collectLatest { w ->
                val on = w.on
                wanted = on
                WebStream.on = on
                if (!on) { _status.value = Status.Off; WebViewService.stop(app); return@collectLatest }
                WebViewService.start(app)
                serve(app, w, entry)
            }
        }
    }

    private data class Wanted(val on: Boolean, val host: String, val http: Int, val https: Int, val security: String)

    const val HTTP = "http"
    const val HTTPS = "https"
    const val BOTH = "both"

    /** The ports that are open with [security]. Both can't be on one: the settings don't let them, and here https moves on. */
    internal fun doors(http: Int, https: Int, security: String): WebViewServer.Doors = when (security) {
        HTTPS -> WebViewServer.Doors(https = https)
        BOTH -> WebViewServer.Doors(http = http, https = if (https != http) https else after(http))
        else -> WebViewServer.Doors(http = http)
    }

    /** The port next to [port]: https is there until it's given one of its own. */
    internal fun after(port: Int): Int = if (port < 65_535) port + 1 else port - 1

    private suspend fun serve(app: Context, w: Wanted, entry: WebViewEntryPoint) {
        val doors = doors(w.http, w.https, w.security)
        val certificate by lazy { WebCertificate(java.io.File(app.noBackupFilesDir, "webview"), app.getString(R.string.app_name)) }
        while (true) {
            val servers = ArrayList<WebViewServer>()
            try {
                val at = addresses(w.host)
                val issuer = if (doors.https != null) ({ certificate.issuer().encoded }) else null
                doors.http?.let { servers += WebViewServer(app, w.host, it, entry.webLiveTv(), entry.webRecordings(), entry.webSports(), entry.webOnDemand(), entry.webGuide(), doors, issuer) }
                val shown = doors.https?.let { port ->
                    val (sockets, mine) = certificate.open(at)
                    servers += WebViewServer(app, w.host, port, entry.webLiveTv(), entry.webRecordings(), entry.webSports(), entry.webOnDemand(), entry.webGuide(), doors, issuer, sockets)
                    mine
                }
                servers.forEach { it.start(READ_TIMEOUT_MS, true) }
                LiveTvLoadReport.add("Web view: open on ${w.host}, $doors")
                // The box's addresses come and go with its network; https needs a certificate with those it has now.
                while (servers.all { it.isAlive }) {
                    val now = addresses(w.host)
                    if (shown != null && !certificate.fits(shown, now)) break
                    _status.value = Status.On(now.flatMap { a -> listOfNotNull(doors.http?.let { "http://$a:$it" }, doors.https?.let { "https://$a:$it" }) })
                    delay(10_000)
                }
                if (servers.all { it.isAlive }) { servers.forEach { it.stop() }; continue }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "Couldn't open ${w.host}, $doors", e)
                _status.value = Status.Failed(e.message ?: e.javaClass.simpleName)
            } finally { servers.forEach { runCatching { it.stop() } } }
            delay(RETRY_MS)
        }
    }

    /** Where the page is found when the server is open on [host]. */
    fun addresses(host: String): List<String> = if (host != ANY) listOf(host) else interfaces().map { it.second }.ifEmpty { listOf("127.0.0.1") }

    /** This box's network connections: their name and address. */
    fun interfaces(): List<Pair<String, String>> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { n -> n.inetAddresses.toList().filterIsInstance<Inet4Address>().mapNotNull { a -> a.hostAddress?.let { n.name to it } } }
    }.getOrDefault(emptyList())

    private const val READ_TIMEOUT_MS = 30_000
    private const val RETRY_MS = 15_000L
}

/** Keeps the app running for the web view while another app is on the TV (Android shows a small notification for it). */
class WebViewService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, inAppLanguage().getString(R.string.web_view_title), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false); setSound(null, null) }
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(inAppLanguage().getString(R.string.app_name)).setContentText(inAppLanguage().getString(R.string.web_view_notification))
            .setSmallIcon(android.R.drawable.ic_menu_view).setOngoing(true).setPriority(NotificationCompat.PRIORITY_LOW).build()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(NOTIFICATION, notification)
        } catch (e: Exception) {
            // Not allowed right now: the page works while the app is open.
            Log.w("WebViewService", "startForeground not allowed: ${e.message}")
            stopSelf()
        }
        // Android closed the app and brought this back: the server opens again.
        WebViewHost.start(applicationContext)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "livetv_webview"
        private const val NOTIFICATION = 7342

        internal fun start(context: Context) {
            runCatching {
                val intent = Intent(context, WebViewService::class.java)
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            }.onFailure { Log.w("WebViewService", "Couldn't start: $it") }
        }

        internal fun stop(context: Context) { runCatching { context.stopService(Intent(context, WebViewService::class.java)) } }
    }
}
