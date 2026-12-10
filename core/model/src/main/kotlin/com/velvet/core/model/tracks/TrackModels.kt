package com.velvet.core.model.tracks

data class TrackRef(val groupIndex: Int, val trackIndex: Int) : Comparable<TrackRef> {
    override fun compareTo(other: TrackRef): Int =
        compareValuesBy(this, other, TrackRef::groupIndex, TrackRef::trackIndex)
}

enum class AudioOutput { PASSTHROUGH, DECODED }

data class AudioTrackCandidate(
    val ref: TrackRef,
    val language: String?,
    val label: String? = null,
    val isDefault: Boolean = false,
    val flaggedCommentary: Boolean = false,
    val flaggedDescribesVideo: Boolean = false,
    val output: AudioOutput = AudioOutput.DECODED,
    val isAtmos: Boolean = false,
    val channelCount: Int = 0,
    val codec: String? = null,
)

data class TextTrackCandidate(
    val ref: TrackRef,
    val language: String?,
    val label: String? = null,
    val isDefault: Boolean = false,
    val flaggedForced: Boolean = false,
    val flaggedHearingImpaired: Boolean = false,
    val flaggedCommentary: Boolean = false,
    val external: Boolean = false,
    val externalIdentity: String? = null,
)

data class TrackPreferences(
    val audioLanguages: List<String> = listOf("en", "pl"),
    val spokenLanguages: List<String>? = null,
    val subtitleLanguage: String = "en",
    val subtitleLanguageByAudio: Map<String, String> = emptyMap(),
) {
    val spoken: List<String> get() = spokenLanguages ?: audioLanguages
}

data class TitleTrackMemory(val audio: AudioMemory? = null, val subtitle: SubtitleMemory? = null)

data class AudioMemory(
    val language: String?,
    val codec: String?,
    val channelCount: Int,
    val label: String?,
    val role: AudioRole,
    val ordinal: Int,
)

enum class AudioRole { STANDARD, COMMENTARY, DESCRIPTION }

sealed interface SubtitleMemory {
    data object Off : SubtitleMemory
    data class Track(
        val language: String?,
        val forced: Boolean,
        val hearingImpaired: Boolean,
        val label: String?,
        val external: Boolean = false,
        val commentary: Boolean = false,
        val ordinal: Int = -1,
        val externalIdentity: String? = null,
    ) : SubtitleMemory
}

sealed interface AudioChoice {
    data object PlayerDefault : AudioChoice
    data class Track(val ref: TrackRef) : AudioChoice
}

sealed interface TextChoice {
    data object Off : TextChoice
    data class Track(val ref: TrackRef) : TextChoice
}

data class TrackSelection(val audio: AudioChoice, val text: TextChoice)

data class LiveAudioTrack(val ref: TrackRef, val candidate: AudioTrackCandidate, val selected: Boolean)

data class LiveTextTrack(
    val ref: TrackRef,
    val candidate: TextTrackCandidate,
    val selected: Boolean,
    val offsetAdjustable: Boolean,
    val offsetTrackKey: String,
    val mimeType: String? = null,
)

data class PlayerTracks(
    val audio: List<LiveAudioTrack> = emptyList(),
    val text: List<LiveTextTrack> = emptyList(),
) {
    val selectedAudioIndex: Int get() = audio.indexOfFirst { it.selected }
    val selectedAudioTrack: LiveAudioTrack? get() = audio.firstOrNull { it.selected }
    val selectedTextTrack: LiveTextTrack? get() = text.firstOrNull { it.selected }
}
