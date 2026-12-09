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
     * Dolby Atmos as known when tracks are chosen: an MP4 E-AC-3 JOC format, or "atmos"/"joc"
     * anywhere in the label (MKV and TrueHD carry no Atmos format until the stream plays).
     */
    val isAtmos: Boolean = false,
    val channelCount: Int = 0,
    /** The sample MIME type, e.g. `audio/true-hd`; part of a remembered pick's identity. */
    val codec: String? = null,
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
    /** Stable hashed identity (`addon:<sha256(addonId|id|url)>`) for addon subtitles; null for embedded tracks. */
    val externalIdentity: String? = null,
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
    val audio: AudioMemory? = null,
    val subtitle: SubtitleMemory? = null,
)

/**
 * A hand-picked audio track, remembered by what it is (track ids move between episodes): language,
 * codec, channels, label, its role (standard, commentary or audio description) and its position among the audio tracks
 * as a last resort. A stereo pick stays stereo.
 */
data class AudioMemory(
    val language: String?,
    val codec: String?,
    val channelCount: Int,
    val label: String?,
    val role: AudioRole,
    val ordinal: Int,
)

/** What an audio track is for; a remembered pick comes back only as a track of the same role. */
enum class AudioRole { STANDARD, COMMENTARY, DESCRIPTION }

sealed interface SubtitleMemory {
    /** The viewer turned subtitles off for this title. */
    data object Off : SubtitleMemory

    /** A hand-picked subtitle track, remembered by what it is: addon identity or flags, then label and source. */
    data class Track(
        val language: String?,
        val forced: Boolean,
        val hearingImpaired: Boolean,
        val label: String?,
        val external: Boolean = false,
        val commentary: Boolean = false,
        /** Position among the subtitle tracks, to tell identical tracks apart; -1 when unknown. */
        val ordinal: Int = -1,
        /** Stable hashed addon identity (`addon:<sha256(addonId|id|url)>`) so addon picks do not depend on list order. */
        val externalIdentity: String? = null,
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

/** One playable audio track announced by the player, with its current selection state. */
data class LiveAudioTrack(
    val ref: TrackRef,
    val candidate: AudioTrackCandidate,
    val selected: Boolean,
)

/**
 * One playable subtitle track announced by the player. [offsetAdjustable] is true only for
 * merge-mode text tracks (SRT, WebVTT, SSA/ASS) handled by Velvet's shifted renderer (Issue #7 D-e).
 */
data class LiveTextTrack(
    val ref: TrackRef,
    val candidate: TextTrackCandidate,
    val selected: Boolean,
    val offsetAdjustable: Boolean,
    val offsetTrackKey: String,
    val mimeType: String? = null,
)

/** Live audio and subtitle tracks currently offered by the player. */
data class PlayerTracks(
    val audio: List<LiveAudioTrack> = emptyList(),
    val text: List<LiveTextTrack> = emptyList(),
) {
    val selectedAudioIndex: Int get() = audio.indexOfFirst { it.selected }
    val selectedAudioTrack: LiveAudioTrack? get() = audio.firstOrNull { it.selected }
    val selectedTextTrack: LiveTextTrack? get() = text.firstOrNull { it.selected }
}
