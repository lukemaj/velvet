package com.velvet.feature.api

import java.text.Normalizer

/** How well a typed or spoken query matches a title's name. Lower is better. */
enum class SearchMatch { Exact, Prefix, Tokens, None }

private val MARKS = Regex("\\p{M}+")
private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

/** Lower case with diacritics removed, so "zolw" matches "Żółw". `ł` and `ø` do not decompose, so they are mapped by hand. */
fun foldForSearch(text: String): String {
    val decomposed = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(MARKS, "")
    return buildString(decomposed.length) {
        for (c in decomposed) append(
            when (c) {
                'ł' -> 'l'
                'ø' -> 'o'
                'đ' -> 'd'
                'ß' -> 's'
                else -> c
            },
        )
    }
}

private fun tokens(text: String): List<String> = foldForSearch(text).split(SEPARATORS).filter { it.isNotEmpty() }

fun searchMatch(query: String, name: String): SearchMatch {
    val q = tokens(query)
    if (q.isEmpty()) return SearchMatch.None
    val n = tokens(name)
    val named = n.joinToString(" ")
    val typed = q.joinToString(" ")
    if (named == typed) return SearchMatch.Exact
    if (named.startsWith(typed)) return SearchMatch.Prefix
    return if (q.all { qt -> n.any { it.startsWith(qt) } }) SearchMatch.Tokens else SearchMatch.None
}

/**
 * Orders search results: titles named exactly as the query, then names starting with it, then names holding every word of it,
 * then titles in the user's library or Continue Watching, then the order the catalogs gave.
 */
fun rankSearch(query: String, titles: List<Title>, priors: Set<String> = emptySet()): List<Title> =
    titles.withIndex()
        .sortedWith(compareBy<IndexedValue<Title>>({ searchMatch(query, it.value.name) }, { if (it.value.id in priors) 0 else 1 }, { it.index }))
        .map { it.value }

/** Moves titles whose poster is known to be missing after all others, keeping each group's order. */
fun posterlessLast(titles: List<Title>, posterMissing: (Title) -> Boolean): List<Title> {
    val (missing, shown) = titles.partition(posterMissing)
    return shown + missing
}
