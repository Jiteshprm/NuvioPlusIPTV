package com.nuvio.tv.livetv.record

import com.nuvio.tv.livetv.model.LiveChannel
import org.junit.Assert.assertEquals
import org.junit.Test

class ChannelLogosTest {
    private fun channel(key: String, logo: String?) = LiveChannel(key, "s", "S", key, null, null, logo, "g", "G", 1, "http://tv.test/$key")

    @Test fun `only the channels asked for, also one without a logo`() {
        val all = listOf(channel("a", "1"), channel("b", null), channel("c", "3"))
        assertEquals(mapOf("a" to "1", "b" to null), channelLogos(all, setOf("a", "b", "gone"))); assertEquals(emptyMap<String, String?>(), channelLogos(all, emptySet()))
    }
}
