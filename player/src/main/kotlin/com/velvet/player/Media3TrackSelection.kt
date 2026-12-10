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

/** Translates between Media3 [Tracks] and [com.velvet.core.model.tracks.TrackSelectionEngine]. */
object Media3TrackSelection {
    data class Candidates(val audio: List<AudioTrackCandidate>, val text: List<TextTrackCandidate>)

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
                val f = group.getTrackFormat(trackIndex)
                val ref = TrackRef(groupIndex, trackIndex)
                when (group.type) {
                    C.TRACK_TYPE_AUDIO -> audio += AudioTrackCandidate(
                        ref = ref, language = f.language, label = f.label,
                        isDefault = (f.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
                        flaggedCommentary = (f.roleFlags and C.ROLE_FLAG_COMMENTARY) != 0,
                        flaggedDescribesVideo = (f.roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO) != 0,
                        output = if (isPassthrough(f)) AudioOutput.PASSTHROUGH else AudioOutput.DECODED,
                        isAtmos = f.sampleMimeType == MimeTypes.AUDIO_E_AC3_JOC || f.label?.let(ATMOS_LABEL::containsMatchIn) == true,
                        channelCount = f.channelCount.coerceAtLeast(0), codec = f.sampleMimeType,
                    )
                    C.TRACK_TYPE_TEXT -> text += TextTrackCandidate(
                        ref = ref, language = f.language, label = f.label,
                        isDefault = (f.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
                        flaggedForced = (f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0,
                        flaggedHearingImpaired = (f.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0,
                        flaggedCommentary = (f.roleFlags and C.ROLE_FLAG_COMMENTARY) != 0,
                        external = isExternal(f), externalIdentity = externalIdentity(f),
                    )
                }
            }
        }
        return Candidates(audio, text)
    }

    fun applyTo(parameters: TrackSelectionParameters, tracks: Tracks, selection: TrackSelection): TrackSelectionParameters {
        val b = parameters.buildUpon()
        when (val audio = selection.audio) {
            AudioChoice.PlayerDefault -> Unit
            is AudioChoice.Track -> b.clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .setOverrideForType(tracks.overrideFor(audio.ref, C.TRACK_TYPE_AUDIO))
        }
        when (val text = selection.text) {
            TextChoice.Off -> b.clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            is TextChoice.Track -> b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setOverrideForType(tracks.overrideFor(text.ref, C.TRACK_TYPE_TEXT))
        }
        return b.build()
    }

    private val ATMOS_LABEL = Regex("""atmos|joc""", RegexOption.IGNORE_CASE)

    private fun Tracks.overrideFor(ref: TrackRef, type: Int): TrackSelectionOverride {
        val group = groups.getOrNull(ref.groupIndex)
        require(group != null && group.type == type && ref.trackIndex in 0 until group.length) {
            "$ref is not a track of type $type in these tracks"
        }
        return TrackSelectionOverride(group.mediaTrackGroup, ref.trackIndex)
    }
}
