package com.velvet.core.model.tracks

import com.velvet.core.model.tracks.AudioOutput.DECODED
import com.velvet.core.model.tracks.AudioOutput.PASSTHROUGH
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class TrackSelectionEngineTest {

    private fun audio(
        index: Int,
        language: String?,
        output: AudioOutput = DECODED,
        channels: Int = 6,
        atmos: Boolean = false,
        label: String? = null,
        default: Boolean = false,
        commentary: Boolean = false,
        describesVideo: Boolean = false,
    ) = AudioTrackCandidate(
        ref = TrackRef(index, 0),
        language = language,
        label = label,
        isDefault = default,
        flaggedCommentary = commentary,
        flaggedDescribesVideo = describesVideo,
        output = output,
        isAtmos = atmos,
        channelCount = channels,
    )

    private fun sub(
        index: Int,
        language: String?,
        label: String? = null,
        forced: Boolean = false,
        sdh: Boolean = false,
        commentary: Boolean = false,
        external: Boolean = false,
        default: Boolean = false,
    ) = TextTrackCandidate(
        ref = TrackRef(100 + index, 0),
        language = language,
        label = label,
        isDefault = default,
        flaggedForced = forced,
        flaggedHearingImpaired = sdh,
        flaggedCommentary = commentary,
        external = external,
    )

    private data class AudioCase(
        val name: String,
        val tracks: List<AudioTrackCandidate>,
        val preferences: TrackPreferences,
        val expected: AudioChoice,
        val memory: SeriesTrackMemory? = null,
    )

    private fun pick(index: Int) = AudioChoice.Track(TrackRef(index, 0))

    private val en = TrackPreferences(audioLanguages = listOf("en"))

    private val audioCases = listOf(
        AudioCase(
            "passthrough E-AC-3 JOC beats TrueHD decoded to PCM even with more channels and the default flag",
            listOf(
                audio(0, "eng", DECODED, channels = 8, label = "TrueHD Atmos 7.1", default = true),
                audio(1, "eng", PASSTHROUGH, channels = 6, atmos = true, label = "DD+ Atmos 5.1"),
            ),
            en,
            pick(1),
        ),
        AudioCase(
            "when both pass through, more channels win",
            listOf(
                audio(0, "en", PASSTHROUGH, channels = 6, atmos = true),
                audio(1, "en", PASSTHROUGH, channels = 8),
            ),
            en,
            pick(1),
        ),
        AudioCase(
            "Atmos breaks a tie on output and channels",
            listOf(audio(0, "en", PASSTHROUGH), audio(1, "en", PASSTHROUGH, atmos = true)),
            en,
            pick(1),
        ),
        AudioCase(
            "first preferred language present wins",
            listOf(audio(0, "de", PASSTHROUGH, channels = 8), audio(1, "en"), audio(2, "pl")),
            TrackPreferences(audioLanguages = listOf("fr", "en", "pl")),
            pick(1),
        ),
        AudioCase(
            "ISO 639-2 bibliographic and BCP 47 forms match",
            listOf(audio(0, "en-US"), audio(1, "ger")),
            TrackPreferences(audioLanguages = listOf("deu")),
            pick(1),
        ),
        AudioCase(
            "flagged commentary is rejected while a standard track exists",
            listOf(audio(0, "en", PASSTHROUGH, channels = 8, commentary = true), audio(1, "en", DECODED, channels = 2)),
            en,
            pick(1),
        ),
        AudioCase(
            "commentary detected from the label",
            listOf(audio(0, "en", PASSTHROUGH, label = "Director's Commentary"), audio(1, "en", DECODED)),
            en,
            pick(1),
        ),
        AudioCase(
            "audio description is rejected while a standard track exists",
            listOf(
                audio(0, "en", PASSTHROUGH, label = "English (Audio Description)"),
                audio(1, "en", PASSTHROUGH, describesVideo = true),
                audio(2, "en", DECODED, channels = 2),
            ),
            en,
            pick(2),
        ),
        AudioCase(
            "commentary is the fallback when the language has nothing else",
            listOf(audio(0, "de"), audio(1, "en", commentary = true)),
            en,
            pick(1),
        ),
        AudioCase(
            "no preferred language: stay in the default track's language but pick its best output",
            listOf(
                audio(0, "ja", DECODED, channels = 8, default = true),
                audio(1, "ja", PASSTHROUGH, atmos = true),
                audio(2, "en", PASSTHROUGH, channels = 8),
            ),
            TrackPreferences(audioLanguages = listOf("pl")),
            pick(1),
        ),
        AudioCase(
            "no preferences and no default flag: the first standard track's language",
            listOf(audio(0, "en", commentary = true), audio(1, "fr", DECODED), audio(2, "fr", PASSTHROUGH), audio(3, "en")),
            TrackPreferences(),
            pick(2),
        ),
        AudioCase(
            "remembered series language beats preferences",
            listOf(audio(0, "en", PASSTHROUGH, channels = 8), audio(1, "ja")),
            en,
            pick(1),
            memory = SeriesTrackMemory(audioLanguage = "jpn"),
        ),
        AudioCase(
            "remembered language missing from this episode falls back to preferences",
            listOf(audio(0, "de"), audio(1, "en")),
            en,
            pick(1),
            memory = SeriesTrackMemory(audioLanguage = "ja"),
        ),
        AudioCase("no audio tracks: leave it to the player", emptyList(), en, AudioChoice.PlayerDefault),
    )

    @Test
    fun audioSelectionTable() {
        val failures = audioCases.mapNotNull { case ->
            val actual = TrackSelectionEngine.select(case.tracks, emptyList(), case.preferences, case.memory).audio
            if (actual == case.expected) null else "${case.name}: expected ${case.expected}, got $actual"
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    private data class TextCase(
        val name: String,
        val tracks: List<TextTrackCandidate>,
        val preferences: TrackPreferences,
        val expected: TextChoice,
        val audioLanguage: String? = "en",
        val memory: SeriesTrackMemory? = null,
    )

    private fun subPick(index: Int) = TextChoice.Track(TrackRef(100 + index, 0))

    private val forcedOnly = TrackPreferences(subtitleMode = SubtitleMode.FORCED_ONLY, subtitleLanguages = listOf("en"))
    private val preferEnglish = TrackPreferences(subtitleLanguages = listOf("en"))

    private val textCases = listOf(
        TextCase("forced only: forced track in the audio language", listOf(sub(0, "en"), sub(1, "en", forced = true)), forcedOnly, subPick(1)),
        TextCase("forced only: forced detected from the label", listOf(sub(0, "en"), sub(1, "eng", label = "English Forced")), forcedOnly, subPick(1)),
        TextCase("forced only: no forced track in the audio language selects none", listOf(sub(0, "en"), sub(1, "de", forced = true)), forcedOnly, TextChoice.Off),
        TextCase("forced only: embedded forced beats addon forced", listOf(sub(0, "en", forced = true, external = true), sub(1, "en", forced = true)), forcedOnly, subPick(1)),
        TextCase(
            "preferred: forced in the audio language first when forcedForNativeAudio",
            listOf(sub(0, "en"), sub(1, "en", forced = true)),
            preferEnglish,
            subPick(1),
        ),
        TextCase(
            "preferred: full subtitles when forcedForNativeAudio is off",
            listOf(sub(0, "en", forced = true), sub(1, "en")),
            preferEnglish.copy(forcedForNativeAudio = false),
            subPick(1),
        ),
        TextCase(
            "preferred: a forced track in another language than the audio is never a full subtitle",
            listOf(sub(0, "en", forced = true), sub(1, "en")),
            preferEnglish,
            subPick(1),
            audioLanguage = "ja",
        ),
        TextCase(
            "preferred: SDH rejected while a standard track exists",
            listOf(sub(0, "en", sdh = true), sub(1, "en", label = "English SDH"), sub(2, "en", label = "English")),
            preferEnglish,
            subPick(2),
            audioLanguage = "ja",
        ),
        TextCase("preferred: SDH is the fallback", listOf(sub(0, "de"), sub(1, "en", label = "English [SDH]")), preferEnglish, subPick(1), audioLanguage = "ja"),
        TextCase(
            "preferred: commentary rejected while SDH or standard exists",
            listOf(sub(0, "en", label = "Commentary"), sub(1, "en", commentary = true), sub(2, "en", sdh = true)),
            preferEnglish,
            subPick(2),
            audioLanguage = "ja",
        ),
        TextCase("preferred: commentary is the last fallback", listOf(sub(0, "en", commentary = true)), preferEnglish, subPick(0), audioLanguage = "ja"),
        TextCase(
            "preferred: embedded beats addon at equal rank, addon used when it is the only one",
            listOf(sub(0, "en", external = true), sub(1, "en")),
            preferEnglish,
            subPick(1),
            audioLanguage = "ja",
        ),
        TextCase("preferred: addon subtitle when no embedded one", listOf(sub(0, "de"), sub(1, "en", external = true)), preferEnglish, subPick(1), audioLanguage = "ja"),
        TextCase(
            "preferred: language order beats the variant rule",
            listOf(sub(0, "en"), sub(1, "pl", sdh = true)),
            TrackPreferences(subtitleLanguages = listOf("pol", "en")),
            subPick(1),
            audioLanguage = "ja",
        ),
        TextCase("preferred: no preferred language present selects none", listOf(sub(0, "de"), sub(1, "fr", default = true)), preferEnglish, TextChoice.Off, audioLanguage = "ja"),
        TextCase("off: never selects", listOf(sub(0, "en", forced = true), sub(1, "en")), preferEnglish.copy(subtitleMode = SubtitleMode.OFF), TextChoice.Off),
        TextCase(
            "memory off beats preferences",
            listOf(sub(0, "en")),
            preferEnglish,
            TextChoice.Off,
            audioLanguage = "ja",
            memory = SeriesTrackMemory(subtitle = SubtitleMemory.Off),
        ),
        TextCase(
            "memory exact label wins and bypasses the SDH rule",
            listOf(sub(0, "en", label = "English"), sub(1, "en", label = "English SDH")),
            preferEnglish,
            subPick(1),
            audioLanguage = "ja",
            memory = SeriesTrackMemory(subtitle = SubtitleMemory.Track("en", forced = false, hearingImpaired = true, label = "English SDH")),
        ),
        TextCase(
            "memory falls back to the same SDH trait when the label changed",
            listOf(sub(0, "en", label = "Full"), sub(1, "en", sdh = true, label = "Full (CC)")),
            preferEnglish,
            subPick(1),
            audioLanguage = "ja",
            memory = SeriesTrackMemory(subtitle = SubtitleMemory.Track("en", forced = false, hearingImpaired = true, label = "English SDH")),
        ),
        TextCase(
            "memory beats subtitle mode off",
            listOf(sub(0, "pl")),
            TrackPreferences(subtitleMode = SubtitleMode.OFF),
            subPick(0),
            memory = SeriesTrackMemory(subtitle = SubtitleMemory.Track("pol", forced = false, hearingImpaired = false, label = null)),
        ),
        TextCase(
            "memory whose forced trait is missing falls through to the mode rules",
            listOf(sub(0, "en"), sub(1, "de")),
            TrackPreferences(subtitleLanguages = listOf("de")),
            subPick(1),
            audioLanguage = "ja",
            memory = SeriesTrackMemory(subtitle = SubtitleMemory.Track("en", forced = true, hearingImpaired = false, label = null)),
        ),
    )

    @Test
    fun subtitleSelectionTable() {
        val failures = textCases.mapNotNull { case ->
            val audioTracks = listOfNotNull(case.audioLanguage?.let { audio(0, it) })
            val prefs = case.preferences.copy(audioLanguages = listOfNotNull(case.audioLanguage))
            val actual = TrackSelectionEngine.select(audioTracks, case.tracks, prefs, case.memory).text
            if (actual == case.expected) null else "${case.name}: expected ${case.expected}, got $actual"
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun forcedSubtitleFollowsTheChosenAudioNotThePreferredSubtitleLanguage() {
        // Audio resolves to German by preference; the forced German track goes with it.
        val selection = TrackSelectionEngine.select(
            audio = listOf(audio(0, "en", PASSTHROUGH), audio(1, "de")),
            text = listOf(sub(0, "en", forced = true), sub(1, "de", forced = true), sub(2, "en")),
            preferences = TrackPreferences(audioLanguages = listOf("de"), subtitleMode = SubtitleMode.FORCED_ONLY),
        )
        assertEquals(TrackSelection(pick(1), subPick(1)), selection)
    }

    @Test
    fun rememberedChoiceIsRestoredInTheNextEpisodeWhereTrackIdsMoved() {
        val episode1Audio = listOf(audio(0, "en", PASSTHROUGH), audio(1, "ja"))
        val episode1Subs = listOf(sub(0, "en", label = "Signs"), sub(1, "en", label = "Full Dialogue"))
        val memory = SeriesTrackMemory(
            audioLanguage = TrackSelectionEngine.rememberAudio(episode1Audio[1]),
            subtitle = TrackSelectionEngine.rememberSubtitle(episode1Subs[1]),
        )
        assertEquals(SeriesTrackMemory("ja", SubtitleMemory.Track("en", false, false, "Full Dialogue")), memory)

        val episode2Audio = listOf(audio(3, "jpn"), audio(4, "eng", PASSTHROUGH))
        val episode2Subs = listOf(sub(5, "eng", label = "Full Dialogue"), sub(6, "eng", label = "Signs"))
        val selection = TrackSelectionEngine.select(episode2Audio, episode2Subs, en.copy(subtitleLanguages = listOf("pl")), memory)
        assertEquals(TrackSelection(pick(3), subPick(5)), selection)

        assertEquals(SubtitleMemory.Off, TrackSelectionEngine.rememberSubtitle(null))
    }

    @Test
    fun languageCodesReduceToThePrimarySubtag() {
        val cases = mapOf(
            "en" to "en", "eng" to "en", "en-US" to "en", "EN_gb" to "en", "fre" to "fr", "fra" to "fr",
            "ger" to "de", "chi" to "zh", "zh-Hant" to "zh", "iw" to "he", "heb" to "he", "pt-BR" to "pt",
            "und" to null, "" to null, null to null,
        )
        cases.forEach { (input, expected) -> assertEquals("primary($input)", expected, LanguageCodes.primary(input)) }
    }
}
