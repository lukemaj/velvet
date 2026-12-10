package com.velvet.core.model.tracks

/** Automatic audio and subtitle track selection (Issue #7 rules; unchanged behavior). */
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
        return TrackSelection(audioChoice, selectText(text, chosenAudio?.language, preferences, memory))
    }

    fun rememberSubtitle(tracks: List<TextTrackCandidate>, track: TextTrackCandidate?): SubtitleMemory =
        if (track == null) SubtitleMemory.Off
        else SubtitleMemory.Track(
            language = LanguageCodes.fullTag(track.language),
            forced = track.isForced(),
            hearingImpaired = track.isHearingImpaired(),
            label = track.label,
            external = track.external,
            commentary = track.isCommentary(),
            ordinal = tracks.indexOf(track),
            externalIdentity = track.externalIdentity,
        )

    fun rememberAudio(tracks: List<AudioTrackCandidate>, track: AudioTrackCandidate): AudioMemory = AudioMemory(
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
        memory?.audio?.let { rememberedAudio(tracks, it)?.let { found -> return found } }
        if (tracks.isEmpty()) return null
        val eligible = tracks.filter { it.role() == AudioRole.STANDARD }.ifEmpty { tracks }
        for (language in listOfNotNull(memory?.audio?.language, originalLanguage) + preferences.audioLanguages) {
            val pool = matchingLanguage(eligible, language) { it.language }
            if (pool.isNotEmpty()) return bestAudio(pool)
        }
        val anchor = eligible.firstOrNull { it.isDefault } ?: eligible.first()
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
            eligible = { it.role() == memory.role },
            score = {
                (if (label.isNotEmpty() && it.label.normalizedLabel() == label) 4 else 0) +
                    (if (memory.channelCount > 0 && it.channelCount == memory.channelCount) 2 else 0) +
                    (if (memory.codec != null && it.codec == memory.codec) 1 else 0)
            },
            ordinal = memory.ordinal,
            best = ::bestAudio,
        )
    }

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

    private fun bestAudio(pool: List<AudioTrackCandidate>): AudioTrackCandidate = pool.minWith(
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
            val hits = matchingLanguage(tracks.filter { it.isForced() && !it.isCommentary() }, audioLanguage) { it.language }
            hits.firstOrNull { !it.external } ?: hits.firstOrNull()
        } else {
            val forAudio = preferences.subtitleLanguageByAudio.entries
                .mapNotNull { (audio, sub) -> LanguageCodes.overrideSpecificity(audio, audioLanguage).takeIf { it >= 0 }?.let { it to sub } }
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
        return restore(
            tracks = tracks,
            rememberedLanguage = memory.language,
            language = { it.language },
            eligible = { it.isForced() == memory.forced && it.isHearingImpaired() == memory.hearingImpaired && it.isCommentary() == memory.commentary },
            score = { (if (label.isNotEmpty() && it.label.normalizedLabel() == label) 2 else 0) + (if (it.external == memory.external) 1 else 0) },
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
                    compareBy<TextTrackCandidate> { it.isHearingImpaired() }.thenBy { it.external }.thenBy { !it.isDefault }.thenBy { it.ref },
                )
            }
        }
        return null
    }

    private fun <C> matchingLanguage(candidates: List<C>, preferred: String?, language: (C) -> String?): List<C> {
        val compatible = candidates.filter { LanguageCodes.same(language(it), preferred) }
        if (compatible.isEmpty()) return emptyList()
        return compatible.filter { LanguageCodes.satisfies(preferred, language(it)) }.ifEmpty { compatible }
    }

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
