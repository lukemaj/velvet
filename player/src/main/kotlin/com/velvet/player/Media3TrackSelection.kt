package com.velvet.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import com.velvet.core.model.tracks.AudioChoice
import com.velvet.core.model.tracks.AudioOutput
import com.velvet.core.model.tracks.AudioTrackCandidate
import com.velvet.core.model.tracks.TextChoice
import com.velvet.core.model.tracks.TextTrackCandidate
import com.velvet.core.model.tracks.TrackRef
import com.velvet.core.model.tracks.TrackSelection

/**
 * Translates between Media3's [Tracks] and [com.velvet.core.model.tracks.TrackSelectionEngine]:
 * [candidates] describes the playable tracks, and [applyTo] turns the engine's choice into
 * [TrackSelectionOverride]s on the selector's parameters. Every track stays in the list; the
 * player's `DefaultTrackSelector` does the selecting.
 */
object Media3TrackSelection {

    data class Candidates(val audio: List<AudioTrackCandidate>, val text: List<TextTrackCandidate>)

    /**
     * @param isPassthrough whether the audio sink can send this format bit-exact to the TV or
     *   receiver (from `AudioCapabilities.isPassthroughPlaybackSupported`); otherwise FFmpeg decodes it.
     * @param isExternal whether a text format came from an addon subtitle loaded beside the stream.
     */
    fun candidates(
        tracks: Tracks,
        isPassthrough: (Format) -> Boolean,
        isExternal: (Format) -> Boolean = { false },
        externalIdentity: (Format) -> String? = { null },
    ): Candidates {
        val audio = mutableListOf<AudioTrackCandidate>()
        val text = mutableListOf<TextTrackCandidate>()
        tracks.groups.forEachIndexed { groupIndex, group ->
            for (trackIndex in 0 until group.length) {
                if (!group.isTrackSupported(trackIndex)) continue
                val format = group.getTrackFormat(trackIndex)
                val ref = TrackRef(groupIndex, trackIndex)
                when (group.type) {
                    C.TRACK_TYPE_AUDIO -> audio += AudioTrackCandidate(
                        ref = ref,
                        language = format.language,
                        label = format.label,
                        isDefault = (format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
                        flaggedCommentary = (format.roleFlags and C.ROLE_FLAG_COMMENTARY) != 0,
                        flaggedDescribesVideo = (format.roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO) != 0,
                        output = if (isPassthrough(format)) AudioOutput.PASSTHROUGH else AudioOutput.DECODED,
                        // When tracks are chosen only MP4 marks E-AC-3 JOC by format (MKV's is
                        // upgraded later, for passthrough, as it plays); otherwise the label tells.
                        isAtmos = format.sampleMimeType == MimeTypes.AUDIO_E_AC3_JOC ||
                            format.label?.let { ATMOS_LABEL.containsMatchIn(it) } == true,
                        channelCount = format.channelCount.coerceAtLeast(0),
                        codec = format.sampleMimeType,
                    )
                    C.TRACK_TYPE_TEXT -> text += TextTrackCandidate(
                        ref = ref,
                        language = format.language,
                        label = format.label,
                        isDefault = (format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
                        flaggedForced = (format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0,
                        flaggedHearingImpaired = (format.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0,
                        flaggedCommentary = (format.roleFlags and C.ROLE_FLAG_COMMENTARY) != 0,
                        external = isExternal(format),
                        externalIdentity = externalIdentity(format),
                    )
                }
            }
        }
        return Candidates(audio, text)
    }

    /** [parameters] with overrides that make the selector pick [selection] from [tracks]. */
    fun applyTo(
        parameters: TrackSelectionParameters,
        tracks: Tracks,
        selection: TrackSelection,
    ): TrackSelectionParameters {
        val builder = parameters.buildUpon()
        when (val audio = selection.audio) {
            AudioChoice.PlayerDefault -> Unit
            is AudioChoice.Track -> builder
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .setOverrideForType(tracks.overrideFor(audio.ref, C.TRACK_TYPE_AUDIO))
        }
        when (val text = selection.text) {
            TextChoice.Off -> builder
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            is TextChoice.Track -> builder
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setOverrideForType(tracks.overrideFor(text.ref, C.TRACK_TYPE_TEXT))
        }
        return builder.build()
    }

    // A substring, not a word: labels run it together ("DDPAtmos", "Atmos7.1", "TrueHD.Atmos").
    private val ATMOS_LABEL = Regex("""atmos|joc""", RegexOption.IGNORE_CASE)

    private fun Tracks.overrideFor(ref: TrackRef, type: Int): TrackSelectionOverride {
        val group = groups.getOrNull(ref.groupIndex)
        require(group != null && group.type == type && ref.trackIndex in 0 until group.length) {
            "$ref is not a track of type $type in these tracks"
        }
        return TrackSelectionOverride(group.mediaTrackGroup, ref.trackIndex)
    }
}
