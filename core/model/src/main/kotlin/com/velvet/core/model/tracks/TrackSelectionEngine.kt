package com.velvet.core.model.tracks

/**
 * Chooses the audio and subtitle track to start playback with, by the rules the user set on
 * Issue #7 (2026-12-09), which replace the Stremio-Kai rule set:
 *
 * - A pick the viewer made by hand for this title (series or movie) wins. Audio is found by
 *   language, then the track matching most of the remembered label, channels and codec (the label
 *   counting most), then its position; with none in that language, its language leads the list.
 *   Subtitles are found by language and the forced and SDH flags first, then label and source; a
 *   remembered subtitle this file does not have falls through to the rules below rather than to
 *   another variant.
 * - Audio: the first language in [TrackPreferences.audioLanguages] the file offers. With none of
 *   them present, the language of the file's default track (same language, any region or a
 *   compatible script).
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
        originalLanguage: String? = null,
    ): TrackSelection {
        val chosenAudio = selectAudio(audio, preferences, memory, originalLanguage)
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
                externalIdentity = track.externalIdentity,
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
        originalLanguage: String?,
    ): AudioTrackCandidate? {
        memory?.audio?.let { remembered -> rememberedAudio(tracks, remembered)?.let { return it } }
        if (tracks.isEmpty()) return null
        // A remembered commentary or description pick this file lacks falls back to these rules:
        // standard tracks first. Commentary and audio description only when the file has nothing
        // else, sound beating silence, and so that the subtitle rule always knows the audio language.
        val eligible = tracks.filter { it.isStandard() }.ifEmpty { tracks }
        // Remembered language first (if the exact track was absent), then the title's original
        // language (Issue #26), then the user's ordered audio-language list.
        val languages = listOfNotNull(memory?.audio?.language, originalLanguage) + preferences.audioLanguages
        for (language in languages) {
            val pool = matchingLanguage(eligible, language) { it.language }
            if (pool.isNotEmpty()) return bestAudio(pool)
        }
        val anchor = eligible.firstOrNull { it.isDefault } ?: eligible.first()
        // The same loose match as the language list; an undetermined default groups with the other undetermined tracks.
        val group = if (LanguageCodes.normalize(anchor.language) == null) {
            eligible.filter { LanguageCodes.normalize(it.language) == null }
        } else {
            eligible.filter { LanguageCodes.same(it.language, anchor.language) }
        }
        return bestAudio(group)
    }

    private fun rememberedAudio(tracks: List<AudioTrackCandidate>, memory: AudioMemory): AudioTrackCandidate? {
        val label = memory.label.normalizedLabel()
        return restore(
            tracks = tracks,
            rememberedLanguage = memory.language,
            language = { it.language },
            // Only tracks of the same role: a normal pick never comes back as commentary or description.
            eligible = { it.role() == memory.role },
            // The label says most about which mix it was; channels outweigh the codec.
            // A missing remembered label, channel count, or codec earns nothing.
            score = {
                (if (label.isNotEmpty() && it.label.normalizedLabel() == label) 4 else 0) +
                    (if (memory.channelCount > 0 && it.channelCount == memory.channelCount) 2 else 0) +
                    (if (memory.codec != null && it.codec == memory.codec) 1 else 0)
            },
            ordinal = memory.ordinal,
            best = ::bestAudio,
        )
    }

    /**
     * The one contract for restoring a remembered pick, audio and subtitles alike:
     * 1. Tracks whose full tag (language, script, region, variants) equals the remembered one win,
     *    whatever their codec or channels: a pt-BR stereo pick plays pt-BR 5.1 over pt-PT stereo.
     * 2. Otherwise tracks of the same language and a compatible script (region or variant differs:
     *    zh-Hant-TW and zh-Hant-HK, pt and pt-BR either way).
     * 3. Another script (zh-Hant vs zh-Hans) or language never: the rules decide instead.
     * A remembered bare language ("pt", from an older row) takes groups 1 and 2 together. Within the
     * group, the tracks matching the most remembered attributes ([score]), then the remembered
     * position, then [best].
     */
    private fun <C> restore(
        tracks: List<C>,
        rememberedLanguage: String?,
        language: (C) -> String?,
        eligible: (C) -> Boolean,
        score: (C) -> Int,
        ordinal: Int,
        best: (List<C>) -> C,
    ): C? {
        val candidates = tracks.filter(eligible)
        val exact = candidates.filter { LanguageCodes.match(rememberedLanguage, language(it)) == LanguageCodes.Match.EXACT }
        val compatible = candidates.filter { LanguageCodes.match(rememberedLanguage, language(it)) == LanguageCodes.Match.COMPATIBLE }
        val groups = if (LanguageCodes.isBareLanguage(rememberedLanguage)) listOf(exact + compatible) else listOf(exact, compatible)
        for (group in groups) {
            if (group.isEmpty()) continue
            val top = group.maxOf(score)
            val closest = group.filter { score(it) == top }
            return closest.firstOrNull { tracks.indexOf(it) == ordinal } ?: best(closest)
        }
        return null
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
            matchingLanguage(tracks.filter { it.isForced() && !it.isCommentary() }, audioLanguage) { it.language }
                .preferEmbedded { true }
        } else {
            val forAudio = preferences.subtitleLanguageByAudio.entries
                .mapNotNull { (audio, sub) ->
                    val rank = LanguageCodes.overrideSpecificity(audio, audioLanguage)
                    if (rank >= 0) rank to sub else null
                }
                .maxByOrNull { it.first }
                ?.second
            fullSubtitles(tracks, listOf(forAudio ?: preferences.subtitleLanguage) + preferences.spoken)
        }
        return chosen?.let { TextChoice.Track(it.ref) } ?: TextChoice.Off
    }

    private fun rememberedText(tracks: List<TextTrackCandidate>, memory: SubtitleMemory.Track): TextTrackCandidate? {
        if (memory.external && !memory.externalIdentity.isNullOrBlank()) {
            tracks.firstOrNull { it.external && it.externalIdentity == memory.externalIdentity }?.let { return it }
        }
        val label = memory.label.normalizedLabel()
        val sameLabel: (TextTrackCandidate) -> Boolean = { label.isNotEmpty() && it.label.normalizedLabel() == label }
        return restore(
            tracks = tracks,
            rememberedLanguage = memory.language,
            language = { it.language },
            eligible = {
                it.isForced() == memory.forced &&
                    it.isHearingImpaired() == memory.hearingImpaired &&
                    it.isCommentary() == memory.commentary
            },
            score = { (if (sameLabel(it)) 2 else 0) + (if (it.external == memory.external) 1 else 0) },
            ordinal = memory.ordinal,
            best = { it.first() },
        )
    }

    private fun fullSubtitles(tracks: List<TextTrackCandidate>, languages: List<String>): TextTrackCandidate? {
        val eligible = tracks.filter { !it.isForced() && !it.isCommentary() }
        for (language in languages) {
            val pool = matchingLanguage(eligible, language) { it.language }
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

    private fun <C> matchingLanguage(
        candidates: List<C>,
        preferred: String?,
        language: (C) -> String?,
    ): List<C> {
        val compatible = candidates.filter { LanguageCodes.same(language(it), preferred) }
        if (compatible.isEmpty()) return emptyList()
        val exact = compatible.filter { LanguageCodes.satisfies(preferred, language(it)) }
        return exact.ifEmpty { compatible }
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
