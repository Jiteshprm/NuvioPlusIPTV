package com.nuvio.tv.livetv.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.extractor.metadata.icy.IcyHeaders

/**
 * Media3 asks a radio station for the song titles too, and the station then puts them in between its sound, every few
 * frames. Media3 takes them out for itself, but a recording that shares the connection and the web page get the bytes as
 * they come, with the titles in the middle of the sound: short gaps, or nothing that can be told to be sound. Nothing
 * shows the titles, so they aren't asked for.
 */
@UnstableApi
internal class WithoutSongTitles(private val factory: HttpDataSource.Factory) : HttpDataSource.Factory {
    override fun setDefaultRequestProperties(defaultRequestProperties: Map<String, String>): HttpDataSource.Factory {
        factory.setDefaultRequestProperties(defaultRequestProperties)
        return this
    }

    override fun createDataSource(): HttpDataSource {
        val network = factory.createDataSource()
        return object : HttpDataSource by network {
            override fun open(dataSpec: DataSpec): Long = network.open(plain(dataSpec))
        }
    }

    private fun plain(spec: DataSpec): DataSpec {
        val asked = spec.httpRequestHeaders
        val left = asked.filterKeys { !it.equals(IcyHeaders.REQUEST_HEADER_ENABLE_METADATA_NAME, ignoreCase = true) }
        return if (left.size == asked.size) spec else spec.buildUpon().setHttpRequestHeaders(left).build()
    }
}
