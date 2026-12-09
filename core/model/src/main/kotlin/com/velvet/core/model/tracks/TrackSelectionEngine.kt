package com.velvet.core.model.tracks

/**
 * Chooses the audio and subtitle track to start playback with, by the rules the user set on
 * Issue #7 (2026-12-09), which replace the Stremio-Kai rule set:
 *
 * - A pick the viewer made by hand for this title (series or movie) wins. Audio is found by
 *   language, codec, channels and label, then codec and channels, then channels, then its position;
 *   with none of those, its language leads the list. Subtitles are found by language and the
 *   forced and SDH flags first, then label and source; a remembered subtitle this file does not
 *   have falls through to the rules below rather than to another variant.
 * - Audio: the first language in [TrackPreferences.audioLanguages] the file offers. With none of
 *   them present, the language of the file's default track.
 * - Within that language: passthrough Atmos first (E-AC-3 JOC by format in MP4, otherwise "Atmos" or
 *   "JOC" in the label), then the most channels, then the codec (TrueHD, DTS-HD, E-AC-3, DTS, AC-3,
 *   AAC), then passthrough before decoding to PCM, the default flag and track order. Commentary and
 *   audio-description tracks (flag or label) are never picked automatically while the file has any
 *   other track; when they are all it has, the best of them plays, since silence is worse and the
 *   subtitle rule needs an audio language. A remembered commentary or description pick the file
 *   lacks falls back to these rules, so to a standard track whenever there is one.
 * - Subtitles, when the audio is in a spoken language (or its language is unknown): off, except a
 *   forced track in the audio's language (signs, foreign dialogue). Forced means the flag or the
 *   whole word in the label ("non-forced" is not); a commentary track is never the forced one.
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

    /** What to remember when the viewer picks subtitle [track] from [tracks] by hand, or turns subtitles off (null). */
    fun rememberSubtitle(tracks: List<TextTrackCandidate>, track: TextTrackCandidate?): SubtitleMemory =
        if (track == null) {
            SubtitleMemory.Off
        } else {
            SubtitleMemory.Track(
                language = LanguageCodes.fullTag(track.language),
                forced = track.isForced(),
                hearingImpaired = track.isHearingImpaired(),
                label = track.label,
                external = track.external,
                commentary = track.isCommentary(),
                ordinal = tracks.indexOf(track),
            )
        }

    /** What to remember when the viewer picks audio [track] by hand from [tracks]. */
    fun rememberAudio(tracks: List<AudioTrackCandidate>, track: AudioTrackCandidate): AudioMemory =
        AudioMemory(
            language = LanguageCodes.fullTag(track.language),
            codec = track.codec,
            channelCount = track.channelCount,
            label = track.label,
            role = track.role(),
            ordinal = tracks.indexOf(track),
        )

    private fun selectAudio(
        tracks: List<AudioTrackCandidate>,
        preferences: TrackPreferences,
        memory: TitleTrackMemory?,
    ): AudioTrackCandidate? {
        memory?.audio?.let { remembered -> rememberedAudio(tracks, remembered)?.let { return it } }
        if (tracks.isEmpty()) return null
        // A remembered commentary or description pick this file lacks falls back to these rules:
        // standard tracks first. Commentary and audio description only when the file has nothing
        // else, sound beating silence, and so that the subtitle rule always knows the audio language.
        val eligible = tracks.filter { it.isStandard() }.ifEmpty { tracks }
        val languages = listOfNotNull(memory?.audio?.language) + preferences.audioLanguages
        for (language in languages) {
            val pool = eligible.filter { LanguageCodes.same(it.language, language) }
            if (pool.isNotEmpty()) return bestAudio(pool)
        }
        val anchor = eligible.firstOrNull { it.isDefault } ?: eligible.first()
        val anchorLanguage = LanguageCodes.normalize(anchor.language)
        return bestAudio(eligible.filter { LanguageCodes.normalize(it.language) == anchorLanguage })
    }

    private fun rememberedAudio(tracks: List<AudioTrackCandidate>, memory: AudioMemory): AudioTrackCandidate? {
        val label = memory.label.normalizedLabel()
        val tiers: List<(AudioTrackCandidate) -> Boolean> = listOf(
            { it.codec == memory.codec && it.channelCount == memory.channelCount && it.label.normalizedLabel() == label },
            { it.codec == memory.codec && it.channelCount == memory.channelCount },
            { it.channelCount == memory.channelCount },
        )
        // The full tag first (pt-BR is not pt-PT), the base language only as a fallback; only tracks
        // of the same role, so a normal pick never comes back as commentary or description.
        for (sameLanguage in sameLanguageFirstFull(tracks, memory.language) { it.language }) {
            val sameKind = sameLanguage.filter { it.role() == memory.role }
            for (tier in tiers) {
                val hits = sameKind.filter(tier)
                // Among identical tracks, the position the viewer picked.
                if (hits.isNotEmpty()) return hits.firstOrNull { tracks.indexOf(it) == memory.ordinal } ?: hits.first()
            }
            tracks.getOrNull(memory.ordinal)?.takeIf { it in sameKind }?.let { return it }
        }
        return null
    }

    /** Tracks whose full tag equals [remembered], then those sharing only its base language. */
    private fun <C> sameLanguageFirstFull(tracks: List<C>, remembered: String?, language: (C) -> String?): List<List<C>> {
        val full = tracks.filter { LanguageCodes.fullTag(language(it)) == LanguageCodes.fullTag(remembered) }
        val base = tracks.filter { it !in full && LanguageCodes.baseLanguage(language(it)) == LanguageCodes.baseLanguage(remembered) }
        return listOf(full, base)
    }

    private fun bestAudio(pool: List<AudioTrackCandidate>): AudioTrackCandidate =
        pool.minWith(
            compareBy<AudioTrackCandidate> { !(it.isAtmos && it.output == AudioOutput.PASSTHROUGH) }
                .thenByDescending { it.channelCount }
                .thenBy { codecRank(it.codec) }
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
            tracks.filter { it.isForced() && !it.isCommentary() && LanguageCodes.same(it.language, audioLanguage) }
                .preferEmbedded { true }
        } else {
            val forAudio = preferences.subtitleLanguageByAudio.entries
                .firstOrNull { (audio, _) -> LanguageCodes.same(audio, audioLanguage) }?.value
            fullSubtitles(tracks, listOf(forAudio ?: preferences.subtitleLanguage) + preferences.spoken)
        }
        return chosen?.let { TextChoice.Track(it.ref) } ?: TextChoice.Off
    }

    private fun rememberedText(tracks: List<TextTrackCandidate>, memory: SubtitleMemory.Track): TextTrackCandidate? {
        val label = memory.label.normalizedLabel()
        val sameLabel: (TextTrackCandidate) -> Boolean = { label.isNotEmpty() && it.label.normalizedLabel() == label }
        val tiers: List<(TextTrackCandidate) -> Boolean> = listOf(
            { sameLabel(it) && it.external == memory.external },
            sameLabel,
            { it.external == memory.external },
            { true },
        )
        // The full tag first (zh-Hant is not zh-Hans), the base language only as a fallback.
        for (sameLanguage in sameLanguageFirstFull(tracks, memory.language) { it.language }) {
            val matching = sameLanguage.filter {
                it.isForced() == memory.forced &&
                    it.isHearingImpaired() == memory.hearingImpaired &&
                    it.isCommentary() == memory.commentary
            }
            for (tier in tiers) {
                val hits = matching.filter(tier)
                if (hits.isNotEmpty()) return hits.firstOrNull { tracks.indexOf(it) == memory.ordinal } ?: hits.first()
            }
        }
        return null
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

    /** At equal channels: TrueHD, DTS-HD (MA, DTS:X), E-AC-3, DTS, AC-3, AAC, then anything else. */
    private fun codecRank(codec: String?): Int = when (codec) {
        "audio/true-hd" -> 0
        "audio/vnd.dts.hd", "audio/vnd.dts.uhd;profile=p2" -> 1
        "audio/eac3", "audio/eac3-joc" -> 2
        "audio/vnd.dts" -> 3
        "audio/ac3" -> 4
        "audio/mp4a-latm" -> 5
        else -> 6
    }

    private fun AudioTrackCandidate.role(): AudioRole {
        val l = label.normalizedLabel()
        return when {
            flaggedDescribesVideo || "descriptive" in l || "audio description" in l -> AudioRole.DESCRIPTION
            flaggedCommentary || "commentary" in l -> AudioRole.COMMENTARY
            else -> AudioRole.STANDARD
        }
    }

    private fun AudioTrackCandidate.isStandard(): Boolean = role() == AudioRole.STANDARD

    private val forcedWord = Regex("""\bforced\b""")
    private val notForced = Regex("""\b(non|not|un)[\s-]?forced\b""")

    private fun TextTrackCandidate.isForced(): Boolean {
        val l = label.normalizedLabel()
        return flaggedForced || (forcedWord.containsMatchIn(l) && !notForced.containsMatchIn(l))
    }

    private fun TextTrackCandidate.isCommentary(): Boolean = flaggedCommentary || "commentary" in label.normalizedLabel()

    private fun TextTrackCandidate.isHearingImpaired(): Boolean {
        val l = label.normalizedLabel()
        return flaggedHearingImpaired || "sdh" in l || "hearing impaired" in l || "hearing-impaired" in l
    }

    private fun String?.normalizedLabel(): String = this?.trim()?.lowercase().orEmpty()
}
