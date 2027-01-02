package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.inAppLanguage
import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.livetv.model.PlaylistAccount
import com.nuvio.tv.livetv.model.PlaylistSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Counts the provider connections this TV is using right now (the channel playing, each
 * recording, each Multiview pane), per provider account, and refuses a new one once the
 * account's limit is reached, instead of letting the provider cut one of the others off.
 *
 *  - Playlists that are the same login (one imported as Xtream and as M3U, say) share one count.
 *  - The limit is the provider's own (Xtream `max_connections`) when it reports one, otherwise
 *    the number set on the playlist ([PlaylistSource.maxConnections]). No limit known: no check.
 *  - Each user of a connection holds it under a token. Holding again with the same token (a
 *    channel change, a reconnect) moves it rather than counting it twice.
 *  - Only this TV's connections are counted: other devices on the same account aren't seen.
 *  - Nothing is refused unless [enforce] is on (Settings → Live TV → Recordings, off by default):
 *    off, connections are still counted (for the providers menu) but everything opens as before.
 */
object ProviderConnections {

    /** A connection in use: which playlist, and what for ("Watching BBC One", worked out only when shown). */
    class Use(val sourceId: String, val label: () -> String)

    /** [fromProvider]: the provider reported it (Xtream); otherwise set by hand on the playlist. */
    data class Limit(val max: Int, val fromProvider: Boolean)

    /** Why a new connection was refused. */
    data class Denied(val providerName: String, val inUse: Int, val max: Int, val uses: List<String>)

    private val uses = LinkedHashMap<String, Use>()
    /** Playlist id → the account it belongs to (playlists with the same login share one). */
    @Volatile private var accountOf: Map<String, Any> = emptyMap()
    @Volatile private var limits: Map<Any, Limit> = emptyMap()
    @Volatile private var names: Map<Any, String> = emptyMap()

    private val _version = MutableStateFlow(0L)
    /** Changes whenever a connection is held or let go, or the limits change (for screens showing counts). */
    val version: StateFlow<Long> = _version.asStateFlow()

    /** What let go of a connection: on which account, and when. One for each token and account, so a channel change counts once. */
    private val letGo = HashMap<Pair<String, Any>, Long>()
    @androidx.annotation.VisibleForTesting
    internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    private fun noteLetGo(token: String, use: Use) {
        val now = clock()
        letGo.values.removeAll { now - it >= COUNTED_AFTER_MS }
        letGo[token to accountKey(use.sourceId)] = now
    }

    /** How many connections of [sourceId]'s account this TV has let go of so lately that the provider may still count them. */
    @Synchronized
    fun justLetGo(sourceId: String): Int {
        val key = accountKey(sourceId)
        val now = clock()
        return letGo.count { (who, at) -> who.second == key && now - at < COUNTED_AFTER_MS }
    }

    private val following = AtomicBoolean(false)

    /** Settings: refuse new connections at the limit. Off: count only, refuse nothing. */
    @Volatile var enforce: Boolean = false
        set(value) { if (field != value) { field = value; _version.value++ } }

    /** Settings: a recording may take the last connection from what's playing (only while [enforce] is on). */
    @Volatile var recordingFirst: Boolean = false

    /** Keeps the playlists and their limits up to date (once per process; later calls do nothing). */
    fun follow(prefs: LiveTvPreferences, scope: CoroutineScope) {
        if (!following.compareAndSet(false, true)) return
        scope.launch {
            combine(prefs.playlists, prefs.playlistAccounts) { p, a -> p to a }.collect { (p, a) -> configure(p, a) }
        }
        scope.launch { prefs.settings.collect { enforce = it.limitProviderConnections; recordingFirst = it.recordingPriority } }
    }

    /** Works out which playlists share an account, and each account's limit. */
    @Synchronized
    fun configure(playlists: List<PlaylistSource>, accounts: Map<String, PlaylistAccount>) {
        val owner = HashMap<String, Any>()
        val limit = HashMap<Any, Limit>()
        val name = HashMap<Any, String>()
        for (p in playlists) {
            val key: Any = p.playlistAccountKey() ?: "source:${p.id}"
            owner[p.id] = key
            name.putIfAbsent(key, p.name)
            val reported = accounts[p.id]?.maxConnections?.takeIf { it > 0 }
            val candidate = when {
                reported != null -> Limit(reported, fromProvider = true)
                p.maxConnections > 0 -> Limit(p.maxConnections, fromProvider = false)
                else -> null
            } ?: continue
            val current = limit[key]
            // The provider's own number wins over a hand-set one; otherwise the lowest.
            limit[key] = when {
                current == null -> candidate
                current.fromProvider != candidate.fromProvider -> if (candidate.fromProvider) candidate else current
                else -> if (candidate.max < current.max) candidate else current
            }
        }
        accountOf = owner
        limits = limit
        names = name
        _version.value++
    }

