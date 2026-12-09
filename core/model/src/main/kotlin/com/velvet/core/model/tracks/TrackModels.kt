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
    /**
     * Dolby Atmos (E-AC-3 JOC or TrueHD). Media3 marks only MP4 E-AC-3 JOC by format; for MKV and
     * TrueHD the adapter reads it from the track label.
     */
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

/** The viewer's language settings (Issue #7, user decision 2026-12-09). */
data class TrackPreferences(
    /** Audio languages in priority order: the first one the file offers wins. */
    val audioLanguages: List<String> = listOf("en", "pl"),
    /** Languages the viewer speaks; null means the same as [audioLanguages]. */
    val spokenLanguages: List<String>? = null,
    /** Subtitles for audio in a language the viewer does not speak. */
    val subtitleLanguage: String = "en",
    /** Per audio language, the subtitle language to use instead of [subtitleLanguage] (e.g. "ko" to "en"). */
    val subtitleLanguageByAudio: Map<String, String> = emptyMap(),
) {
    val spoken: List<String> get() = spokenLanguages ?: audioLanguages
}

/**
 * What the viewer last picked by hand for one title (a series or a movie). A remembered choice wins
 * over the settings next time.
 */
data class TitleTrackMemory(
    val audioLanguage: String? = null,
    val subtitle: SubtitleMemory? = null,
)

sealed interface SubtitleMemory {
    /** The viewer turned subtitles off for this title. */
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
