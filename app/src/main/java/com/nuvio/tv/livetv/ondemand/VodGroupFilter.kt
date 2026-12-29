package com.nuvio.tv.livetv.ondemand

/**
 * Leaves the titles of hidden or locked groups out of a list. Asked group by group ("not this one, nor this one..."), a
 * catalogue of 335,000 movies with 740 of its 766 groups hidden took over 30 seconds on a TV box. With more groups left
 * out than in, those that are in are asked for instead, which the index finds at once.
 */
internal object VodGroupFilter {
    /** What to add to a query's WHERE, with its values; null: nothing. [all]: every group there is, or null when that's not worth asking. */
    fun without(kind: VodKind, excluded: Set<String>, all: () -> List<Pair<String, String>>?): Pair<String, List<String>>? {
        val out = excluded.sorted().mapNotNull { uid -> uid.split(':', limit = 3).takeIf { it.size == 3 && it[0] == kind.key }?.let { it[1] to it[2] } }
        if (out.isEmpty()) return null
        val left = all()?.let { groups -> val gone = out.toHashSet(); groups.filter { it !in gone } }
        val values = ArrayList<String>()
        fun of(groups: List<Pair<String, String>>, joined: String, one: (String) -> String) =
            groups.groupBy({ it.first }, { it.second }).entries.joinToString(joined) { (playlist, cats) ->
                values += playlist; values += cats
                one("pl = ? AND cat IN (${cats.joinToString(",") { "?" }})")
            }
        val text = when {
            left == null || left.size > out.size -> of(out, "") { " AND NOT ($it)" }
            left.isEmpty() -> " AND 0"
            else -> " AND (${of(left, " OR ") { "($it)" }})"
        }
        return text to values
    }
}
