package com.velvet.core.model.tracks

/**
 * Position of one track in the player's track list: the index of its group and the index of the
 * track inside that group. The player adapter turns it back into a Media3 `TrackSelectionOverride`.
 */
data class TrackRef(val groupIndex: Int, val trackIndex: Int) : Comparable<TrackRef> {
    override fun compareTo(other: TrackRef): Int =
        compareValuesBy(this, other, TrackRef::groupIndex, TrackRef::trackIndex)
}

/** How the device would play an audio track: bit-exact to the AV receiver or TV, or decoded to PCM. */
enum class AudioOutput { PASSTHROUGH, DECODED }

/** One playable audio track as the container and the device describe it. */
data class AudioTrackCandidate(
    val ref: TrackRef,
    val language: String?,
    val label: String? = null,
    val isDefault: Boolean = false,
    val flaggedCommentary: Boolean = false,
    val flaggedDescribesVideo: Boolean = false,
    val output: AudioOutput = AudioOutput.DECODED,
    /** Dolby Atmos in E-AC-3 JOC, the only Atmos carriage the track format identifies. */
    val isAtmos: Boolean = false,
    val channelCount: Int = 0,
)

/** One playable subtitle track; [external] is true for addon subtitles loaded beside the stream. */
data class TextTrackCandidate(
    val ref: TrackRef,
    val language: String?,
    val label: String? = null,
    val isDefault: Boolean = false,
    val flaggedForced: Boolean = false,
    val flaggedHearingImpaired: Boolean = false,
    val flaggedCommentary: Boolean = false,
    val external: Boolean = false,
)

enum class SubtitleMode {
    /** Never select subtitles automatically. */
    OFF,

    /** Only a forced track in the audio's language (on-screen text, foreign dialogue). */
    FORCED_ONLY,

    /** Full subtitles in the first preferred language that has them. */
    PREFERRED_LANGUAGES,
}

data class TrackPreferences(
    /** Audio languages in priority order (ISO 639-1 or 639-2 codes, or BCP 47 tags). */
    val audioLanguages: List<String> = emptyList(),
    /** Subtitle languages in priority order. */
    val subtitleLanguages: List<String> = emptyList(),
    val subtitleMode: SubtitleMode = SubtitleMode.PREFERRED_LANGUAGES,
    /**
     * In [SubtitleMode.PREFERRED_LANGUAGES], pick a forced track in the audio's language before
     * full subtitles, so a viewer who understands the audio sees only the translated parts.
     */
    val forcedForNativeAudio: Boolean = true,
)

/** What the viewer last chose by hand for one series. A remembered choice outranks preferences. */
data class SeriesTrackMemory(
    val audioLanguage: String? = null,
    val subtitle: SubtitleMemory? = null,
)

sealed interface SubtitleMemory {
    /** The viewer turned subtitles off for this series. */
    data object Off : SubtitleMemory

    /** Tracks change id between episodes, so a choice is remembered by what it is. */
    data class Track(
        val language: String?,
        val forced: Boolean,
        val hearingImpaired: Boolean,
        val label: String?,
    ) : SubtitleMemory
}

sealed interface AudioChoice {
    /** No playable audio track: leave the choice to the player. */
    data object PlayerDefault : AudioChoice

    data class Track(val ref: TrackRef) : AudioChoice
}

sealed interface TextChoice {
    data object Off : TextChoice

    data class Track(val ref: TrackRef) : TextChoice
}

data class TrackSelection(val audio: AudioChoice, val text: TextChoice)
