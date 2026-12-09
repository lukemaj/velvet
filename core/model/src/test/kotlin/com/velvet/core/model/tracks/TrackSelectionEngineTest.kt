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
        val expected: AudioChoice,
        val preferences: TrackPreferences = TrackPreferences(),
        val memory: TitleTrackMemory? = null,
    )

    private fun pick(index: Int) = AudioChoice.Track(TrackRef(index, 0))

    // Defaults are the user's settings: audio English then Polish, spoken = the audio list,
    // subtitles in English.
    private val audioCases = listOf(
        AudioCase("first list language the file offers: English", listOf(audio(0, "pl", PASSTHROUGH, channels = 8), audio(1, "eng")), pick(1)),
        AudioCase("Polish when there is no English", listOf(audio(0, "de"), audio(1, "pol")), pick(1)),
        AudioCase(
            "passthrough Atmos beats TrueHD Atmos decoded to PCM with more channels and the default flag",
            listOf(
                audio(0, "en", DECODED, channels = 8, atmos = true, label = "TrueHD Atmos 7.1", default = true),
                audio(1, "en", PASSTHROUGH, channels = 6, atmos = true, label = "DD+ Atmos 5.1"),
            ),
            pick(1),
        ),
        AudioCase(
            "between passthrough Atmos tracks, the most channels",
            listOf(audio(0, "en", PASSTHROUGH, channels = 6, atmos = true), audio(1, "en", PASSTHROUGH, channels = 8, atmos = true)),
            pick(1),
        ),
        AudioCase(
            "without passthrough Atmos, the most channels even when decoded",
            listOf(audio(0, "en", PASSTHROUGH, channels = 6), audio(1, "en", DECODED, channels = 8)),
            pick(1),
        ),
        AudioCase(
            "same channels: passthrough before decoded",
            listOf(audio(0, "en", DECODED, channels = 6, default = true), audio(1, "en", PASSTHROUGH, channels = 6)),
            pick(1),
        ),
        AudioCase(
            "commentary is never picked, even as the only track in the first language",
            listOf(audio(0, "en", PASSTHROUGH, channels = 8, commentary = true), audio(1, "en", label = "Director's Commentary"), audio(2, "pl", channels = 2)),
            pick(2),
        ),
        AudioCase(
            "audio description is never picked",
            listOf(audio(0, "en", PASSTHROUGH, label = "English (Audio Description)"), audio(1, "en", PASSTHROUGH, describesVideo = true), audio(2, "en", DECODED, channels = 2)),
            pick(2),
        ),
        AudioCase("only commentary tracks: leave it to the player", listOf(audio(0, "en", commentary = true)), AudioChoice.PlayerDefault),
        AudioCase(
            "no list language: the default track's language, best track in it",
            listOf(audio(0, "ja", DECODED, channels = 2, default = true), audio(1, "ja", PASSTHROUGH, atmos = true), audio(2, "fr", PASSTHROUGH, channels = 8)),
            pick(1),
        ),
        AudioCase(
            "a script in the setting must match the track's script",
            listOf(audio(0, "zh-Hans"), audio(1, "zh-Hant")),
            pick(1),
            TrackPreferences(audioLanguages = listOf("zh-Hant", "zh-Hans")),
        ),
        AudioCase("ISO 639-2 bibliographic and BCP 47 forms match", listOf(audio(0, "en-US"), audio(1, "ger")), pick(1), TrackPreferences(audioLanguages = listOf("deu"))),
        AudioCase("a remembered pick for the title wins", listOf(audio(0, "en", PASSTHROUGH, channels = 8), audio(1, "ja")), pick(1), memory = TitleTrackMemory(audioLanguage = "jpn")),
        AudioCase("a remembered language this file lacks falls back to the list", listOf(audio(0, "de"), audio(1, "en")), pick(1), memory = TitleTrackMemory(audioLanguage = "ja")),
        AudioCase("no audio tracks: leave it to the player", emptyList(), AudioChoice.PlayerDefault),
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
        /** Language of the only audio track, so the chosen audio is known. */
        val audioLanguage: String?,
        val tracks: List<TextTrackCandidate>,
        val expected: TextChoice,
        val preferences: TrackPreferences = TrackPreferences(),
        val memory: TitleTrackMemory? = null,
    )

    private fun subPick(index: Int) = TextChoice.Track(TrackRef(100 + index, 0))

    private val englishSet = listOf(sub(0, "en"), sub(1, "en", label = "English SDH"), sub(2, "en", forced = true))

    private val textCases = listOf(
        TextCase("spoken audio: subtitles off", "en", listOf(sub(0, "en"), sub(1, "pl")), TextChoice.Off),
        TextCase("spoken audio: forced subtitles in its language show", "en", englishSet, subPick(2)),
        TextCase("spoken audio: forced detected from the label", "pl", listOf(sub(0, "pl"), sub(1, "pol", label = "Polski (forced)")), subPick(1)),
        TextCase("spoken audio: a forced track in another language stays off", "pl", listOf(sub(0, "en", forced = true)), TextChoice.Off),
        TextCase("spoken audio: embedded forced before addon forced", "en", listOf(sub(0, "en", forced = true, external = true), sub(1, "en", forced = true)), subPick(1)),
        TextCase("audio of unknown language: treated as spoken", null, listOf(sub(0, "en")), TextChoice.Off),
        TextCase("unspoken audio: English full subtitles, not SDH, forced or commentary", "ja", englishSet + sub(3, "en", label = "Commentary"), subPick(0)),
        TextCase(
            "unspoken audio: the per-language choice wins",
            "ko",
            listOf(sub(0, "en"), sub(1, "pl")),
            subPick(1),
            TrackPreferences(subtitleLanguageByAudio = mapOf("kor" to "pl")),
        ),
        TextCase("unspoken audio: no English, a spoken language's subtitles", "ja", listOf(sub(0, "de"), sub(1, "pl")), subPick(1)),
        TextCase("unspoken audio: nothing readable stays off", "ja", listOf(sub(0, "de"), sub(1, "fr", default = true)), TextChoice.Off),
        TextCase("unspoken audio: SDH when it is the only English track", "ja", listOf(sub(0, "en", label = "English [SDH]")), subPick(0)),
        TextCase("unspoken audio: commentary subtitles are never picked", "ja", listOf(sub(0, "en", commentary = true)), TextChoice.Off),
        TextCase("unspoken audio: embedded before addon", "ja", listOf(sub(0, "en", external = true), sub(1, "en")), subPick(1)),
        TextCase("unspoken audio: addon when it is the only one", "ja", listOf(sub(0, "de"), sub(1, "en", external = true)), subPick(1)),
        TextCase(
            "spoken languages set apart from the audio list",
            "de",
            listOf(sub(0, "en")),
            TextChoice.Off,
            TrackPreferences(spokenLanguages = listOf("en", "pl", "de")),
        ),
        TextCase(
            "a list audio language the viewer does not speak gets subtitles",
            "pl",
            listOf(sub(0, "en"), sub(1, "pl")),
            subPick(0),
            TrackPreferences(spokenLanguages = listOf("en")),
        ),
        TextCase("remembered off wins", "ja", listOf(sub(0, "en")), TextChoice.Off, memory = TitleTrackMemory(subtitle = SubtitleMemory.Off)),
        TextCase(
            "remembered exact label wins, SDH included",
            "ja",
            listOf(sub(0, "en", label = "English"), sub(1, "en", label = "English SDH")),
            subPick(1),
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("en", forced = false, hearingImpaired = true, label = "English SDH")),
        ),
        TextCase(
            "remembered traits when the label changed",
            "ja",
            listOf(sub(0, "en", label = "Full"), sub(1, "en", sdh = true, label = "Full (CC)")),
            subPick(1),
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("en", forced = false, hearingImpaired = true, label = "English SDH")),
        ),
        TextCase(
            "a remembered variant this file lacks falls through to the rules, not to another variant",
            "ja",
            listOf(sub(0, "en"), sub(1, "pl")),
            subPick(1),
            TrackPreferences(subtitleLanguage = "pl"),
            TitleTrackMemory(subtitle = SubtitleMemory.Track("en", forced = false, hearingImpaired = true, label = "English SDH")),
        ),
        TextCase(
            "a remembered pick wins over spoken-audio off",
            "en",
            listOf(sub(0, "pl")),
            subPick(0),
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("pol", forced = false, hearingImpaired = false, label = null)),
        ),
    )

    @Test
    fun subtitleSelectionTable() {
        val failures = textCases.mapNotNull { case ->
            val actual = TrackSelectionEngine.select(listOf(audio(0, case.audioLanguage)), case.tracks, case.preferences, case.memory).text
            if (actual == case.expected) null else "${case.name}: expected ${case.expected}, got $actual"
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun subtitlesFollowTheAudioTheRulesChoseNotTheFileDefault() {
        // Japanese is the file default, but English wins the audio list, so subtitles stay off
        // apart from the English forced track.
        val selection = TrackSelectionEngine.select(
            audio = listOf(audio(0, "ja", PASSTHROUGH, default = true), audio(1, "en")),
            text = listOf(sub(0, "en"), sub(1, "en", forced = true)),
            preferences = TrackPreferences(),
        )
        assertEquals(TrackSelection(pick(1), subPick(1)), selection)
    }

    @Test
    fun rememberedChoiceIsRestoredInTheNextEpisodeWhereTrackIdsMoved() {
        val episode1Audio = listOf(audio(0, "en", PASSTHROUGH), audio(1, "ja"))
        val episode1Subs = listOf(sub(0, "en", label = "Signs"), sub(1, "en", label = "Full Dialogue"))
        val memory = TitleTrackMemory(
            audioLanguage = TrackSelectionEngine.rememberAudio(episode1Audio[1]),
            subtitle = TrackSelectionEngine.rememberSubtitle(episode1Subs[1]),
        )
        assertEquals(TitleTrackMemory("ja", SubtitleMemory.Track("en", false, false, "Full Dialogue")), memory)

        val episode2Audio = listOf(audio(3, "jpn"), audio(4, "eng", PASSTHROUGH))
        val episode2Subs = listOf(sub(5, "eng", label = "Full Dialogue"), sub(6, "eng", label = "Signs"))
        assertEquals(TrackSelection(pick(3), subPick(5)), TrackSelectionEngine.select(episode2Audio, episode2Subs, TrackPreferences(), memory))

        assertEquals(SubtitleMemory.Off, TrackSelectionEngine.rememberSubtitle(null))
    }

    @Test
    fun languageTagsNormalizeAndCompare() {
        val forms = mapOf(
            "en" to "en", "eng" to "en", "en-US" to "en", "EN_gb" to "en", "fre" to "fr", "fra" to "fr",
            "ger" to "de", "chi" to "zh", "zh-Hant" to "zh-hant", "zh-Hans-CN" to "zh-hans", "iw" to "he",
            "heb" to "he", "pt-BR" to "pt", "und" to null, "" to null, null to null,
        )
        forms.forEach { (input, expected) -> assertEquals("normalize($input)", expected, LanguageCodes.normalize(input)) }
        val pairs = listOf(
            Triple("zh", "zh-Hant", true), Triple("zh-Hans", "zh-Hant", false), Triple("zh-Hant-TW", "zh-hant", true),
            Triple("eng", "en-GB", true), Triple(null, "en", false), Triple("und", "und", false),
        )
        pairs.forEach { (a, b, same) -> assertEquals("same($a, $b)", same, LanguageCodes.same(a, b)) }
    }
}
