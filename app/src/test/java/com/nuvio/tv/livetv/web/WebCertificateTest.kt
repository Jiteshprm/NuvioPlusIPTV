package com.nuvio.tv.livetv.web

import io.mockk.mockk
import java.net.ServerSocket
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManagerFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The box's own certificate for the web view's https. */
class WebCertificateTest {
    @get:Rule val folder = TemporaryFolder()
    private var now = System.currentTimeMillis()
    private val day = 86_400_000L
    private fun made(dir: String = "a") = WebCertificate(java.io.File(folder.root, dir), "TV", { now })
    private val home = listOf("192.168.1.20")

    private fun check(c: X509Certificate, issuer: X509Certificate) {
        val path = CertificateFactory.getInstance("X.509").generateCertPath(listOf(c))
        CertPathValidator.getInstance("PKIX").validate(path, PKIXParameters(setOf(TrustAnchor(issuer, null))).apply { isRevocationEnabled = false; date = java.util.Date(now) })
    }

    @Test fun `one for the box's addresses, vouched for by the issuer that's installed`() {
        val w = made(); val (_, c) = w.open(home + "10.0.0.5" + "8.8.8.8")
        check(c, w.issuer())
        assertEquals("An address outside a home isn't in it", setOf("192.168.1.20", "10.0.0.5", "127.0.0.1", "localhost"), c.subjectAlternativeNames.map { it[1].toString() }.toSet())
        assertTrue(c.notAfter.time - c.notBefore.time < 398 * day)
        assertEquals(-1, c.basicConstraints); assertEquals(0, w.issuer().basicConstraints)
    }

    @Test fun `kept for the next time, and made again for another address or when it runs out`() {
        val (_, first) = made().open(home); val issuer = made().issuer()
        assertEquals(first, made().open(home).second)
        assertTrue(made().fits(first, home)); assertFalse(made().fits(first, listOf("192.168.1.77")))
        val moved = made().open(listOf("192.168.1.77")).second
        assertNotEquals(first, moved); check(moved, issuer)
        now += 370 * day
        assertFalse(made().fits(moved, listOf("192.168.1.77")))
        assertNotEquals(moved, made().open(listOf("192.168.1.77")).second)
        assertEquals("The one that's installed stays", issuer, made().issuer())
        assertNotEquals("Every box has its own", issuer, made("b").issuer())
        java.io.File(folder.root, "a/box").writeBytes(byteArrayOf(1, 2, 3))
        check(made().open(home).second, issuer)
    }

    @Test fun `the issuer is no good for any other website`() {
        assertTrue("Only home addresses", made().issuer().getExtensionValue("2.5.29.30") != null && "2.5.29.30" in made().issuer().criticalExtensionOIDs)
        assertTrue(WebCertificate.isHome("172.16.0.1")); assertTrue(WebCertificate.isHome("100.64.1.1"))
        for (a in listOf("172.32.0.1", "192.169.1.1", "8.8.8.8", "example.com", "")) assertFalse(a, WebCertificate.isHome(a))
    }

    @Test fun `a browser with it installed gets the page over https, one without it doesn't`() {
        val w = made(); val port = ServerSocket(0).use { it.localPort }
        val server = WebViewServer(mockk(), "127.0.0.1", port, mockk(), mockk(), mockk(), mockk(), mockk(), WebViewServer.Doors(https = port), { w.issuer().encoded }, w.open(home).first, firstByte = { 0x16 })
        server.start(5_000, true)
        try {
            val url = URL("https://127.0.0.1:$port/certificate.crt")
            assertThrows(SSLHandshakeException::class.java) { url.readBytes() }
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("home", w.issuer()) }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }.trustManagers
            val got = (url.openConnection() as HttpsURLConnection).apply { sslSocketFactory = SSLContext.getInstance("TLS").apply { init(null, trust, null) }.socketFactory }.inputStream.readBytes()
            assertTrue(w.issuer().encoded.contentEquals(got))
        } finally { server.stop() }
    }

    @Test fun `someone who leaves out https is sent there`() {
        val port = ServerSocket(0).use { it.localPort }
        val server = WebViewServer(mockk(), "127.0.0.1", port, mockk(), mockk(), mockk(), mockk(), mockk(), WebViewServer.Doors(https = port), null, made().open(home).first, firstByte = { 'G'.code })
        server.start(5_000, true)
        try {
            val c = (URL("http://127.0.0.1:$port/a?b=c").openConnection() as java.net.HttpURLConnection).apply { instanceFollowRedirects = false }
            assertEquals(307, c.responseCode); assertEquals("https://127.0.0.1:$port/a?b=c", c.getHeaderField("Location"))
        } finally { server.stop() }
        fun to(vararg lines: String) = WebAccess.secureAddress(lines.toList(), 8081)
        assertEquals("https://192.168.1.20:8081/", to("GET / HTTP/1.1", "Accept: x", "host: 192.168.1.20:8081"))
        assertEquals("https://[fd00::20]:8081/x", to("GET /x HTTP/1.1", "Host: [fd00::20]:8081"))
        assertEquals("Not to another website", null, to("GET / HTTP/1.1", "Host: evil.example"))
        assertEquals(null, to("GET http://evil.example/ HTTP/1.1", "Host: 192.168.1.20")); assertEquals(null, to("GET / HTTP/1.1")); assertEquals(null, to())
    }

    @Test fun `which ports are open for what`() {
        assertEquals(WebViewServer.Doors(http = 8080), WebViewHost.doors(8080, 8443, "http"))
        assertEquals(WebViewServer.Doors(https = 8443), WebViewHost.doors(8080, 8443, "https"))
        assertEquals(WebViewServer.Doors(http = 8080, https = 8443), WebViewHost.doors(8080, 8443, "both"))
        assertEquals("Never both on one", WebViewServer.Doors(http = 8080, https = 8081), WebViewHost.doors(8080, 8080, "both"))
        assertEquals(65_534, WebViewHost.after(65_535))
    }
}
