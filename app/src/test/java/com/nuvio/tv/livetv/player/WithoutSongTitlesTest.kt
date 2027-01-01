package com.nuvio.tv.livetv.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class WithoutSongTitlesTest {
    private val opened = ArrayList<DataSpec>()
    private val source = WithoutSongTitles(mockk<HttpDataSource.Factory> {
        every { createDataSource() } returns mockk<HttpDataSource>(relaxed = true) { every { open(capture(opened)) } returns 7L }
    }).createDataSource()

    @Test fun `titles aren't asked for, and the rest of the request stays`() {
        val spec = DataSpec.Builder().setUri(Uri.parse("http://radio.test/a.mp3")).setPosition(5).setHttpRequestHeaders(mapOf("Icy-MetaData" to "1", "X-A" to "b")).build()
        assertEquals(7L, source.open(spec))
        assertEquals(mapOf("X-A" to "b"), opened.single().httpRequestHeaders); assertEquals(5L, opened.single().position); assertEquals(spec.uri, opened.single().uri)
    }

    @Test fun `another request goes as it is`() {
        val spec = DataSpec.Builder().setUri(Uri.parse("http://tv.test/1.ts")).setHttpRequestHeaders(mapOf("X-A" to "b")).build()
        source.open(spec); assertSame(spec, opened.single())
    }
}
