package com.nuvio.tv.livetv.data

import android.content.Context
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.livetv.model.FavoriteSeparator
import com.nuvio.tv.livetv.model.FavoriteSeparators
import com.nuvio.vpn.android.VpnBackup
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The separators in Favorites stay with their channels through every change there is to Favorites. */
class FavoriteSeparatorsPreferencesTest {
    private lateinit var tempDir: File
    private lateinit var preferences: LiveTvPreferences

    @Before fun setUp() {
        tempDir = Files.createTempDirectory("favorite_separators_prefs_test").toFile()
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

    private suspend fun drawn(): String {
        val user = preferences.userState.first()
        val above = FavoriteSeparators.above(user.favoriteSeparators, user.favorites, user.favorites)
        return user.favorites.joinToString("") { k -> above[k].orEmpty().joinToString("") { it.text } + k } + above[""].orEmpty().joinToString("") { it.text }
    }
    private suspend fun fill() {
        for (k in listOf("a", "b", "c", "d")) preferences.toggleFavorite(k)
        preferences.updateFavoriteSeparators { list, favorites -> assertEquals(listOf("a", "b", "c", "d"), favorites); list + FavoriteSeparator("1", "N", "news", "b") + FavoriteSeparator("2", "S", "", "d") }
    }

    @Test fun `adding and removing favorites`() = runTest {
        fill(); assertEquals("aNbcSd", drawn())
        preferences.toggleFavorite("b"); assertEquals("aNcSd", drawn())
        preferences.toggleFavorite("d"); assertEquals("aNcS", drawn())
        preferences.toggleFavorite("e"); assertEquals("aNcSe", drawn())
        preferences.setFavoritesIn(listOf("c", "x"), setOf("x")); assertEquals("aNSex", drawn())
    }

    @Test fun `moving them`() = runTest {
        fill()
        preferences.moveFavorite("c", -1); assertEquals("aNcbSd", drawn())
        preferences.setFavoritesOrder(listOf("d", "a", "c", "b")); assertEquals("daNcbS", drawn())
        // Only some are on screen: the rest go to the end, and the separators stay with those shown.
        preferences.setFavoritesOrder(listOf("b", "c")); assertEquals(listOf("b", "c", "d", "a"), preferences.userState.first().favorites)
    }

    @Test fun `a channel renamed in the playlist, and Clear favorites`() = runTest {
        fill()
        preferences.moveChannelKeys(mapOf("b" to "B2")); assertEquals("aNB2cSd", drawn())
        preferences.clearFavorites(); assertEquals("", drawn())
    }
}
