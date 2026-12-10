package com.velvet.core.model.tracks

import com.velvet.core.model.tracks.AudioOutput.DECODED
import com.velvet.core.model.tracks.AudioOutput.PASSTHROUGH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        codec: String? = null,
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
        codec = codec,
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

    private companion object {
        const val AC3 = "audio/ac3"
        const val EAC3 = "audio/eac3"
        const val TRUEHD = "audio/true-hd"
        const val DTS = "audio/vnd.dts.hd"
        const val DTS_CORE = "audio/vnd.dts"
        const val AAC = "audio/mp4a-latm"
    }

    // Defaults are the user's settings: audio English then Polish, spoken = the audio list,
    // subtitles in English.
    private val audioCases = listOf(
        AudioCase("first list language the file offers: English", listOf(audio(0, "pl", PASSTHROUGH, channels = 8), audio(1, "eng")), pick(1)),
        AudioCase("Polish when there is no English", listOf(audio(0, "de"), audio(1, "pol")), pick(1)),
        AudioCase(
            "no list language: the default's language matched loosely, so zh-Hant default groups with plain zh 5.1",
            listOf(audio(0, "zh-Hant", channels = 2, default = true), audio(1, "zh", channels = 6), audio(2, "ja", channels = 8)),
            pick(1),
        ),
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
        AudioCase(
            "only commentary and description tracks: the best of them plays (silence is worse)",
            listOf(audio(0, "en", channels = 2, commentary = true), audio(1, "en", channels = 6, describesVideo = true)),
            pick(1),
        ),
        AudioCase(
            "a remembered description pick the file lacks falls back to a standard track, not commentary",
            listOf(audio(0, "en", channels = 2, codec = AC3, commentary = true), audio(1, "pl", channels = 2, codec = AC3)),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("en", AC3, 2, null, role = AudioRole.DESCRIPTION, ordinal = 0)),
        ),
        AudioCase(
            "a remembered commentary pick with only description left: description plays (sound beats silence)",
            listOf(audio(0, "en", channels = 2, codec = AC3, describesVideo = true)),
            pick(0),
            memory = TitleTrackMemory(AudioMemory("en", AC3, 2, "Commentary", role = AudioRole.COMMENTARY, ordinal = 0)),
        ),
        AudioCase(
            "a remembered audio-description pick restores description, not commentary, when positions swap",
            listOf(audio(0, "en", PASSTHROUGH, codec = EAC3), audio(1, "en", channels = 2, codec = AC3, commentary = true), audio(2, "en", channels = 2, codec = AC3, describesVideo = true)),
            pick(2),
            memory = TitleTrackMemory(AudioMemory("en", AC3, 2, null, role = AudioRole.DESCRIPTION, ordinal = 1)),
        ),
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
        AudioCase(
            "a remembered pick for the title wins",
            listOf(audio(0, "en", PASSTHROUGH, channels = 8), audio(1, "jpn")),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("ja", null, 6, null, role = AudioRole.STANDARD, ordinal = 1)),
        ),
        AudioCase(
            "a remembered stereo pick stays stereo",
            listOf(audio(0, "en", PASSTHROUGH, channels = 6, atmos = true, codec = EAC3), audio(1, "en", PASSTHROUGH, channels = 2, codec = AC3, label = "Stereo")),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("en", AC3, 2, "Stereo", role = AudioRole.STANDARD, ordinal = 3)),
        ),
        AudioCase(
            "a remembered pick is found by codec and channels when the label changed",
            listOf(audio(0, "en", PASSTHROUGH, channels = 6, atmos = true, codec = EAC3), audio(1, "en", DECODED, channels = 8, codec = TRUEHD, label = "Dolby TrueHD")),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("en", TRUEHD, 8, "TrueHD 7.1", role = AudioRole.STANDARD, ordinal = 0)),
        ),
        AudioCase(
            "a hand-picked commentary track is restored",
            listOf(audio(0, "en", PASSTHROUGH, codec = EAC3), audio(1, "en", DECODED, channels = 2, codec = AC3, label = "Director's Commentary")),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("en", AC3, 2, "Commentary", role = AudioRole.COMMENTARY, ordinal = 2)),
        ),
        AudioCase(
            "a remembered normal pick never comes back as commentary, even by position",
            listOf(audio(0, "en", PASSTHROUGH, codec = EAC3), audio(1, "en", DECODED, channels = 2, codec = AC3, label = "Commentary")),
            pick(0),
            memory = TitleTrackMemory(AudioMemory("en", AC3, 2, "Stereo", role = AudioRole.STANDARD, ordinal = 1)),
        ),
        AudioCase(
            "among identical tracks, the position the viewer picked",
            listOf(audio(0, "en", channels = 2, codec = AC3, label = "Stereo"), audio(1, "en", channels = 2, codec = AC3, label = "Stereo")),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("en", AC3, 2, "Stereo", role = AudioRole.STANDARD, ordinal = 1)),
        ),
        AudioCase(
            "codec tier: same channels, the remembered codec",
            listOf(audio(0, "en", PASSTHROUGH, channels = 6, codec = EAC3), audio(1, "en", DECODED, channels = 6, codec = DTS, label = "DTS 5.1")),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("en", DTS, 6, "DTS-HD MA 5.1", role = AudioRole.STANDARD, ordinal = 0)),
        ),
        AudioCase(
            "label tier: same codec and channels, the remembered label",
            listOf(audio(0, "en", PASSTHROUGH, codec = EAC3, label = "Main"), audio(1, "en", PASSTHROUGH, codec = EAC3, label = "Alternate mix")),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("en", EAC3, 6, "Alternate mix", role = AudioRole.STANDARD, ordinal = 0)),
        ),
        AudioCase(
            "missing remembered label earns nothing: an unlabeled 5.1 track never beats the remembered stereo track that gained a label",
            listOf(audio(0, "en", PASSTHROUGH, channels = 6, codec = EAC3), audio(1, "en", PASSTHROUGH, channels = 2, codec = AC3, label = "Stereo")),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("en", AC3, 2, null, role = AudioRole.STANDARD, ordinal = 1)),
        ),
        AudioCase(
            "a remembered pt-BR pick matches pt-BR before position, not pt-PT",
            listOf(audio(0, "pt-PT", codec = AC3), audio(1, "pt-BR", codec = AC3)),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("pt-br", AC3, 6, null, role = AudioRole.STANDARD, ordinal = 0)),
        ),
        AudioCase(
            "a remembered pt-BR pick falls back to pt-PT when the file has no pt-BR",
            listOf(audio(0, "en", codec = AC3), audio(1, "pt-PT", codec = AC3)),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("pt-br", AC3, 6, null, role = AudioRole.STANDARD, ordinal = 0)),
        ),
        AudioCase(
            "position is the last resort within the remembered language",
            listOf(audio(0, "en", channels = 6), audio(1, "en", channels = 2)),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("en", "audio/x-unknown", 7, null, role = AudioRole.STANDARD, ordinal = 1)),
        ),
        AudioCase(
            "a remembered language this file lacks falls back to the list",
            listOf(audio(0, "de"), audio(1, "en")),
            pick(1),
            memory = TitleTrackMemory(AudioMemory("ja", null, 6, null, role = AudioRole.STANDARD, ordinal = 0)),
        ),
        AudioCase("no audio tracks: leave it to the player", emptyList(), AudioChoice.PlayerDefault),
        AudioCase(
            "equal channels: TrueHD before E-AC-3",
            listOf(audio(0, "en", DECODED, channels = 8, codec = EAC3), audio(1, "en", DECODED, channels = 8, codec = TRUEHD)),
            pick(1),
        ),
        AudioCase(
            "equal channels: DTS-HD before E-AC-3, E-AC-3 before DTS",
            listOf(audio(0, "en", codec = DTS_CORE), audio(1, "en", codec = EAC3), audio(2, "en", codec = DTS)),
            pick(2),
        ),
        AudioCase(
            "equal channels: E-AC-3 before DTS core",
            listOf(audio(0, "en", codec = DTS_CORE), audio(1, "en", codec = EAC3)),
            pick(1),
        ),
        AudioCase(
            "equal channels: TrueHD before DTS-HD",
            listOf(audio(0, "en", channels = 8, codec = DTS), audio(1, "en", channels = 8, codec = TRUEHD)),
            pick(1),
        ),
        AudioCase(
            "equal channels: DTS before AC-3",
            listOf(audio(0, "en", codec = AC3), audio(1, "en", codec = DTS_CORE)),
            pick(1),
        ),
        AudioCase(
            "equal channels: AC-3 before AAC",
            listOf(audio(0, "en", channels = 2, codec = AAC), audio(1, "en", channels = 2, codec = AC3)),
            pick(1),
        ),
        AudioCase(
            "more channels beat a better codec",
            listOf(audio(0, "en", channels = 2, codec = TRUEHD), audio(1, "en", channels = 6, codec = AAC)),
            pick(1),
        ),
        AudioCase(
            "an Atmos label marks Atmos when the format cannot (MKV)",
            listOf(audio(0, "en", PASSTHROUGH, channels = 8, codec = TRUEHD), audio(1, "en", PASSTHROUGH, channels = 6, codec = EAC3, atmos = true, label = "DDP 5.1 JOC")),
            pick(1),
        ),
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
        TextCase("spoken audio: a non-forced label is not forced", "en", listOf(sub(0, "en", label = "English (non-forced)"), sub(1, "en", label = "Not Forced")), TextChoice.Off),
        TextCase("spoken audio: forced as a whole word", "en", listOf(sub(0, "en", label = "Unforced"), sub(1, "en", label = "Forced Narrative")), subPick(1)),
        TextCase(
            "spoken audio: a commentary track is never the forced one",
            "en",
            listOf(sub(0, "en", forced = true, commentary = true), sub(1, "en", forced = true, label = "Commentary"), sub(2, "en", forced = true)),
            subPick(2),
        ),
        TextCase("spoken audio: only commentary forced tracks stay off", "en", listOf(sub(0, "en", forced = true, commentary = true)), TextChoice.Off),
        TextCase("unspoken audio: forced listed first is not the full subtitle", "ja", listOf(sub(0, "en", forced = true), sub(1, "en")), subPick(1)),
        TextCase("unspoken audio: SDH listed first loses to standard", "ja", listOf(sub(0, "en", sdh = true), sub(1, "en")), subPick(1)),
        TextCase("unspoken audio: a non-forced label is a full subtitle", "ja", listOf(sub(0, "en", label = "English non-forced")), subPick(0)),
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
            "remembered flags come before the label",
            "ja",
            listOf(sub(0, "en", label = "English", sdh = true), sub(1, "en", label = "Full")),
            subPick(1),
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("en", forced = false, hearingImpaired = false, label = "English")),
        ),
        TextCase(
            "remembered addon pick beats an embedded track with the same label",
            "ja",
            listOf(sub(0, "en", label = "English"), sub(1, "en", label = "English", external = true)),
            subPick(1),
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("en", forced = false, hearingImpaired = false, label = "English", external = true)),
        ),
        TextCase(
            "missing remembered subtitle label earns nothing: an unlabeled addon track never beats the remembered embedded track that gained a label",
            "ja",
            listOf(sub(0, "en", external = true), sub(1, "en", label = "English", external = false)),
            subPick(1),
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("en", forced = false, hearingImpaired = false, label = null, external = false, ordinal = 1)),
        ),
        TextCase(
            "a remembered normal subtitle never comes back as commentary",
            "ja",
            listOf(sub(0, "en", label = "English", commentary = true)),
            TextChoice.Off,
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("en", forced = false, hearingImpaired = false, label = "English")),
        ),
        TextCase(
            "a remembered commentary subtitle comes back as commentary",
            "ja",
            listOf(sub(0, "en", label = "English"), sub(1, "en", label = "English", commentary = true)),
            subPick(1),
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("en", forced = false, hearingImpaired = false, label = "English", commentary = true)),
        ),
        TextCase(
            "a remembered zh-Hant pick matches zh-Hant before position",
            "ja",
            listOf(sub(0, "zh-Hans", label = "Chinese"), sub(1, "zh-Hant", label = "Chinese")),
            subPick(1),
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("zh-hant", forced = false, hearingImpaired = false, label = "Chinese", ordinal = 0)),
        ),
        TextCase(
            "a remembered es-419 pick matches es-419, not es-ES",
            "ja",
            listOf(sub(0, "es-ES"), sub(1, "es-419")),
            subPick(1),
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("es-419", forced = false, hearingImpaired = false, label = null, ordinal = 0)),
        ),
        TextCase(
            "a remembered es-419 pick falls back to es-ES when the file has no es-419",
            "ja",
            listOf(sub(0, "en"), sub(1, "es-ES")),
            subPick(1),
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("es-419", forced = false, hearingImpaired = false, label = null, ordinal = 0)),
        ),
        TextCase(
            "identical subtitle tracks: the position the viewer picked",
            "ja",
            listOf(sub(0, "en", label = "English"), sub(1, "en", label = "English")),
            subPick(1),
            memory = TitleTrackMemory(subtitle = SubtitleMemory.Track("en", forced = false, hearingImpaired = false, label = "English", ordinal = 1)),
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

    /** One table for the remembered-language contract, audio and subtitles through the same rule. */
    @Test
    fun rememberedLanguageContractTable() {
        data class Row(val name: String, val actual: () -> Any, val expected: Any)
        fun audioPick(tracks: List<AudioTrackCandidate>, memory: AudioMemory) =
            TrackSelectionEngine.select(tracks, emptyList(), TrackPreferences(), TitleTrackMemory(audio = memory)).audio
        fun subPickWith(subs: List<TextTrackCandidate>, memory: SubtitleMemory.Track) =
            TrackSelectionEngine.select(listOf(audio(0, "ja")), subs, TrackPreferences(), TitleTrackMemory(subtitle = memory)).text
        fun audioMemory(tag: String, codec: String = AC3, channels: Int = 2, label: String? = null, ordinal: Int = 0) =
            AudioMemory(LanguageCodes.fullTag(tag), codec, channels, label, AudioRole.STANDARD, ordinal)
        fun subMemory(tag: String, label: String? = null, ordinal: Int = 0) =
            SubtitleMemory.Track(LanguageCodes.fullTag(tag), forced = false, hearingImpaired = false, label = label, ordinal = ordinal)
        val rows = listOf(
            Row(
                "pt-BR and pt-PT swapped positions: the exact tag wins over the position",
                { audioPick(listOf(audio(0, "pt-PT", channels = 2, codec = AC3), audio(1, "pt-BR", channels = 2, codec = AC3)), audioMemory("pt-BR")) },
                pick(1),
            ),
            Row(
                "a pt-BR stereo pick plays pt-BR 5.1 over pt-PT stereo",
                { audioPick(listOf(audio(0, "pt-PT", channels = 2, codec = AC3), audio(1, "pt-BR", channels = 6, codec = EAC3)), audioMemory("pt-BR")) },
                pick(1),
            ),
            Row(
                "an old bare pt row with pt and pt-BR offered: the label and position decide",
                { audioPick(listOf(audio(0, "pt", label = "Portugues"), audio(1, "pt-BR", label = "Brasileiro")), audioMemory("pt", codec = "x", channels = 6, label = "Brasileiro", ordinal = 1)) },
                pick(1),
            ),
            Row(
                "a pt-BR pick with only pt-PT left: the compatible fallback",
                { audioPick(listOf(audio(0, "en"), audio(1, "pt-PT")), audioMemory("pt-BR")) },
                pick(1),
            ),
            Row(
                "zh-Hant-TW memory: zh-Hans-CN at the old position never, zh-Hant-HK elsewhere yes",
                { subPickWith(listOf(sub(0, "zh-Hans-CN", label = "Chinese"), sub(1, "en"), sub(2, "zh-Hant-HK", label = "Chinese")), subMemory("zh-Hant-TW", label = "Chinese")) },
                subPick(2),
            ),
            Row(
                "zh-Hant memory with only zh-Hans: another script never, the rules decide (English subtitles)",
                { subPickWith(listOf(sub(0, "zh-Hans"), sub(1, "en")), subMemory("zh-Hant")) },
                subPick(1),
            ),
            Row(
                "zh-TW without a script counts as Traditional",
                { subPickWith(listOf(sub(0, "zh-CN"), sub(1, "zh-TW")), subMemory("zh-Hant-TW")) },
                subPick(1),
            ),
            Row(
                "ca-valencia and ca swapped: the variant is kept and wins",
                { subPickWith(listOf(sub(0, "ca"), sub(1, "ca-valencia")), subMemory("ca-valencia")) },
                subPick(1),
            ),
            Row(
                "zh-yue (Cantonese) is not plain zh",
                { audioPick(listOf(audio(0, "zh"), audio(1, "zh-yue")), audioMemory("zh-yue")) },
                pick(1),
            ),
            Row(
                "a bare pt row (stereo AC-3 \"Mix B\" at 0): both mixes now stereo E-AC-3, Mix B at 1 wins",
                { audioPick(listOf(audio(0, "pt", channels = 2, codec = EAC3, label = "Mix A"), audio(1, "pt", channels = 2, codec = EAC3, label = "Mix B")), audioMemory("pt", codec = AC3, channels = 2, label = "Mix B", ordinal = 0)) },
                pick(1),
            ),
            Row(
                "the label outweighs channels and codec together",
                { audioPick(listOf(audio(0, "pt", channels = 2, codec = AC3, label = "Mix A"), audio(1, "pt", channels = 6, codec = EAC3, label = "Mix B")), audioMemory("pt", codec = AC3, channels = 2, label = "Mix B", ordinal = 0)) },
                pick(1),
            ),
            Row(
                "zh-yue and yue are the same language",
                { audioPick(listOf(audio(0, "zh"), audio(1, "yue")), audioMemory("zh-yue")) },
                pick(1),
            ),
            Row(
                "a hr pick finds Media3's hbs-hrv",
                { audioPick(listOf(audio(0, "hbs-srp"), audio(1, "hbs-hrv")), audioMemory("hr")) },
                pick(1),
            ),
        )
        val failures = rows.mapNotNull { row ->
            val actual = row.actual()
            if (actual == row.expected) null else "${row.name}: expected ${row.expected}, got $actual"
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
        assertEquals("ca-valencia", LanguageCodes.fullTag("ca-valencia"))
        assertEquals("yue-hk", LanguageCodes.fullTag("zh-yue-HK"))
        assertEquals("zh-hant-tw", LanguageCodes.fullTag("zh-TW"))
    }

    @Test
    fun aRememberedCommentaryPickMissingFromTheFileStillGivesAnAudioLanguageForSubtitles() {
        // Remembered English commentary; this file has only Japanese audio description and English
        // subtitles: the description plays, and as Japanese is not spoken, English subtitles show.
        val selection = TrackSelectionEngine.select(
            audio = listOf(audio(0, "ja", channels = 2, codec = AC3, describesVideo = true)),
            text = listOf(sub(0, "en")),
            preferences = TrackPreferences(),
            memory = TitleTrackMemory(AudioMemory("en", AC3, 2, "Commentary", role = AudioRole.COMMENTARY, ordinal = 1)),
        )
        assertEquals(TrackSelection(pick(0), subPick(0)), selection)
    }

    @Test
    fun aManualPickRecordsTheAudioRoleAndTheSubtitleCommentaryFlag() {
        val tracks = listOf(audio(0, "en"), audio(1, "en", label = "Director's Commentary"), audio(2, "en", describesVideo = true))
        assertEquals(
            listOf(AudioRole.STANDARD, AudioRole.COMMENTARY, AudioRole.DESCRIPTION),
            tracks.map { TrackSelectionEngine.rememberAudio(tracks, it).role },
        )
        val subs = listOf(sub(0, "en"), sub(1, "en", commentary = true), sub(2, "en", label = "Commentary track"))
        assertEquals(listOf(false, true, true), subs.map { (TrackSelectionEngine.rememberSubtitle(subs, it) as SubtitleMemory.Track).commentary })
    }

    @Test
    fun rememberedChoiceIsRestoredInTheNextEpisodeWhereTrackIdsMoved() {
        val episode1Audio = listOf(audio(0, "en", PASSTHROUGH), audio(1, "ja"))
        val episode1Subs = listOf(sub(0, "en", label = "Signs"), sub(1, "en", label = "Full Dialogue"))
        val memory = TitleTrackMemory(
            audio = TrackSelectionEngine.rememberAudio(episode1Audio, episode1Audio[1]),
            subtitle = TrackSelectionEngine.rememberSubtitle(episode1Subs, episode1Subs[1]),
        )
        assertEquals(
            TitleTrackMemory(AudioMemory("ja", null, 6, null, role = AudioRole.STANDARD, ordinal = 1), SubtitleMemory.Track("en", false, false, "Full Dialogue", ordinal = 1)),
            memory,
        )

        val episode2Audio = listOf(audio(3, "jpn"), audio(4, "eng", PASSTHROUGH))
        val episode2Subs = listOf(sub(5, "eng", label = "Full Dialogue"), sub(6, "eng", label = "Signs"))
        assertEquals(TrackSelection(pick(3), subPick(5)), TrackSelectionEngine.select(episode2Audio, episode2Subs, TrackPreferences(), memory))

        assertEquals(SubtitleMemory.Off, TrackSelectionEngine.rememberSubtitle(episode1Subs, null))
    }

    @Test
    fun languageTagsNormalizeAndCompare() {
        val forms = mapOf(
            "en" to "en", "eng" to "en", "en-US" to "en", "EN_gb" to "en", "fre" to "fr", "fra" to "fr",
            "ger" to "de", "chi" to "zh", "zh-Hant" to "zh-hant", "zh-Hans-CN" to "zh-hans", "iw" to "he",
            "heb" to "he", "pt-BR" to "pt", "und" to null, "" to null, null to null,
        )
        forms.forEach { (input, expected) -> assertEquals("normalize($input)", expected, LanguageCodes.normalize(input)) }
        // The macrolanguage forms Media3 1.9.0 writes (Util.normalizeLanguageCode) reduce to the individual language.
        val media3 = mapOf(
            "hbs-hrv" to "hr", "hbs-srp" to "sr", "hbs-bos" to "bs", "zh-cmn" to "zh", "no-nob" to "no",
            "no-nno" to "no", "nb" to "no", "nn" to "no", "nor" to "no",
            "ms-ind" to "id", "ar-arb" to "ar", "ak-twi" to "tw", "zh-yue" to "yue", "yue" to "yue",
            "zh-cmn-Hant-TW" to "zh-hant", "cmn" to "zh",
        )
        media3.forEach { (input, expected) -> assertEquals("normalize($input)", expected, LanguageCodes.normalize(input)) }
        assertTrue(LanguageCodes.same("hbs-hrv", "hr"))
        assertTrue(LanguageCodes.same("ms-ind", "ind"))
        assertFalse(LanguageCodes.same("hbs-hrv", "hbs-srp"))
        assertFalse(LanguageCodes.same("zh-yue", "zh"))
        val preferCroatian = TrackPreferences(audioLanguages = listOf("hr", "en"))
        assertEquals(pick(1), TrackSelectionEngine.select(listOf(audio(0, "en"), audio(1, "hbs-hrv")), emptyList(), preferCroatian).audio)
        val pairs = listOf(
            Triple("zh", "zh-Hant", true), Triple("zh-Hans", "zh-Hant", false), Triple("zh-Hant-TW", "zh-hant", true),
            Triple("eng", "en-GB", true), Triple(null, "en", false), Triple("und", "und", false),
        )
        pairs.forEach { (a, b, same) -> assertEquals("same($a, $b)", same, LanguageCodes.same(a, b)) }
        val full = mapOf("pt-BR" to "pt-br", "por" to "pt", "zh-Hant-TW" to "zh-hant-tw", "spa-419" to "es-419", "en_US" to "en-us", "und" to null)
        full.forEach { (input, expected) -> assertEquals("fullTag($input)", expected, LanguageCodes.fullTag(input)) }
        // A manual pick remembers the full tag.
        assertEquals("pt-br", TrackSelectionEngine.rememberAudio(listOf(audio(0, "pt-BR")), audio(0, "pt-BR")).language)
        assertEquals("zh-hant", (TrackSelectionEngine.rememberSubtitle(listOf(sub(0, "zh-Hant")), sub(0, "zh-Hant")) as SubtitleMemory.Track).language)
    }

    @Test
    fun perAudioSubtitleOverrideMatchesMostSpecificLanguageTagFirst() {
        val subs = listOf(sub(0, "en"), sub(1, "es"), sub(2, "fr"), sub(3, "de"))
        val prefs = TrackPreferences(
            audioLanguages = listOf("en"),
            subtitleLanguage = "en",
            // Broader "pt" appears BEFORE more specific "pt-br" in the map.
            subtitleLanguageByAudio = linkedMapOf(
                "pt" to "fr",
                "pt-br" to "es",
                "zh" to "en",
                "zh-hant" to "fr",
                "zh-hant-tw" to "de",
            ),
        )

        // pt-BR audio must pick the pt-br override ("es"), not the earlier bare "pt" override ("fr").
        assertEquals(
            subPick(1),
            TrackSelectionEngine.select(listOf(audio(0, "pt-BR")), subs, prefs).text,
        )
        // pt-PT audio has no exact override; bare "pt" ("fr") must win over conflicting "pt-br" ("es").
        val reversedPrefs = prefs.copy(
            subtitleLanguageByAudio = linkedMapOf("pt-br" to "es", "pt" to "fr"),
        )
        assertEquals(
            subPick(2),
            TrackSelectionEngine.select(listOf(audio(0, "pt-PT")), subs, reversedPrefs).text,
        )
        // Bare pt audio picks bare "pt" ("fr").
        assertEquals(
            subPick(2),
            TrackSelectionEngine.select(listOf(audio(0, "pt")), subs, reversedPrefs).text,
        )
        // zh-TW (zh-hant-tw) picks exact "zh-hant-tw" ("de"); zh-HK picks "zh-hant" ("fr").
        assertEquals(
            subPick(3),
            TrackSelectionEngine.select(listOf(audio(0, "zh-TW")), subs, prefs).text,
        )
        assertEquals(
            subPick(2),
            TrackSelectionEngine.select(listOf(audio(0, "zh-HK")), subs, prefs).text,
        )
    }

    @Test
    fun rememberedAddonSubtitleMatchesByAddonIdentityHashRegardlessOfListOrder() {
        val subA = TextTrackCandidate(
            ref = TrackRef(1, 0),
            language = "en",
            label = "English",
            external = true,
            externalIdentity = com.velvet.core.model.subtitles.SubtitleOffsetKey.addonTrack("addonA|id1|https://a.invalid/1.srt"),
        )
        val subB = TextTrackCandidate(
            ref = TrackRef(2, 0),
            language = "en",
            label = "English",
            external = true,
            externalIdentity = com.velvet.core.model.subtitles.SubtitleOffsetKey.addonTrack("addonB|id1|https://b.invalid/1.srt"),
        )
        val memory = TitleTrackMemory(
            subtitle = TrackSelectionEngine.rememberSubtitle(listOf(subA, subB), subB),
        )

        // Next play: addons arrive in reversed order (subB first, subA second), with shifted TrackRefs.
        val subBFirst = subB.copy(ref = TrackRef(1, 0))
        val subASecond = subA.copy(ref = TrackRef(2, 0))
        val selection = TrackSelectionEngine.select(
            audio = listOf(audio(0, "ja")),
            text = listOf(subBFirst, subASecond),
            preferences = TrackPreferences(),
            memory = memory,
        )
        assertEquals(
            "remembered addon subtitle must follow its addonId|id|url identity hash, not ordinal 1",
            TextChoice.Track(subBFirst.ref),
            selection.text,
        )
    }

    @Test
    fun savedRegionalPreferencePrefersExactRegionBeforeBroaderFallback() {
        val jaAudio = listOf(audio(0, "ja"))
        val ptPtFirst = listOf(sub(0, "pt-PT"), sub(1, "pt-BR"))
        val ptBrPrefs = TrackPreferences(audioLanguages = listOf("en"), subtitleLanguage = "pt-br")

        // Default subtitle language is pt-br: pt-BR wins even when pt-PT is listed first.
        assertEquals(
            subPick(1),
            TrackSelectionEngine.select(jaAudio, ptPtFirst, ptBrPrefs).text,
        )
        // Without pt-BR, falls back to broader Portuguese (pt-PT).
        assertEquals(
            subPick(1),
            TrackSelectionEngine.select(jaAudio, listOf(sub(0, "en"), sub(1, "pt-PT")), ptBrPrefs).text,
        )
        // Per-audio override saving pt-br also prefers exact pt-BR over earlier pt-PT.
        val overridePrefs = TrackPreferences(
            audioLanguages = listOf("en"),
            subtitleLanguage = "en",
            subtitleLanguageByAudio = mapOf("ja" to "pt-br"),
        )
        assertEquals(
            subPick(1),
            TrackSelectionEngine.select(jaAudio, ptPtFirst, overridePrefs).text,
        )
        // Audio language preference saving pt-br prefers exact pt-BR audio over earlier pt-PT, then falls back.
        val audioPtBr = TrackPreferences(audioLanguages = listOf("pt-br"), subtitleLanguage = "en")
        assertEquals(
            AudioChoice.Track(TrackRef(1, 0)),
            TrackSelectionEngine.select(listOf(audio(0, "pt-PT"), audio(1, "pt-BR")), emptyList(), audioPtBr).audio,
        )
        assertEquals(
            AudioChoice.Track(TrackRef(1, 0)),
            TrackSelectionEngine.select(listOf(audio(0, "en"), audio(1, "pt-PT")), emptyList(), audioPtBr).audio,
        )
        // Script preference zh-hans prefers explicit zh-CN (zh-hans-cn) over untagged zh.
        val zhHansPrefs = TrackPreferences(audioLanguages = listOf("en"), subtitleLanguage = "zh-hans")
        assertEquals(
            subPick(1),
            TrackSelectionEngine.select(jaAudio, listOf(sub(0, "zh"), sub(1, "zh-CN")), zhHansPrefs).text,
        )
    }

    @Test
    fun originalLanguageAudioTrackIsPickedOverEnglishWithSubtitlesEnabledAndRememberedStillWins() {
        val enAtmos = audio(0, "en", output = PASSTHROUGH, atmos = true, channels = 6, codec = "audio/eac3-joc")
        val ja51 = audio(1, "ja", output = PASSTHROUGH, channels = 6, codec = EAC3)
        val jaCommentary = audio(2, "ja", output = PASSTHROUGH, channels = 6, commentary = true, label = "Commentary")
        val ru51 = audio(3, "ru", output = PASSTHROUGH, channels = 6, codec = EAC3)
        val enSub = sub(4, "en", label = "English")

        val prefs = TrackPreferences(audioLanguages = listOf("en", "pl"), subtitleLanguage = "en")

        // Japanese-original anime: Japanese audio beats English Atmos, and English subtitles turn on automatically.
        val jaSelection = TrackSelectionEngine.select(
            audio = listOf(enAtmos, ja51, jaCommentary, ru51),
            text = listOf(enSub),
            preferences = prefs,
            originalLanguage = "ja",
        )
        assertEquals(TrackSelection(pick(1), subPick(4)), jaSelection)

        // When the file has no Japanese track, fall back to user's audio list (English) and spoken subtitle rule (Off).
        val noJaSelection = TrackSelectionEngine.select(
            audio = listOf(enAtmos, ru51),
            text = listOf(enSub),
            preferences = prefs,
            originalLanguage = "ja",
        )
        assertEquals(TrackSelection(pick(0), TextChoice.Off), noJaSelection)

        // A remembered English dub pick still wins over originalLanguage.
        val rememberedEnglish = TitleTrackMemory(
            audio = TrackSelectionEngine.rememberAudio(listOf(enAtmos, ja51), enAtmos),
        )
        val rememberedSelection = TrackSelectionEngine.select(
            audio = listOf(enAtmos, ja51, ru51),
            text = listOf(enSub),
            preferences = prefs,
            memory = rememberedEnglish,
            originalLanguage = "ja",
        )
        assertEquals(TrackSelection(pick(0), TextChoice.Off), rememberedSelection)

        // Unknown originalLanguage behaves identically to today (English Atmos picked).
        val unknownSelection = TrackSelectionEngine.select(
            audio = listOf(enAtmos, ja51, ru51),
            text = listOf(enSub),
            preferences = prefs,
            originalLanguage = null,
        )
        assertEquals(TrackSelection(pick(0), TextChoice.Off), unknownSelection)
    }

    @Test
    fun norwegianCodesUnifyToNoInMetadataNormalizationAndTrackSelection() {
        listOf("no", "nb", "nn", "nor", "nob", "nno", "no-nob", "no-nno", "Norwegian", "Bokmål", "Nynorsk").forEach { raw ->
            assertEquals("normalizeMetadata($raw)", "no", LanguageCodes.normalizeMetadata(raw))
        }
        assertEquals("ja", LanguageCodes.normalizeMetadata("Japanese"))
        assertEquals("de", LanguageCodes.normalizeMetadata("German, French"))
        listOf(null, "", "   ", "und", "xx", "zxx", "N/A", "Unknown", "not-a-lang").forEach { bad ->
            assertEquals("normalizeMetadata($bad) must be null", null, LanguageCodes.normalizeMetadata(bad))
        }

        val enAtmos = audio(0, "en", output = PASSTHROUGH, atmos = true, channels = 6, codec = "audio/eac3-joc")
        val nob51 = audio(1, "no-nob", output = PASSTHROUGH, channels = 6, codec = EAC3)
        val nno51 = audio(2, "nn", output = PASSTHROUGH, channels = 6, codec = EAC3)
        val enSub = sub(3, "en", label = "English")
        val prefs = TrackPreferences(audioLanguages = listOf("en"), subtitleLanguage = "en")

        assertEquals(
            "originalLanguage=no matches Media3 no-nob track",
            TrackSelection(pick(1), subPick(3)),
            TrackSelectionEngine.select(listOf(enAtmos, nob51), listOf(enSub), prefs, originalLanguage = "no"),
        )
        assertEquals(
            "originalLanguage=nb matches nn track via unified no",
            TrackSelection(pick(2), subPick(3)),
            TrackSelectionEngine.select(listOf(enAtmos, nno51), listOf(enSub), prefs, originalLanguage = "nb"),
        )
        // Rare ISO-3 codes and uncommon English names resolve via lazy fallback.
        assertEquals("am", LanguageCodes.normalize("amh"))
        assertEquals("am", LanguageCodes.normalizeMetadata("Amharic"))
    }

    @Test
    fun languageCodesUnicodeWhitespaceAndMultiWordMetadataMatchLocaleExhaustively() {
        // Unicode whitespace padding (NBSP, ideographic space) is trimmed cleanly.
        assertEquals("ja", LanguageCodes.normalizeMetadata("\u00A0Japanese\u00A0"))
        assertEquals("ja", LanguageCodes.normalize("\u00A0jpn\u00A0"))
        assertEquals("de", LanguageCodes.normalizeMetadata(" \u3000German\u00A0, French "))

        // Multi-word non-language phrases must NEVER split on internal space and match a 2-letter code.
        listOf("No Language", "No Audio", "En Route", "De Facto", "It Works", "In Progress", "As Is").forEach { raw ->
            assertEquals("normalizeMetadata($raw) must be null", null, LanguageCodes.normalizeMetadata(raw))
        }

        // Track selection with NBSP-padded Japanese metadata picks Japanese audio + English subs,
        // and "No Language" metadata does NOT override English preference with Norwegian.
        val enAudio = audio(0, "en", output = PASSTHROUGH, channels = 6, codec = EAC3)
        val jaAudio = audio(1, "ja", output = PASSTHROUGH, channels = 6, codec = EAC3)
        val noAudio = audio(2, "no", output = PASSTHROUGH, channels = 6, codec = EAC3)
        val enSub = sub(3, "en", label = "English")
        val prefs = TrackPreferences(audioLanguages = listOf("en"), subtitleLanguage = "en")
        assertEquals(
            TrackSelection(pick(1), subPick(3)),
            TrackSelectionEngine.select(
                listOf(enAudio, jaAudio),
                listOf(enSub),
                prefs,
                originalLanguage = LanguageCodes.normalizeMetadata("\u00A0Japanese\u00A0"),
            ),
        )
        assertEquals(
            TrackSelection(pick(0), TextChoice.Off),
            TrackSelectionEngine.select(
                listOf(enAudio, noAudio),
                listOf(enSub),
                prefs,
                originalLanguage = LanguageCodes.normalizeMetadata("No Language"),
            ),
        )

        // Exhaustive parity check against Locale.getISOLanguages() for every ISO-1, ISO-3, and English display name.
        val legacy = mapOf("iw" to "he", "in" to "id", "ji" to "yi", "nb" to "no", "nn" to "no")
        val bibliographic = mapOf(
            "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my", "chi" to "zh", "cze" to "cs",
            "dut" to "nl", "fre" to "fr", "geo" to "ka", "ger" to "de", "gre" to "el", "ice" to "is",
            "mac" to "mk", "mao" to "mi", "may" to "ms", "per" to "fa", "rum" to "ro", "slo" to "sk",
            "tib" to "bo", "wel" to "cy",
        )
        val expectedByName = buildMap {
            for (code in java.util.Locale.getISOLanguages()) {
                val canonical = legacy[code] ?: code
                val display = java.util.Locale(code).getDisplayLanguage(java.util.Locale.ENGLISH).trim().lowercase(java.util.Locale.ENGLISH)
                if (display.isNotEmpty() && display != code) put(display, canonical)
            }
            put("mandarin", "zh"); put("cantonese", "yue"); put("norwegian", "no")
            put("norwegian bokmål", "no"); put("norwegian bokmal", "no"); put("norwegian nynorsk", "no")
            put("bokmål", "no"); put("bokmal", "no"); put("nynorsk", "no")
            put("castilian", "es"); put("farsi", "fa"); put("flemish", "nl"); put("filipino", "fil"); put("tagalog", "tl")
        }
        val expectedByIso3 = buildMap {
            for (code in java.util.Locale.getISOLanguages()) {
                val iso3 = runCatching { java.util.Locale(code).isO3Language }.getOrNull()
                if (!iso3.isNullOrEmpty()) put(iso3, legacy[code] ?: code)
            }
            putAll(bibliographic)
            put("nob", "no"); put("nno", "no"); put("nor", "no"); put("cmn", "zh"); put("arb", "ar")
        }
        for (code in java.util.Locale.getISOLanguages()) {
            val expected = legacy[code] ?: code
            assertEquals("normalize($code)", expected, LanguageCodes.normalize(code))
            assertEquals("normalizeMetadata($code)", expected, LanguageCodes.normalizeMetadata(code))
        }
        for ((iso3, expected) in expectedByIso3) {
            assertEquals("normalize($iso3)", expected, LanguageCodes.normalize(iso3))
            assertEquals("normalizeMetadata($iso3)", expected, LanguageCodes.normalizeMetadata(iso3))
        }
        for ((name, expected) in expectedByName) {
            assertEquals("normalizeMetadata($name)", expected, LanguageCodes.normalizeMetadata(name))
            assertEquals("normalizeMetadata(NBSP $name NBSP)", expected, LanguageCodes.normalizeMetadata("\u00A0$name\u00A0"))
        }
    }

    @Test
    fun languageFromCountryMapsOnlyUnambiguousCountries() {
        assertEquals("ja", LanguageCodes.languageFromCountry("Japan"))
        assertEquals("ja", LanguageCodes.languageFromCountry("JP"))
        assertEquals("ja", LanguageCodes.languageFromCountry("\u00A0Japan\u00A0"))
        assertEquals("ko", LanguageCodes.languageFromCountry("South Korea"))
        assertEquals("ko", LanguageCodes.languageFromCountry("KR"))
        assertEquals("fr", LanguageCodes.languageFromCountry("France"))
        assertEquals("de", LanguageCodes.languageFromCountry("Germany"))
        assertEquals("de", LanguageCodes.languageFromCountry("Germany, Austria"))
        assertEquals("en", LanguageCodes.languageFromCountry("USA"))
        assertEquals("en", LanguageCodes.languageFromCountry("U.S.A."))
        assertEquals("en", LanguageCodes.languageFromCountry("USA, UK"))
        assertEquals("pl", LanguageCodes.languageFromCountry("Poland"))
        assertEquals("no", LanguageCodes.languageFromCountry("Norway"))
        assertEquals("ja", LanguageCodes.languageFromCountries(listOf("Japan")))

        // Multilingual countries and mixed co-productions must return null rather than guess.
        listOf(
            null, "", "   ", "N/A", "Unknown",
            "Japan, USA", "United States, Japan", "France, United Kingdom", "Japan / South Korea",
            "Canada", "CA", "Switzerland", "CH", "Belgium", "BE", "India", "IN", "Hong Kong", "HK",
            "Singapore", "SG", "South Africa", "ZA",
            "Finland", "FI", "Paraguay", "PY", "Spain", "ES", "China", "CN", "Taiwan", "TW",
            "Israel", "IL", "Ireland", "IE", "New Zealand", "NZ", "USSR", "Czechoslovakia",
            "Japan, Canada", "USA, UnknownLand",
        ).forEach { raw ->
            assertEquals("languageFromCountry($raw) must be null", null, LanguageCodes.languageFromCountry(raw))
        }
        assertEquals(null, LanguageCodes.languageFromCountries(listOf("Japan", "USA")))
        assertEquals("placeholder alongside unambiguous country resolves cleanly", "ja", LanguageCodes.languageFromCountries(listOf("N/A", "Japan")))
        assertEquals("ja", LanguageCodes.languageFromCountry("N/A, Japan"))
        assertEquals("slash-delimited N/A after country", "ja", LanguageCodes.languageFromCountry("Japan / N/A"))
        assertEquals("slash-delimited N/A before country", "ja", LanguageCodes.languageFromCountry("N/A / Japan"))
        assertEquals("compact slash-delimited N/A", "ja", LanguageCodes.languageFromCountry("Japan/N/A"))
        assertEquals("spaced n/a placeholder with slash delimiter", "ja", LanguageCodes.languageFromCountry("Japan / n / a"))
        assertEquals("slash-delimited N/A with co-production stays null", null, LanguageCodes.languageFromCountry("Japan / USA / N/A"))
        assertEquals("only slash-delimited N/A placeholders has no country metadata", false, LanguageCodes.hasCountryMetadata(listOf("N/A / N/A")))
        assertEquals("placeholder alongside co-production still returns null", null, LanguageCodes.languageFromCountries(listOf("N/A", "Japan", "USA")))
        assertEquals("Namibia ISO NA alongside Japan is ambiguous, not placeholder", null, LanguageCodes.languageFromCountries(listOf("NA", "Japan")))

        // Placeholder country values must NOT count as real country metadata (including slash-separated "N/A").
        listOf(
            emptyList(),
            listOf(""),
            listOf("   "),
            listOf("N/A"),
            listOf(" n/a "),
            listOf("N / A"),
            listOf("N.A."),
            listOf("Unknown"),
            listOf("None"),
            listOf("-"),
            listOf("N/A, Unknown"),
        ).forEach { raw ->
            assertEquals("hasCountryMetadata($raw) must be false", false, LanguageCodes.hasCountryMetadata(raw))
        }
        listOf(
            listOf("Japan"),
            listOf("Japan, USA"),
            listOf("Japan/USA"),
            listOf("NA"), // Namibia ISO code is a real country, not "N/A"
            listOf("N/A", "Japan"),
        ).forEach { raw ->
            assertEquals("hasCountryMetadata($raw) must be true", true, LanguageCodes.hasCountryMetadata(raw))
        }

        // Table-driven check for commutative country-evidence join.
        assertEquals(false to null, LanguageCodes.mergeCountryEvidence(false, null, false, null))
        assertEquals(true to "ja", LanguageCodes.mergeCountryEvidence(false, null, true, "ja"))
        assertEquals(true to "ja", LanguageCodes.mergeCountryEvidence(true, "ja", false, null))
        assertEquals(true to "ja", LanguageCodes.mergeCountryEvidence(true, "ja", true, "ja"))
        assertEquals(true to null, LanguageCodes.mergeCountryEvidence(true, "ja", true, "en"))
        assertEquals(true to null, LanguageCodes.mergeCountryEvidence(true, "en", true, "ja"))
        assertEquals(true to null, LanguageCodes.mergeCountryEvidence(true, "ja", true, null))
        assertEquals(true to null, LanguageCodes.mergeCountryEvidence(true, null, true, "ja"))
        assertEquals(true to null, LanguageCodes.mergeCountryEvidence(true, null, false, null))
        assertEquals(true to null, LanguageCodes.mergeCountryEvidence(false, null, true, null))
    }
}
