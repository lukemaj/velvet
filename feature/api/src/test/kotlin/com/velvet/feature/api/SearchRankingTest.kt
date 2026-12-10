package com.velvet.feature.api

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchRankingTest {
    private fun t(id: String, name: String) = Title(id = id, name = name, kind = TitleKind.Movie)

    @Test
    fun aPolishTitleTypedWithoutDiacriticsComesFirst() {
        val catalog = listOf(t("a", "Blinded by the Lights"), t("b", "Light Years"), t("c", "Ślepnąc od świateł"))
        assertEquals(listOf("c", "a", "b"), rankSearch("slepnac od swiatel", catalog).map { it.id })
        assertEquals(SearchMatch.Exact, searchMatch("lodz", "Łódź"))
    }

    @Test
    fun aTwoLetterPrefixPutsNameStartsBeforeWordStartsBeforeTheRest() {
        val catalog = listOf(t("other", "Arrival"), t("word", "The Duke"), t("start", "Dune"))
        assertEquals(listOf("start", "word", "other"), rankSearch("du", catalog).map { it.id })
    }

    @Test
    fun anExactNameComesBeforeALongerNameStartingTheSame() {
        val catalog = listOf(t("long", "Heat Wave"), t("exact", "Heat"))
        assertEquals(listOf("exact", "long"), rankSearch("heat", catalog).map { it.id })
    }

    @Test
    fun libraryAndContinueWatchingBreakTiesBeforeCatalogOrder() {
        val catalog = listOf(t("first", "Heat"), t("mine", "Heat"), t("third", "Heatwave"), t("miss", "Cold"))
        assertEquals(listOf("mine", "first", "third", "miss"), rankSearch("heat", catalog, priors = setOf("mine")).map { it.id })
    }

    @Test
    fun aLibraryTitleThatDoesNotMatchStaysBehindMatches() {
        val catalog = listOf(t("mine", "Something Else"), t("hit", "Heat"))
        assertEquals(listOf("hit", "mine"), rankSearch("heat", catalog, priors = setOf("mine")).map { it.id })
    }

    @Test
    fun wordsMayComeInAnyOrderAndPunctuationIsIgnored() {
        assertEquals(SearchMatch.Tokens, searchMatch("wars star", "Star Wars: A New Hope"))
        assertEquals(SearchMatch.Prefix, searchMatch("star wars a new", "Star Wars: A New Hope"))
        assertEquals(SearchMatch.Exact, searchMatch("dune part two", "Dune: Part Two"))
        assertEquals(SearchMatch.None, searchMatch("", "Heat"))
    }
}
