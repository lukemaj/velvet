package com.velvet.core.model.tracks

/**
 * Chooses the audio and subtitle track to start playback with, by the rules the user set on
 * Issue #7 (2026-12-09), which replace the Stremio-Kai rule set:
 *
 * - A pick the viewer made by hand for this title (series or movie) wins: audio by its language,
 *   subtitles by label, else by language and forced/SDH traits. A remembered subtitle that this
 *   file does not have falls through to the rules below rather than to another variant.
 * - Audio: the first language in [TrackPreferences.audioLanguages] the file offers. With none of
 *   them present, the language of the file's default track.
 * - Within that language: passthrough Atmos (E-AC-3 JOC or TrueHD) first, then the most channels,
 *   then passthrough before decoding to PCM, the default flag and track order. Commentary and
 *   audio-description tracks are never picked.
 * - Subtitles, when the audio is in a spoken language (or its language is unknown): off, except a
 *   forced track in the audio's language (signs, foreign dialogue).
 * - Otherwise full subtitles in [TrackPreferences.subtitleLanguageByAudio] for that audio language,
 *   else [TrackPreferences.subtitleLanguage]; when the file has neither, the first spoken language it
 *   has. Standard before SDH, embedded before addon; commentary never.
 *
 * The result names tracks for Media3's track selector to select; it never removes tracks.
 */
object TrackSelectionEngine {

    fun select(
        audio: List<AudioTrackCandidate>,
        text: List<TextTrackCandidate>,
        preferences: TrackPreferences,
        memory: TitleTrackMemory? = null,
    ): TrackSelection {
        val chosenAudio = selectAudio(audio, preferences, memory)
        val audioChoice = chosenAudio?.let { AudioChoice.Track(it.ref) } ?: AudioChoice.PlayerDefault
        val textChoice = selectText(text, chosenAudio?.language, preferences, memory)
        return TrackSelection(audioChoice, textChoice)
    }

    /** What to remember when the viewer picks subtitle [track] by hand, or turns subtitles off (null). */
    fun rememberSubtitle(track: TextTrackCandidate?): SubtitleMemory =
        if (track == null) {
            SubtitleMemory.Off
        } else {
            SubtitleMemory.Track(
                language = LanguageCodes.normalize(track.language),
                forced = track.isForced(),
                hearingImpaired = track.isHearingImpaired(),
                label = track.label,
            )
        }

    /** What to remember when the viewer picks audio [track] by hand: its language. */
    fun rememberAudio(track: AudioTrackCandidate): String? = LanguageCodes.normalize(track.language)

    private fun selectAudio(
        tracks: List<AudioTrackCandidate>,
        preferences: TrackPreferences,
        memory: TitleTrackMemory?,
    ): AudioTrackCandidate? {
        val eligible = tracks.filter { it.isStandard() }
        if (eligible.isEmpty()) return null
        val languages = listOfNotNull(memory?.audioLanguage) + preferences.audioLanguages
        for (language in languages) {
            val pool = eligible.filter { LanguageCodes.same(it.language, language) }
            if (pool.isNotEmpty()) return bestAudio(pool)
        }
        val anchor = eligible.firstOrNull { it.isDefault } ?: eligible.first()
        val anchorLanguage = LanguageCodes.normalize(anchor.language)
        return bestAudio(eligible.filter { LanguageCodes.normalize(it.language) == anchorLanguage })
    }

    private fun bestAudio(pool: List<AudioTrackCandidate>): AudioTrackCandidate =
        pool.minWith(
            compareBy<AudioTrackCandidate> { !(it.isAtmos && it.output == AudioOutput.PASSTHROUGH) }
                .thenByDescending { it.channelCount }
                .thenBy { it.output != AudioOutput.PASSTHROUGH }
                .thenBy { !it.isDefault }
                .thenBy { it.ref },
        )

    private fun selectText(
        tracks: List<TextTrackCandidate>,
        audioLanguage: String?,
        preferences: TrackPreferences,
        memory: TitleTrackMemory?,
    ): TextChoice {
        when (val remembered = memory?.subtitle) {
            SubtitleMemory.Off -> return TextChoice.Off
            is SubtitleMemory.Track -> rememberedText(tracks, remembered)?.let { return TextChoice.Track(it.ref) }
            null -> Unit
        }
        val spokenAudio = LanguageCodes.normalize(audioLanguage) == null ||
            preferences.spoken.any { LanguageCodes.same(it, audioLanguage) }
        val chosen = if (spokenAudio) {
            tracks.filter { it.isForced() && LanguageCodes.same(it.language, audioLanguage) }.preferEmbedded { true }
        } else {
            val forAudio = preferences.subtitleLanguageByAudio.entries
                .firstOrNull { (audio, _) -> LanguageCodes.same(audio, audioLanguage) }?.value
            fullSubtitles(tracks, listOf(forAudio ?: preferences.subtitleLanguage) + preferences.spoken)
        }
        return chosen?.let { TextChoice.Track(it.ref) } ?: TextChoice.Off
    }

    private fun rememberedText(tracks: List<TextTrackCandidate>, memory: SubtitleMemory.Track): TextTrackCandidate? {
        val matching = tracks.filter {
            LanguageCodes.normalize(it.language) == LanguageCodes.normalize(memory.language) &&
                it.isForced() == memory.forced
        }
        val label = memory.label.normalizedLabel()
        return matching.preferEmbedded { label.isNotEmpty() && it.label.normalizedLabel() == label }
            ?: matching.preferEmbedded { it.isHearingImpaired() == memory.hearingImpaired && !it.isCommentary() }
    }

    private fun fullSubtitles(tracks: List<TextTrackCandidate>, languages: List<String>): TextTrackCandidate? {
        val eligible = tracks.filter { !it.isForced() && !it.isCommentary() }
        for (language in languages) {
            val pool = eligible.filter { LanguageCodes.same(it.language, language) }
            if (pool.isNotEmpty()) {
                return pool.minWith(
                    compareBy<TextTrackCandidate> { it.isHearingImpaired() }
                        .thenBy { it.external }
                        .thenBy { !it.isDefault }
                        .thenBy { it.ref },
                )
            }
        }
        return null
    }

    private fun List<TextTrackCandidate>.preferEmbedded(predicate: (TextTrackCandidate) -> Boolean): TextTrackCandidate? {
        val hits = filter(predicate)
        return hits.firstOrNull { !it.external } ?: hits.firstOrNull()
    }

    private fun AudioTrackCandidate.isStandard(): Boolean {
        val l = label.normalizedLabel()
        val commentary = flaggedCommentary || "commentary" in l
        val description = flaggedDescribesVideo || "descriptive" in l || "audio description" in l
        return !commentary && !description
    }

    private fun TextTrackCandidate.isForced(): Boolean = flaggedForced || "forced" in label.normalizedLabel()

    private fun TextTrackCandidate.isCommentary(): Boolean = flaggedCommentary || "commentary" in label.normalizedLabel()

    private fun TextTrackCandidate.isHearingImpaired(): Boolean {
        val l = label.normalizedLabel()
        return flaggedHearingImpaired || "sdh" in l || "hearing impaired" in l || "hearing-impaired" in l
    }

    private fun String?.normalizedLabel(): String = this?.trim()?.lowercase().orEmpty()
}
