package com.nuvio.tv.livetv.model

import com.nuvio.tv.livetv.model.FavoriteSeparators.END
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The headings in Favorites: where they show, and where they go when Favorites changes. */
class FavoriteSeparatorsTest {
    private fun sep(id: String, before: String) = FavoriteSeparator(id, "Text $id", "news", before)
    private val favorites = listOf("a", "b", "c", "d", "e")
    /** a b | N c d | S e */
    private val both = listOf(sep("N", "c"), sep("S", "e"))

    /** The list as drawn: separators in capitals. */
    private fun drawn(separators: List<FavoriteSeparator>, keys: List<String>, favorites: List<String> = keys): String {
        val above = FavoriteSeparators.above(separators, favorites, keys)
        return (keys.map { k -> above[k].orEmpty().joinToString("") { it.id } + k } + above[END].orEmpty().joinToString("") { it.id }).joinToString("")
    }
    private fun after(new: String, separators: List<FavoriteSeparator> = both): String {
        val keys = new.map { it.toString() }
        return drawn(FavoriteSeparators.follow(separators, favorites, keys), keys)
    }

    @Test fun `each shows above its channel, also when that one is hidden`() {
        assertEquals("abNcdSe", drawn(both, favorites))
        assertEquals("abNdSe", drawn(both, listOf("a", "b", "d", "e"), favorites))
        assertEquals("abNcdS", drawn(both, listOf("a", "b", "c", "d"), favorites))
        assertEquals("NSa", drawn(both + sep("X", "gone"), listOf("a"), listOf("c", "e", "a")).replace("X", ""))
        assertEquals(emptyMap<String, Any>(), FavoriteSeparators.above(emptyList(), favorites, favorites))
    }

    @Test fun `taking the first channel out leaves it above the next`() {
        assertEquals("abNdSe", after("abde"))
        assertEquals("abNcdS", after("abcd"))
        assertEquals("Both together when nothing is left between them", "abNSe", after("abe"))
        assertEquals("NS", after(""))
    }

    @Test fun `a channel added later goes under the last one`() {
        assertEquals("abNcdSef", after("abcdef"))
        assertEquals("One waiting at the end", "abcdeXf", after("abcdef", listOf(sep("X", END))))
        assertEquals("abNcdSf", after("abcdf"))
    }

    @Test fun `moving channels keeps the others under theirs`() {
        assertEquals("Swapped under the same one", "abNdcSe", after("abdce"))
        assertEquals("The first one to the top", "cabNdSe", after("cabde"))
        assertEquals("The first one to the end", "abNdSec", after("abdec"))
        assertEquals("One from above to below", "bNcdSea", after("bcdea"))
        assertEquals("baNcdSe", after("bacde"))
    }

    private fun passed(key: String, delta: Int, from: List<FavoriteSeparator> = both): String? =
        FavoriteSeparators.pass(from, favorites, favorites, key, delta)?.let { drawn(it, favorites) }

    @Test fun `a channel moves past a separator before it changes places`() {
        assertEquals("abcNdSe", passed("c", -1))
        assertEquals("aNbcdSe", passed("b", 1))
        assertEquals("abNcdeS", passed("e", -1))
        assertEquals("abNcSde", passed("d", 1))
        assertNull(passed("d", -1)); assertNull(passed("a", -1)); assertNull(passed("a", 1)); assertNull(passed("e", 1))
        assertEquals("From below the last one", "abcdXe", passed("e", 1, listOf(sep("X", END))))
        assertEquals("Up again", "abcdeX", passed("e", -1, listOf(sep("X", "e"))))
    }

    @Test fun `past several, one at a time and in their order`() {
        val two = listOf(sep("P", "c"), sep("Q", "c"), sep("R", "d"))
        assertEquals("abPcQRde", passed("c", -1, two))
        assertEquals("abPQcRde".replace("PQc", "PQc"), drawn(two, favorites))
        assertEquals("aPbQcRde", passed("b", 1, two))
    }

    @Test fun `sorting by name sorts under each one`() {
        val names = listOf("d", "b", "z", "c", "a")
        val above = FavoriteSeparators.above(listOf(sep("N", "z")), names, names)
        val sorted = FavoriteSeparators.sortSections(names, { it }, above) { it.sorted() }
        assertEquals(listOf("b", "d", "a", "c", "z"), sorted)
        assertEquals("bdNacz", drawn(FavoriteSeparators.follow(listOf(sep("N", "z")), names, sorted), sorted))
    }

    @Test fun `saved and read back`() {
        val odd = both + FavoriteSeparator("x", "Notícias \"24/7\"", "", END)
        assertEquals(odd, FavoriteSeparators.decode(FavoriteSeparators.encode(odd)))
        assertEquals(emptyList<FavoriteSeparator>(), FavoriteSeparators.decode(null))
        assertEquals(emptyList<FavoriteSeparator>(), FavoriteSeparators.decode("not json"))
    }
}
