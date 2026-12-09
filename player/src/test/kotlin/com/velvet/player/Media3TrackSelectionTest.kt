package com.velvet.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.tracks.AudioChoice
import com.velvet.core.model.tracks.AudioOutput
import com.velvet.core.model.tracks.TextChoice
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.core.model.tracks.TrackRef
import com.velvet.core.model.tracks.TrackSelectionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Runs the engine's choice through a real [DefaultTrackSelector] for an MKV-like track list:
 * TrueHD Atmos 7.1 (default flag, decoded to PCM on this device), E-AC-3 Atmos 5.1 (passthrough),
 * a commentary track and English SDH, full and forced subtitles.
 */
@RunWith(RobolectricTestRunner::class)
class Media3TrackSelectionTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    // An MKV-like file: Media3's Matroska extractor reports E-AC-3 Atmos as plain audio/eac3, so
    // Atmos is known only from the label; TrueHD Atmos likewise.
    private val trueHd = Format.Builder().setId("a-truehd").setSampleMimeType(MimeTypes.AUDIO_TRUEHD)
        .setLanguage("en").setChannelCount(8).setLabel("TrueHD Atmos 7.1").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
    private val eac3Atmos = Format.Builder().setId("a-eac3").setSampleMimeType(MimeTypes.AUDIO_E_AC3)
        .setLanguage("en").setChannelCount(6).setLabel("DDP 5.1 Atmos").build()
    private val commentary = Format.Builder().setId("a-commentary").setSampleMimeType(MimeTypes.AUDIO_AC3)
        .setLanguage("en").setChannelCount(2).setLabel("Commentary").build()
    private val sdhSubs = Format.Builder().setId("t-sdh").setSampleMimeType(MimeTypes.APPLICATION_SUBRIP)
        .setLanguage("en").setLabel("English SDH").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
    private val fullSubs = Format.Builder().setId("t-full").setSampleMimeType(MimeTypes.APPLICATION_SUBRIP)
        .setLanguage("en").build()
    private val forcedSubs = Format.Builder().setId("t-forced").setSampleMimeType(MimeTypes.APPLICATION_SUBRIP)
        .setLanguage("en").setSelectionFlags(C.SELECTION_FLAG_FORCED).build()

    // Group 3 holds two subtitle tracks, so a pick of its second track exercises a nonzero index.
    private val trackGroups = listOf(
        TrackGroup("a-truehd", trueHd),
        TrackGroup("a-eac3", eac3Atmos),
        TrackGroup("a-commentary", commentary),
        TrackGroup("t-en", sdhSubs, fullSubs),
        TrackGroup("t-forced", forcedSubs),
    )
    private val tracks = Tracks(
        trackGroups.map { g -> Tracks.Group(g, false, IntArray(g.length) { C.FORMAT_HANDLED }, BooleanArray(g.length)) },
    )

    private fun passthrough(format: Format) = format.sampleMimeType in setOf(MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_AC3)

    private class Renderer(private val type: Int) : RendererCapabilities {
        override fun getName() = "stub-$type"
        override fun getTrackType() = type
        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
            if (MimeTypes.getTrackType(format.sampleMimeType) == type) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE,
        )
        override fun supportsMixedMimeTypeAdaptation() = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
    }

    /** The format the selector picks per renderer: index 0 audio, index 1 text. */
    private fun newSelector() = DefaultTrackSelector(context).also {
        it.init({}, DefaultBandwidthMeter.getSingletonInstance(context))
    }

    private fun selectWith(selector: DefaultTrackSelector): List<Format?> {
        val result = selector.selectTracks(
            arrayOf(Renderer(C.TRACK_TYPE_AUDIO), Renderer(C.TRACK_TYPE_TEXT)),
            TrackGroupArray(*trackGroups.toTypedArray()),
            MediaSource.MediaPeriodId(Any()),
            Timeline.EMPTY,
        )
        return result.selections.map { it?.getFormat(0) }
    }

    @Test
    fun candidatesDescribeFlagsLabelsAndOutput() {
        val candidates = Media3TrackSelection.candidates(tracks, ::passthrough, isExternal = { it.id == "t-full" })
        assertEquals(listOf(TrackRef(0, 0), TrackRef(1, 0), TrackRef(2, 0)), candidates.audio.map { it.ref })
        val (hd, atmos, comm) = candidates.audio
        assertEquals(AudioOutput.DECODED, hd.output)
        assertTrue(hd.isDefault && hd.channelCount == 8 && hd.isAtmos)
        assertEquals(AudioOutput.PASSTHROUGH, atmos.output)
        assertTrue(atmos.isAtmos && atmos.channelCount == 6)
        assertTrue(!comm.isAtmos && comm.label == "Commentary")
        assertEquals(listOf(TrackRef(3, 0), TrackRef(3, 1), TrackRef(4, 0)), candidates.text.map { it.ref })
        val (sdh, full, forced) = candidates.text
        assertTrue(sdh.isDefault && !sdh.flaggedForced && sdh.label == "English SDH")
        assertTrue(full.external && !full.flaggedForced)
        assertTrue(forced.flaggedForced && !forced.external)
    }

    @Test
    fun atmosLabelsRunTogetherStillCount() {
        val labels = listOf("DDPAtmos", "Atmos7.1", "TrueHD.Atmos", "DD+JOC 5.1", "Dolby Digital Plus 5.1", null)
        val groups = labels.mapIndexed { i, label ->
            val format = Format.Builder().setId("a$i").setSampleMimeType(MimeTypes.AUDIO_E_AC3).setLanguage("en").setChannelCount(6).setLabel(label).build()
            Tracks.Group(TrackGroup("a$i", format), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false))
        }
        val audio = Media3TrackSelection.candidates(Tracks(groups), ::passthrough).audio
        assertEquals(listOf(true, true, true, true, false, false), audio.map { it.isAtmos })
    }

    @Test
    fun unsupportedTracksAreNotCandidates() {
        val partly = Tracks(
            trackGroups.mapIndexed { i, g ->
                Tracks.Group(g, false, IntArray(g.length) { if (i == 1) C.FORMAT_UNSUPPORTED_SUBTYPE else C.FORMAT_HANDLED }, BooleanArray(g.length))
            },
        )
        val audio = Media3TrackSelection.candidates(partly, ::passthrough).audio
        assertEquals(listOf(TrackRef(0, 0), TrackRef(2, 0)), audio.map { it.ref })
    }

    @Test
    fun withoutOverridesTheStockSelectorPicksTrueHd() {
        // The baseline the engine must change: the default flag and channel count win in Media3.
        assertEquals(trueHd, selectWith(newSelector())[0])
    }

    @Test
    fun spokenAudioGetsPassthroughAtmosAndForcedSubtitlesThroughTheSelector() {
        val candidates = Media3TrackSelection.candidates(tracks, ::passthrough)
        val selection = TrackSelectionEngine.select(candidates.audio, candidates.text, TrackPreferences())
        assertEquals(AudioChoice.Track(TrackRef(1, 0)), selection.audio)
        assertEquals(TextChoice.Track(TrackRef(4, 0)), selection.text)

        val selector = newSelector()
        selector.setParameters(Media3TrackSelection.applyTo(selector.parameters, tracks, selection))
        assertEquals(listOf(eac3Atmos, forcedSubs), selectWith(selector))
    }

    @Test
    fun unspokenAudioGetsFullSubtitlesFromAMultiTrackGroup() {
        val candidates = Media3TrackSelection.candidates(tracks, ::passthrough)
        val selection = TrackSelectionEngine.select(candidates.audio, candidates.text, TrackPreferences(spokenLanguages = listOf("pl")))
        assertEquals(TextChoice.Track(TrackRef(3, 1)), selection.text)

        val selector = newSelector()
        selector.setParameters(Media3TrackSelection.applyTo(selector.parameters, tracks, selection))
        assertEquals(listOf(eac3Atmos, fullSubs), selectWith(selector))

        val off = selection.copy(text = TextChoice.Off)
        selector.setParameters(Media3TrackSelection.applyTo(selector.parameters, tracks, off))
        val picked = selectWith(selector)
        assertEquals(eac3Atmos, picked[0])
        assertNull(picked[1])

        // Turning a track back on after Off clears the disabled flag.
        selector.setParameters(Media3TrackSelection.applyTo(selector.parameters, tracks, selection))
        assertEquals(fullSubs, selectWith(selector)[1])
    }

    @Test(expected = IllegalArgumentException::class)
    fun aRefOfTheWrongTypeIsRejected() {
        val wrong = TrackSelectionEngine.select(emptyList(), emptyList(), TrackPreferences())
            .copy(audio = AudioChoice.Track(TrackRef(3, 0)))
        Media3TrackSelection.applyTo(DefaultTrackSelector(context).parameters, tracks, wrong)
    }
}
