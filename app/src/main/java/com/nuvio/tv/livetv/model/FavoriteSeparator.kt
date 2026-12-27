package com.nuvio.tv.livetv.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * A heading in Favorites, only to read: it says which channels come next. It isn't a channel, so it's kept apart
 * from them (nothing counts it, numbers it or can land on it) and only knows which one it's above: [before] is that
 * channel's key, "" when it's below the last one.
 */
data class FavoriteSeparator(val id: String, val text: String, val icon: String = "", val before: String = "")

/** Where the separators are, and where they go when Favorites changes. Lists of keys are in the order shown. */
internal object FavoriteSeparators {
    const val END = ""

    private fun List<FavoriteSeparator>.inOrder(places: Map<String, Int>): List<FavoriteSeparator> =
        sortedBy { places[it.before] ?: Int.MAX_VALUE }

    private fun places(keys: List<String>): Map<String, Int> = keys.withIndex().associate { (i, k) -> k to i }

    /**
     * Each separator under the key of the channel it's drawn above ([END]: below the last). One above a favorite
     * that isn't [shown] (hidden, or its playlist is off) is drawn above the next one that is.
     */
    fun above(separators: List<FavoriteSeparator>, favorites: List<String>, shown: List<String>): Map<String, List<FavoriteSeparator>> {
        if (separators.isEmpty()) return emptyMap()
        val places = places(favorites)
        val there = shown.toHashSet()
        return separators.inOrder(places).groupBy { s ->
            if (s.before in there) s.before
            else places[s.before]?.let { at -> favorites.subList(at, favorites.size).firstOrNull { it in there } } ?: END
        }
    }

    /**
     * [separators] after Favorites went from [old] to [new]. Each stays at the head of the channels it was above:
     * when its first one goes away or is moved elsewhere, it's above the next. One at the end is above the first
     * channel added after it.
     */
    fun follow(separators: List<FavoriteSeparator>, old: List<String>, new: List<String>): List<FavoriteSeparator> {
        if (separators.isEmpty() || old == new) return separators
        val places = places(old)
        val ordered = separators.inOrder(places)
        fun placeOf(s: FavoriteSeparator) = places[s.before] ?: old.size
        val heads = ordered.map(::placeOf).distinct()
        val kept = new.filter { it in places }
        val sections = kept.map { k -> heads.count { it <= places.getValue(k) } }
        // Channels only changed places under their own separator: all of them still count as its channels.
        // Otherwise the ones that were moved don't: they are the ones out of the old order.
        val staying = if (sections.zipWithNext().all { (a, b) -> a <= b }) kept.toHashSet() else longestInOrder(kept, places)
        val added = new.takeLastWhile { it !in places }.firstOrNull() ?: END
        return ordered.map { s ->
            val at = placeOf(s)
            s.copy(before = new.firstOrNull { it in staying && places.getValue(it) >= at } ?: added)
        }
    }

    /** The longest run of [keys] still in their old order. */
    private fun longestInOrder(keys: List<String>, places: Map<String, Int>): Set<String> {
        val length = IntArray(keys.size) { 1 }
        val previous = IntArray(keys.size) { -1 }
        for (i in keys.indices) for (j in 0 until i) {
            if (places.getValue(keys[j]) < places.getValue(keys[i]) && length[j] + 1 > length[i]) { length[i] = length[j] + 1; previous[i] = j }
        }
        val out = HashSet<String>()
        var at = length.indices.maxByOrNull { length[it] } ?: return out
        while (at >= 0) { out += keys[at]; at = previous[at] }
        return out
    }

    /**
     * Moving channel [key] one place up ([delta] -1) or down (1) first takes it past the separator there, without
     * changing the order of the channels. Null when there's no separator in the way.
     */
    fun pass(separators: List<FavoriteSeparator>, favorites: List<String>, shown: List<String>, key: String, delta: Int): List<FavoriteSeparator>? {
        val at = shown.indexOf(key)
        if (at < 0 || separators.isEmpty()) return null
        val above = above(separators, favorites, shown)
        val next = shown.getOrNull(at + 1) ?: END
        if (delta < 0) {
            val passed = above[key]?.lastOrNull() ?: return null
            // Now the first of those between the channel and the one below it.
            val rest = separators - passed
            val first = above[next]?.firstOrNull()?.let { rest.indexOf(it) } ?: rest.size
            return rest.toMutableList().apply { add(first, passed.copy(before = next)) }
        }
        val passed = above[next]?.firstOrNull() ?: return null
        return separators - passed + passed.copy(before = key)
    }

    /** [keys] sorted by [sort] under each separator, which stay where they are. */
    fun <T> sortSections(items: List<T>, keyOf: (T) -> String, above: Map<String, List<FavoriteSeparator>>, sort: (List<T>) -> List<T>): List<T> {
        val sections = mutableListOf(mutableListOf<T>())
        items.forEach { if (keyOf(it) in above) sections += mutableListOf(it) else sections.last() += it }
        return sections.flatMap { sort(it) }
    }

    fun decode(raw: String?): List<FavoriteSeparator> = if (raw.isNullOrBlank()) emptyList() else runCatching {
        val all = JSONArray(raw)
        (0 until all.length()).map { all.getJSONObject(it) }
            .map { FavoriteSeparator(it.getString("id"), it.optString("text"), it.optString("icon"), it.optString("before")) }
    }.getOrDefault(emptyList())

    fun encode(list: List<FavoriteSeparator>): String = JSONArray().apply {
        list.forEach { put(JSONObject().put("id", it.id).put("text", it.text).put("icon", it.icon).put("before", it.before)) }
    }.toString()
}
