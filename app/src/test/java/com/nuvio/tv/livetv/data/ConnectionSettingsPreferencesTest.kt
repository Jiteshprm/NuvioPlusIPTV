package com.nuvio.tv.livetv.data

import android.content.Context
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.livetv.model.PlaylistSource
import com.nuvio.vpn.android.VpnBackup
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * "Limit connections per provider" and the per-playlist connection count are saved, start off,
 * and leave saved data exactly as upstream writes it while unused.
 */
class ConnectionSettingsPreferencesTest {
    private lateinit var tempDir: File
    private lateinit var preferences: LiveTvPreferences
    private val source = PlaylistSource("plain", "Plain", "https://fixture.invalid/plain.m3u")

    @Before fun setUp() {
        tempDir = Files.createTempDirectory("live_tv_connection_prefs_test").toFile()
        val context = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this
            every { filesDir } returns tempDir
        }
        val profileManager = mockk<ProfileManager> {
            every { activeProfileId } returns MutableStateFlow(1)
            every { profiles } returns MutableStateFlow(listOf(UserProfile(1, "Primary", "#1E88E5")))
        }
        preferences = LiveTvPreferences(context, profileManager, mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true) { every { changes } returns kotlinx.coroutines.flow.flowOf(Unit) },
            sharingNative = mockk(relaxed = true))
        mockkStatic(VpnBackup::class)
        every { VpnBackup.prepareExport(any<Context>(), null) } returns "{\"version\":1,\"profiles\":[]}"
        every { VpnBackup.restoreSetup(any<Context>(), any<String>()) } just Runs
    }

    @After fun cleanUp() {
        unmockkStatic(VpnBackup::class)
        tempDir.deleteRecursively()
    }

    @Test fun `the option starts off`() = runTest {
        assertFalse(preferences.currentSettings().limitProviderConnections)
    }

    @Test fun `the option is kept once turned on, and off again`() = runTest {
        preferences.updateSettings { it.copy(limitProviderConnections = true) }
        assertTrue(preferences.currentSettings().limitProviderConnections)
        preferences.updateSettings { it.copy(limitProviderConnections = false) }
        assertFalse(preferences.currentSettings().limitProviderConnections)
    }

    @Test fun `unrelated setting changes keep the option`() = runTest {
        preferences.updateSettings { it.copy(limitProviderConnections = true) }
        preferences.updateSettings { it.copy(rewindAlways = !it.rewindAlways) }
        assertTrue(preferences.currentSettings().limitProviderConnections)
    }

    @Test fun `sharing the connection starts off, and is kept once turned on`() = runTest {
        assertFalse(preferences.currentSettings().recordShareConnection)
        preferences.updateSettings { it.copy(recordShareConnection = true) }
        assertTrue(preferences.currentSettings().recordShareConnection)
    }

    @Test fun `recording priority starts off, and is kept once turned on`() = runTest {
        assertFalse(preferences.currentSettings().recordingPriority)
        preferences.updateSettings { it.copy(recordingPriority = true) }
        assertTrue(preferences.currentSettings().recordingPriority)
    }

    @Test fun `recording scheduled shows live starts off, and is kept once turned on`() = runTest {
        assertFalse(preferences.currentSettings().recordScheduledLive)
        preferences.updateSettings { it.copy(recordScheduledLive = true) }
        assertTrue(preferences.currentSettings().recordScheduledLive)
    }

    @Test fun `the channel list stays 15 seconds until changed, and is kept, also when it never closes`() = runTest {
        assertEquals(15, preferences.currentSettings().overlaySeconds)
        for (seconds in listOf(120, 0)) {
            preferences.updateSettings { it.copy(overlaySeconds = seconds) }
            assertEquals(seconds, preferences.currentSettings().overlaySeconds)
        }
    }

    @Test fun `the recordings order is ascending until changed, and is kept`() = runTest {
        assertFalse(preferences.currentSettings().recordingsDescending)
        preferences.updateSettings { it.copy(recordingsDescending = true) }
        assertTrue(preferences.currentSettings().recordingsDescending)
    }

    @Test fun `two active recordings are shown until changed, and the choice is kept, all included`() = runTest {
        assertEquals(2, preferences.currentSettings().activeRecordingsShown)
        for (count in listOf(4, 0)) {
            preferences.updateSettings { it.copy(activeRecordingsShown = count) }
            assertEquals(count, preferences.currentSettings().activeRecordingsShown)
        }
    }

    @Test fun `the web view is off, on every address at 8080, until changed, and stays on this device`() = runTest {
        val before = preferences.currentSettings()
        assertEquals(Triple(false, "0.0.0.0", 8080), Triple(before.webView, before.webViewHost, before.webViewPort))
        preferences.updateSettings { it.copy(webView = true, webViewHost = "192.168.1.20", webViewPort = 9000) }
        val after = preferences.currentSettings()
        assertEquals(Triple(true, "192.168.1.20", 9000), Triple(after.webView, after.webViewHost, after.webViewPort))
        assertFalse("Another TV isn't opened by this one's sync", preferences.exportForSync().keys().asSequence().any { it.startsWith("web_view") })
        preferences.updateSettings { it.copy(webViewPort = 80) }
        assertEquals("A port an app can't open", 8080, preferences.currentSettings().webViewPort)
        assertEquals("http", after.webViewSecurity)
        assertEquals(8081, before.webViewHttpsPort)
        preferences.updateSettings { it.copy(webViewHttpsPort = 8443) }
        assertEquals(8443, preferences.currentSettings().webViewHttpsPort)
        preferences.updateSettings { it.copy(webViewHttpsPort = 443) }
        assertEquals("Next to the http port until it has a good one of its own", preferences.currentSettings().webViewPort + 1, preferences.currentSettings().webViewHttpsPort)
        assertFalse(preferences.exportForSync().has("web_view_https_port"))
        assertFalse(before.stopWhenTvOff); assertEquals(15, before.tvOffMinutes)
        preferences.updateSettings { it.copy(stopWhenTvOff = true, tvOffMinutes = 30) }
        assertTrue(preferences.currentSettings().stopWhenTvOff); assertEquals(30, preferences.currentSettings().tvOffMinutes)
        assertFalse("It's about this TV", preferences.exportForSync().has("stop_when_tv_off"))
        preferences.updateSettings { it.copy(webViewSecurity = "both") }
        assertEquals("both", preferences.currentSettings().webViewSecurity)
        assertFalse(preferences.exportForSync().has("web_view_security"))
    }

    @Test fun `a playlist's connection count is saved and read back`() = runTest {
        preferences.updatePlaylists { listOf(source.copy(maxConnections = 3)) }
        assertEquals(3, preferences.currentPlaylists().single().maxConnections)
        preferences.updatePlaylists { list -> list.map { it.copy(maxConnections = 0) } }
        assertEquals(0, preferences.currentPlaylists().single().maxConnections)
    }

    @Test fun `unset, a playlist is saved exactly as upstream saves it`() = runTest {
        preferences.updatePlaylists { listOf(source) }
        val saved = JSONArray(preferences.exportForSync().getJSONObject("playlists").getString("v")).getJSONObject(0)
        assertFalse("No new field written while it's unset", saved.has("maxConnections"))
    }

    @Test fun `a set count goes into sync and backups and comes back`() = runTest {
        preferences.updatePlaylists { listOf(source.copy(maxConnections = 2)) }
        val exported = preferences.exportForSync()
        val saved = JSONArray(exported.getJSONObject("playlists").getString("v")).getJSONObject(0)
        assertEquals(2, saved.getInt("maxConnections"))
        preferences.updatePlaylists { list -> list.map { it.copy(maxConnections = 0) } }
        preferences.importFromSync(exported)
        assertEquals(2, preferences.currentPlaylists().single().maxConnections)
    }

    @Test fun `playlists saved by upstream (without the field) read as not set`() = runTest {
        preferences.updatePlaylists { listOf(source) }
        val exported = preferences.exportForSync()
        preferences.updatePlaylists { list -> list.map { it.copy(maxConnections = 4) } }
        preferences.importFromSync(exported)
        assertEquals(0, preferences.currentPlaylists().single().maxConnections)
    }
}
