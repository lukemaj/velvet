package com.velvet.core.model.tracks

/**
 * Chooses the audio and subtitle track to start playback with. Rules follow
 * `allecsc/Stremio-Kai` `smart-track-selector/main.lua` (GPL-3.0, @a5a2a37):
 *
 * - A per-series choice the viewer made by hand wins over preferences and over the variant rules
 *   (Kai `check_stored_preference`); tracks are matched by language and traits, not by id.
 * - Audio: the first preferred language that has a track; commentary and audio-description tracks
 *   only when that language has nothing else.
 * - Velvet addition (Spec #1): within the chosen language, a track the device can pass through
 *   beats one it must decode to PCM, so passthrough E-AC-3 JOC Atmos wins over TrueHD decoded by
 *   FFmpeg. Then more channels, then Atmos, then the container's default flag, then track order.
 * - Subtitles: [SubtitleMode.OFF] selects none; [SubtitleMode.FORCED_ONLY] selects only a forced
 *   track in the audio's language (Kai `select_forced_sub_only`); [SubtitleMode.PREFERRED_LANGUAGES]
 *   first tries that forced track when [TrackPreferences.forcedForNativeAudio] is on
 *   (Kai `select_forced_sub_for_native`), then full subtitles by language, preferring standard over
 *   SDH over commentary, then embedded over addon subtitles (Kai `is_better_score`).
 *
 * The result names tracks for the player to select; it never removes tracks from the list.
 */
object TrackSelectionEngine {

    fun select(
        audio: List<AudioTrackCandidate>,
        text: List<TextTrackCandidate>,
        preferences: TrackPreferences,
        memory: SeriesTrackMemory? = null,
    ): TrackSelection {
        val chosenAudio = selectAudio(audio, preferences, memory)
        val audioChoice = chosenAudio?.let { AudioChoice.Track(it.ref) } ?: AudioChoice.PlayerDefault
        val textChoice = selectText(text, chosenAudio?.language, preferences, memory)
        return TrackSelection(audioChoice, textChoice)
    }

    /** What to remember when the viewer picks [track] by hand. */
    fun rememberSubtitle(track: TextTrackCandidate?): SubtitleMemory =
        if (track == null) {
            SubtitleMemory.Off
        } else {
            SubtitleMemory.Track(
                language = LanguageCodes.primary(track.language),
                forced = track.isForced(),
                hearingImpaired = track.isHearingImpaired(),
                label = track.label,
            )
        }

    fun rememberAudio(track: AudioTrackCandidate): String? = LanguageCodes.primary(track.language)

    private fun selectAudio(
        tracks: List<AudioTrackCandidate>,
        preferences: TrackPreferences,
        memory: SeriesTrackMemory?,
    ): AudioTrackCandidate? {
        if (tracks.isEmpty()) return null
        val languages = listOfNotNull(memory?.audioLanguage) + preferences.audioLanguages
        for (language in languages) {
            val pool = tracks.filter { LanguageCodes.same(it.language, language) }
            if (pool.isNotEmpty()) return bestAudio(pool)
        }
        // No preferred language present: stay in the language the container marks as default
        // (or the first standard track's), but still pick the best way to play it.
        val anchor = tracks.firstOrNull { it.isDefault && it.isStandard() }
            ?: tracks.firstOrNull { it.isStandard() }
            ?: tracks.first()
        val anchorLanguage = LanguageCodes.primary(anchor.language)
        return bestAudio(tracks.filter { LanguageCodes.primary(it.language) == anchorLanguage })
    }

    private fun bestAudio(pool: List<AudioTrackCandidate>): AudioTrackCandidate {
        val standard = pool.filter { it.isStandard() }.ifEmpty { pool }
        return standard.minWith(
            compareBy<AudioTrackCandidate> { it.output != AudioOutput.PASSTHROUGH }
                .thenByDescending { it.channelCount }
                .thenBy { !it.isAtmos }
                .thenBy { !it.isDefault }
                .thenBy { it.ref },
        )
    }

    private fun selectText(
        tracks: List<TextTrackCandidate>,
        audioLanguage: String?,
        preferences: TrackPreferences,
        memory: SeriesTrackMemory?,
    ): TextChoice {
        when (val remembered = memory?.subtitle) {
            SubtitleMemory.Off -> return TextChoice.Off
            is SubtitleMemory.Track -> rememberedText(tracks, remembered)?.let { return TextChoice.Track(it.ref) }
            null -> Unit
        }
        val chosen = when (preferences.subtitleMode) {
            SubtitleMode.OFF -> null
            SubtitleMode.FORCED_ONLY -> forcedFor(tracks, audioLanguage)
            SubtitleMode.PREFERRED_LANGUAGES ->
                (if (preferences.forcedForNativeAudio) forcedFor(tracks, audioLanguage) else null)
                    ?: preferredText(tracks, preferences.subtitleLanguages)
        }
        return chosen?.let { TextChoice.Track(it.ref) } ?: TextChoice.Off
    }

    private fun rememberedText(tracks: List<TextTrackCandidate>, memory: SubtitleMemory.Track): TextTrackCandidate? {
        val matching = tracks.filter {
            LanguageCodes.primary(it.language) == LanguageCodes.primary(memory.language) &&
                it.isForced() == memory.forced
        }
        val label = memory.label.normalizedLabel()
        return matching.preferEmbedded { label.isNotEmpty() && it.label.normalizedLabel() == label }
            ?: matching.preferEmbedded { it.isHearingImpaired() == memory.hearingImpaired }
            ?: matching.preferEmbedded { true }
    }

    private fun forcedFor(tracks: List<TextTrackCandidate>, audioLanguage: String?): TextTrackCandidate? =
        tracks.filter { it.isForced() && LanguageCodes.same(it.language, audioLanguage) }.preferEmbedded { true }

    private fun preferredText(tracks: List<TextTrackCandidate>, languages: List<String>): TextTrackCandidate? {
        for (language in languages) {
            val pool = tracks.filter { !it.isForced() && LanguageCodes.same(it.language, language) }
            if (pool.isNotEmpty()) {
                return pool.minWith(
                    compareBy<TextTrackCandidate> { it.variantRank() }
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

    private fun TextTrackCandidate.isHearingImpaired(): Boolean {
        val l = label.normalizedLabel()
        return flaggedHearingImpaired || "sdh" in l || "hearing impaired" in l || "hearing-impaired" in l
    }

    private fun TextTrackCandidate.variantRank(): Int = when {
        flaggedCommentary || "commentary" in label.normalizedLabel() -> 2
        isHearingImpaired() -> 1
        else -> 0
    }

    private fun String?.normalizedLabel(): String = this?.trim()?.lowercase().orEmpty()
}
