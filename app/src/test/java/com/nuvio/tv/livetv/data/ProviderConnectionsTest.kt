package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.PlaylistAccount
import com.nuvio.tv.livetv.model.PlaylistSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * "Limit connections per provider": what is counted, which limit applies, and that with the
 * setting off (the default) nothing is ever refused, so the app opens everything as upstream does.
 */
class ProviderConnectionsTest {
    private val pc = ProviderConnections
    private val player = ProviderConnections.PLAYER
    private fun rec(id: String) = ProviderConnections.recordingToken(id)

    /** An Xtream login, and the same login imported again as an M3U link (one account). */
    private val xtream = PlaylistSource(
        id = "xc", name = "Provider", url = "",
        xtreamServer = "http://iptv.example.test:80", xtreamUsername = "viewer", xtreamPassword = "secret",
    )
    private val sameLoginM3u = PlaylistSource(
        id = "xc-m3u", name = "Provider (M3U)",
        url = "http://iptv.example.test/get.php?username=viewer&password=secret",
    )
    /** A plain M3U playlist with no login: its limit can only be set by hand. */
    private val plain = PlaylistSource(id = "plain", name = "Plain", url = "https://lists.example.test/plain.m3u")

    @Before fun reset() = pc.resetForTests()
    @After fun cleanUp() = pc.resetForTests()

    private fun label(text: String): () -> String = { text }

    // --- Off (default): same as upstream ---------------------------------------------------

    @Test fun `off by default`() {
        assertFalse(pc.enforce)
        assertEquals(0, PlaylistSource("p", "P", "https://x.test/l.m3u").maxConnections)
    }

    @Test fun `with the setting off nothing is refused even far over the limit`() {
        pc.configure(listOf(xtream), mapOf(xtream.id to PlaylistAccount(maxConnections = 1)))
        pc.enforce = false
        assertNull(pc.tryHold(player, xtream.id, label("Watching A")))
        assertNull(pc.tryHold(rec("1"), xtream.id, label("Recording B")))
        assertNull(pc.tryHold(rec("2"), xtream.id, label("Recording C")))
        assertNull(pc.check(rec("3"), xtream.id))
        // Still counted, for the providers menu, but nothing was refused.
        assertEquals(3, pc.inUse(xtream.id))
    }

    @Test fun `with the setting off a hand-set limit is not enforced either`() {
        pc.configure(listOf(plain.copy(maxConnections = 1)), emptyMap())
        assertNull(pc.tryHold(player, plain.id, label("A")))
        assertNull(pc.tryHold(rec("1"), plain.id, label("B")))
    }

    // --- On: which limit applies -------------------------------------------------------------

    @Test fun `no limit known means nothing is refused`() {
        pc.enforce = true
        pc.configure(listOf(plain), emptyMap())
        repeat(5) { assertNull(pc.tryHold(rec("$it"), plain.id, label("R$it"))) }
        assertNull(pc.limitFor(plain.id))
    }

    @Test fun `the provider's reported limit is used for Xtream logins`() {
        pc.enforce = true
        pc.configure(listOf(xtream), mapOf(xtream.id to PlaylistAccount(maxConnections = 2)))
        assertEquals(ProviderConnections.Limit(2, fromProvider = true), pc.limitFor(xtream.id))
        assertNull(pc.tryHold(player, xtream.id, label("Watching A")))
        assertNull(pc.tryHold(rec("1"), xtream.id, label("Recording B")))
        val denied = pc.tryHold(rec("2"), xtream.id, label("Recording C"))
        assertNotNull(denied)
        assertEquals(2, denied!!.inUse)
        assertEquals(2, denied.max)
        assertEquals(listOf("Watching A", "Recording B"), denied.uses)
        assertEquals(2, pc.inUse(xtream.id))
    }

    @Test fun `a hand-set limit is used when the provider reports none`() {
        pc.enforce = true
        pc.configure(listOf(plain.copy(maxConnections = 1)), emptyMap())
        assertEquals(ProviderConnections.Limit(1, fromProvider = false), pc.limitFor(plain.id))
        assertNull(pc.tryHold(player, plain.id, label("A")))
        assertNotNull(pc.tryHold(rec("1"), plain.id, label("B")))
    }

    @Test fun `the provider's number wins over a hand-set one`() {
        pc.configure(listOf(xtream.copy(maxConnections = 5)), mapOf(xtream.id to PlaylistAccount(maxConnections = 1)))
        assertEquals(ProviderConnections.Limit(1, fromProvider = true), pc.limitFor(xtream.id))
    }

    @Test fun `zero from the provider means not reported and falls back to the hand-set number`() {
        pc.configure(listOf(xtream.copy(maxConnections = 3)), mapOf(xtream.id to PlaylistAccount(maxConnections = 0)))
        assertEquals(ProviderConnections.Limit(3, fromProvider = false), pc.limitFor(xtream.id))
    }

    @Test fun `playlists with the same login share one count`() {
        pc.enforce = true
        pc.configure(listOf(xtream, sameLoginM3u), mapOf(xtream.id to PlaylistAccount(maxConnections = 1)))
        assertNull(pc.tryHold(player, sameLoginM3u.id, label("Watching on the M3U copy")))
        assertEquals(1, pc.inUse(xtream.id))
        assertNotNull("The Xtream copy is the same account", pc.tryHold(rec("1"), xtream.id, label("Recording")))
    }

    @Test fun `different providers are counted separately`() {
        pc.enforce = true
        pc.configure(listOf(xtream, plain.copy(maxConnections = 1)), mapOf(xtream.id to PlaylistAccount(maxConnections = 1)))
        assertNull(pc.tryHold(player, xtream.id, label("A")))
        assertNull(pc.tryHold(rec("1"), plain.id, label("B")))
    }

