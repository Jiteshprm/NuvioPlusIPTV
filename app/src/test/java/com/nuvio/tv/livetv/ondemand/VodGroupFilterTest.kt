package com.nuvio.tv.livetv.ondemand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VodGroupFilterTest {
    private val all = listOf("p" to "1", "p" to "2", "p" to "a:b", "q" to "1", "q" to "3")

    @Test fun `nothing of this kind hidden adds nothing, and doesn't ask for the groups`() {
        assertNull(VodGroupFilter.without(VodKind.MOVIE, setOf("series:p:1", "broken")) { error("asked") })
    }

    @Test fun `few hidden are left out, by playlist`() {
        assertEquals(" AND NOT (pl = ? AND cat IN (?,?)) AND NOT (pl = ? AND cat IN (?))" to listOf("p", "1", "a:b", "q", "3"),
            VodGroupFilter.without(VodKind.MOVIE, setOf("movie:q:3", "movie:p:1", "movie:p:a:b", "series:p:2")) { null })
        assertEquals(" AND NOT (pl = ? AND cat IN (?))" to listOf("q", "3"), VodGroupFilter.without(VodKind.MOVIE, setOf("movie:q:3")) { all })
    }

    @Test fun `with most hidden, the others are asked for`() {
        assertEquals(" AND ((pl = ? AND cat IN (?)) OR (pl = ? AND cat IN (?)))" to listOf("p", "2", "q", "3"),
            VodGroupFilter.without(VodKind.MOVIE, setOf("movie:p:1", "movie:p:a:b", "movie:q:1", "movie:old:9")) { all })
        assertEquals(" AND 0" to emptyList<String>(), VodGroupFilter.without(VodKind.MOVIE, all.mapTo(HashSet()) { "movie:${it.first}:${it.second}" }) { all })
    }
}
