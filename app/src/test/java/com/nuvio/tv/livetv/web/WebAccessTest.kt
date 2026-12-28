package com.nuvio.tv.livetv.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who the web view answers. */
class WebAccessTest {
    private fun page(host: String?) = WebAccess.allowed(host, null, api = false)

    @Test fun `the page opens at an address or a name of the home network`() {
        for (h in listOf("192.168.1.20:8080", "192.168.1.20", "localhost:8080", "tvbox:8080", "m5.local:8080", "box.lan", "[fd00::20]:8080")) assertTrue(h, page(h))
    }

    @Test fun `a website that points its own name at the box gets nothing`() {
        for (h in listOf("evil.example:8080", "192.168.1.20.evil.example", "", null)) assertFalse("$h", page(h))
    }

    @Test fun `the remote only answers the page itself`() {
        assertTrue(WebAccess.allowed("192.168.1.20:8080", "1", api = true))
        assertFalse(WebAccess.allowed("192.168.1.20:8080", null, api = true))
        assertFalse(WebAccess.allowed("evil.example", "1", api = true))
    }
}
