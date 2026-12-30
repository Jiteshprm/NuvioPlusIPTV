package com.nuvio.tv.livetv.ondemand

import org.junit.Assert.assertEquals
import org.junit.Test

/** A group on the On Demand page says whose it is. */
class VodRowTitleTest {
    private val providers = mapOf("p" to "8k-new", "q" to "", "r" to "Mega: TV")

    @Test fun `with its provider's name, where there is one`() {
        assertEquals("EN| Action  ·  8k-new", vodRowTitle("EN| Action", "movie:p:12", providers))
        assertEquals("Drama  ·  Mega: TV", vodRowTitle("Drama", "series:r:a:b", providers))
        for (uid in listOf("movie:tidy:trending", "movie:q:1", "movie:gone:1", "x")) assertEquals("Popular", vodRowTitle("Popular", uid, providers))
    }
}
