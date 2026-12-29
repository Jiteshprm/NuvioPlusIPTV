package com.nuvio.tv.livetv.power

import com.nuvio.tv.livetv.power.TvPower.Known
import com.nuvio.tv.livetv.power.TvPower.Sink
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the HDMI connection says about the TV. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class TvPowerTest {
    private val lg = Sink("LG TV", "GSM")
    private val adapter = Sink("AUNE_HDMI", "MAC")

    @Test fun `an adapter that names the TV only while it's on tells them apart`() {
        val first = Known().with(adapter)
        assertNull("The TV hasn't been seen yet", first.on(adapter, gone = false))
        val both = first.with(lg)
        assertEquals(lg, both.tv); assertEquals(true, both.on(lg, gone = false)); assertEquals(false, both.on(adapter, gone = false))
        assertNull("No name isn't an answer", both.on(null, gone = false))
    }

    @Test fun `a TV that has always said its name could be on or off`() {
        val one = Known().with(lg)
        assertNull(one.on(lg, gone = false))
        assertEquals("Letting go of the connection is off", false, one.on(null, gone = true))
        assertEquals("And from then on, its name is on", true, one.copy(letsGo = true).on(lg, gone = false))
    }

    @Test fun `a TV of a maker that isn't known, and a device that can't read names`() {
        val other = Sink("Kitchen", "XYZ")
        assertEquals(true, Known(letsGo = true).with(other).on(other, gone = false))
        assertNull(Known().on(null, gone = false)); assertEquals(true, Known(letsGo = true).on(null, gone = false))
    }

    @Test fun `the one picked in settings is the TV, and it's all kept`() {
        val known = Known().with(lg).with(adapter).with(lg).copy(picked = adapter, letsGo = true)
        assertEquals(listOf(lg, adapter), known.seen); assertEquals(true, known.on(adapter, gone = false)); assertEquals(false, known.on(lg, gone = false))
        assertEquals(known, Known.fromJson(JSONObject(known.toJson().toString())))
        assertEquals(Known(), Known.fromJson(JSONObject(Known().toJson().toString())))
        assertEquals("Only so many are kept", 6, (1..9).fold(known) { k, i -> k.with(Sink("n$i", "ABC")) }.seen.size)
    }
}