    private fun accountKey(sourceId: String): Any = accountOf[sourceId] ?: "source:$sourceId"

    /** The limit for [sourceId]'s account, or null when none is known. */
    fun limitFor(sourceId: String?): Limit? = sourceId?.let { limits[accountKey(it)] }

    /** How many connections this TV is using on [sourceId]'s account. */
    @Synchronized
    fun inUse(sourceId: String?): Int {
        val key = sourceId?.let(::accountKey) ?: return 0
        return uses.values.count { accountKey(it.sourceId) == key }
    }

    /**
     * Would [token] be allowed a connection on [sourceId] (not counting what [token] already holds)?
     * Null when yes. [without]: as if that one had let go of its connection.
     */
    @Synchronized
    fun check(token: String, sourceId: String?, without: String? = null): Denied? {
        if (sourceId == null || !enforce) return null
        return full(token, sourceId, without)
    }

    /** The account of [sourceId] has none left on this TV, whether or not anything here is refused for it ([enforce]). */
    @Synchronized
    fun busy(sourceId: String): Denied? = full("", sourceId, null)

    /** What this TV uses [sourceId]'s account for right now. */
    @Synchronized
    fun usesOf(sourceId: String): List<String> {
        val key = accountKey(sourceId)
        return uses.values.filter { accountKey(it.sourceId) == key }.map { runCatching { it.label() }.getOrDefault("") }.filter { it.isNotBlank() }
    }

    private fun full(token: String, sourceId: String, without: String?): Denied? {
        val key = accountKey(sourceId)
        val limit = limits[key] ?: return null
        val others = uses.filter { (t, u) -> t != token && t != without && accountKey(u.sourceId) == key }
        if (others.size < limit.max) return null
        return Denied(names[key] ?: sourceId, others.size, limit.max, others.values.map { runCatching { it.label() }.getOrDefault("") })
    }

    /**
     * True when a recording has priority and the only thing keeping one on [sourceId] from starting is what's
     * playing: with the player's connection let go, there's one free.
     */
    @Synchronized
    fun playerInTheWay(sourceId: String?): Boolean {
        val next = recordingToken("next")
        return recordingFirst && check(next, sourceId) != null && check(next, sourceId, without = PLAYER) == null
    }

    /**
     * Holds a connection for [token] on [sourceId], or says why not (and holds nothing new: what
     * [token] held before is kept). A null [sourceId] (a local file, nothing from a provider)
     * just lets go.
     */
    @Synchronized
    fun tryHold(token: String, sourceId: String?, label: () -> String): Denied? {
        if (sourceId == null) { release(token); return null }
        check(token, sourceId)?.let { return it }
        uses.put(token, Use(sourceId, label))?.let { noteLetGo(token, it) }
        _version.value++
        return null
    }

    /** Holds without checking (a connection that is already open, kept for the count). */
    @Synchronized
    fun hold(token: String, sourceId: String?, label: () -> String) {
        if (sourceId == null) { release(token); return }
        uses.put(token, Use(sourceId, label))?.let { noteLetGo(token, it) }
        _version.value++
    }

    @Synchronized
    fun release(token: String) {
        uses.remove(token)?.let { noteLetGo(token, it); _version.value++ }
    }

    /** "No free connection on X: 2 of 2 in use (Watching A, Recording B)." */
    fun message(context: Context, denied: Denied): String =
        context.inAppLanguage().getString(R.string.iptv_connections_exhausted, *messageArgs(denied))

    /** What fills in [R.string.iptv_connections_exhausted]: provider, in use, allowed, what's using them. */
    internal fun messageArgs(denied: Denied): Array<Any> = arrayOf(
        denied.providerName, denied.inUse, denied.max,
        denied.uses.filter { it.isNotBlank() }.joinToString(", ").ifBlank { "—" }
    )

    /** Tests only: forget every connection, limit and setting (this is one object per process). */
    @androidx.annotation.VisibleForTesting
    @Synchronized
    internal fun resetForTests() {
        uses.clear()
        letGo.clear()
        clock = { System.nanoTime() / 1_000_000 }
        accountOf = emptyMap()
        limits = emptyMap()
        names = emptyMap()
        enforce = false
        recordingFirst = false
        _version.value++
    }

    /** Providers go on reporting a connection for a while after it's closed (5 minutes, measured), though they take a new one. */
    const val COUNTED_AFTER_MS = 6 * 60_000L

    /** Token for the full-screen / preview player (one per app). */
    const val PLAYER = "player"
    fun recordingToken(id: String) = "rec:$id"
    fun multiviewToken(pane: Any) = "mv:${System.identityHashCode(pane)}"
}
