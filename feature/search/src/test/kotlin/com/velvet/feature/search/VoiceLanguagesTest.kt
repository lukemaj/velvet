package com.velvet.feature.search

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class VoiceLanguagesTest {
    @Test
    fun aPolishSpeakerOnAnEnglishTvIsHeardInBoth() {
        assertEquals(listOf("en-US", "pl"), voiceLanguages(Locale.US, listOf("en", "pl")))
    }

    @Test
    fun aViewerWhoSpeaksOnlyTheTvsLanguageLeavesOneLanguage() {
        assertEquals(listOf("en-US"), voiceLanguages(Locale.US, listOf("en")))
    }

    @Test
    fun regionTagsAndBlanksAreKeptOrDropped() {
        assertEquals(listOf("pl-PL", "pt-BR"), voiceLanguages(Locale.forLanguageTag("pl-PL"), listOf(" pl ", "", "pt-br")))
    }
}