    // --- On: holding, moving and letting go --------------------------------------------------

    @Test fun `changing channel or reconnecting moves the slot instead of taking another`() {
        pc.enforce = true
        pc.configure(listOf(plain.copy(maxConnections = 1)), emptyMap())
        assertNull(pc.tryHold(player, plain.id, label("Channel 1")))
        assertNull(pc.tryHold(player, plain.id, label("Channel 2")))
        assertNull(pc.tryHold(player, plain.id, label("Channel 2 again")))
        assertEquals(1, pc.inUse(plain.id))
    }

    @Test fun `a refused request keeps what that token already held`() {
        pc.enforce = true
        pc.configure(listOf(plain.copy(maxConnections = 1), xtream), mapOf(xtream.id to PlaylistAccount(maxConnections = 1)))
        assertNull(pc.tryHold(player, xtream.id, label("Watching")))
        assertNull(pc.tryHold(rec("1"), plain.id, label("Recording")))
        // Moving the player onto the full provider is refused: it keeps its Xtream slot.
        assertNotNull(pc.tryHold(player, plain.id, label("Watching plain")))
        assertEquals(1, pc.inUse(xtream.id))
        assertEquals(1, pc.inUse(plain.id))
    }

    @Test fun `letting go frees the slot`() {
        pc.enforce = true
        pc.configure(listOf(plain.copy(maxConnections = 1)), emptyMap())
        assertNull(pc.tryHold(rec("1"), plain.id, label("Recording")))
        assertNotNull(pc.tryHold(player, plain.id, label("Watching")))
        pc.release(rec("1"))
        assertNull(pc.tryHold(player, plain.id, label("Watching")))
    }

    @Test fun `playing something local lets go of the slot`() {
        pc.configure(listOf(plain), emptyMap())
        pc.tryHold(player, plain.id, label("Watching"))
        assertNull(pc.tryHold(player, null, label("A recording on this TV")))
        assertEquals(0, pc.inUse(plain.id))
    }

    @Test fun `releasing something never held is harmless`() {
        pc.release("nothing")
        assertEquals(0, pc.inUse(plain.id))
    }

    @Test fun `turning the setting off at the limit stops refusing straight away`() {
        pc.enforce = true
        pc.configure(listOf(plain.copy(maxConnections = 1)), emptyMap())
        pc.tryHold(rec("1"), plain.id, label("Recording"))
        assertNotNull(pc.check(player, plain.id))
        pc.enforce = false
        assertNull(pc.check(player, plain.id))
    }

    // --- On: a recording riding on the player's connection ----------------------------------

    @Test fun `a recording sharing the player's connection counts as one with it`() {
        pc.enforce = true
        pc.configure(listOf(plain.copy(maxConnections = 2)), emptyMap())
        pc.tryHold(player, plain.id, label("Watching A"))
        pc.hold(rec("1"), plain.id, label("Recording A"), sharesWith = player)
        assertEquals(1, pc.inUse(plain.id))
        // So another recording still fits on a 2-connection account.
        assertNull(pc.tryHold(rec("2"), plain.id, label("Recording B")))
    }

    @Test fun `the player can't move away from a shared recording when that leaves it no connection`() {
        pc.enforce = true
        pc.configure(listOf(plain.copy(maxConnections = 1)), emptyMap())
        pc.tryHold(player, plain.id, label("Watching A"))
        pc.hold(rec("1"), plain.id, label("Recording A"), sharesWith = player)
        val denied = pc.tryHold(player, plain.id, label("Watching B"))
        assertNotNull(denied)
        assertEquals(listOf("Recording A"), denied!!.uses)
    }

    @Test fun `once the player lets go a shared recording counts on its own`() {
        pc.configure(listOf(plain.copy(maxConnections = 1)), emptyMap())
        pc.tryHold(player, plain.id, label("Watching A"))
        pc.hold(rec("1"), plain.id, label("Recording A"), sharesWith = player)
        pc.release(player)
        assertEquals(1, pc.inUse(plain.id))
        pc.enforce = true
        // The recording now connecting for itself: allowed (it doesn't count against itself).
        assertNull(pc.tryHold(rec("1"), plain.id, label("Recording A")))
    }

    // --- Message and change notifications ---------------------------------------------------

    @Test fun `the message says how many are in use, of how many, and by what`() {
        val args = pc.messageArgs(ProviderConnections.Denied("Provider", 2, 2, listOf("Watching A", "", "Recording B")))
        assertEquals(listOf<Any>("Provider", 2, 2, "Watching A, Recording B"), args.toList())
        assertEquals("—", pc.messageArgs(ProviderConnections.Denied("Provider", 1, 1, listOf(""))).last())
    }

    @Test fun `labels are only worked out when a refusal is reported`() {
        pc.enforce = true
        pc.configure(listOf(plain.copy(maxConnections = 1)), emptyMap())
        var asked = 0
        pc.tryHold(player, plain.id) { asked++; "Watching" }
        assertEquals(0, asked)
        pc.tryHold(rec("1"), plain.id, label("Recording"))
        assertEquals(1, asked)
    }

    @Test fun `screens are told when counts or settings change`() {
        val start = pc.version.value
        pc.tryHold(player, plain.id, label("Watching"))
        val held = pc.version.value
        assertTrue(held > start)
        pc.release(player)
        assertTrue(pc.version.value > held)
        val released = pc.version.value
        pc.enforce = true
        assertTrue(pc.version.value > released)
    }
}
