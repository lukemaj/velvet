package com.velvet.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.Clock
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.extractor.text.CueEncoder
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Drives [ShiftedTextRenderer] the way the player does (enable, render at positions, renderer
 * messages, position resets) with parsed-cue samples like Media3's extractors produce for SRT and
 * ASS (merging cues) and tx3g or PGS (replacing cues), and checks what reaches the subtitle view.
 */
@RunWith(RobolectricTestRunner::class)
class ShiftedTextRendererTest {

    private class Sample(val text: String, val startMs: Long, val durationMs: Long?)

    /** A text track whose samples are all buffered; a seek restarts at the first cue not yet ended. */
    private class CuesStream(private val format: Format, private val samples: List<Sample>) : SampleStream {
        private val encoder = CueEncoder()
        private var formatSent = false
        private var next = 0

        /** Samples starting after this are not loaded yet (the player buffers ahead, not to the end). */
        var bufferedUntilUs = Long.MAX_VALUE

        /** As a container seek lands on a later keyframe: delivery restarts at the first cue at or after it. */
        fun seekToFirstStartingAtOrAfter(positionUs: Long) {
            next = samples.indexOfFirst { it.startMs * 1000 >= positionUs }.let { if (it < 0) samples.size else it }
        }

        /** As Media3's SampleQueue seeks within its buffer: restart at the last sample at or before the position. */
        fun seekTo(positionUs: Long) {
            next = samples.indexOfLast { it.startMs * 1000 <= positionUs }.coerceAtLeast(0)
        }

        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun skipData(positionUs: Long) = 0

        override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            if (!formatSent || readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) {
                formatHolder.format = format
                formatSent = true
                return C.RESULT_FORMAT_READ
            }
            if (next >= samples.size) {
                buffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }
            if (samples[next].startMs * 1000 > bufferedUntilUs) return C.RESULT_NOTHING_READ
            // As SampleQueue does: a peek does not advance, omitting the data advances without it.
            val sample = if (readFlags and SampleStream.FLAG_PEEK != 0) samples[next] else samples[next++]
            buffer.timeUs = sample.startMs * 1000
            buffer.setFlags(C.BUFFER_FLAG_KEY_FRAME)
            if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA != 0) return C.RESULT_BUFFER_READ
            val bytes = encoder.encode(
                if (sample.text.isEmpty()) emptyList() else listOf(Cue.Builder().setText(sample.text).build()),
                sample.durationMs?.let { it * 1000 } ?: C.TIME_UNSET,
            )
            buffer.ensureSpaceForWrite(bytes.size)
            buffer.data!!.put(bytes)
            return C.RESULT_BUFFER_READ
        }
    }

    private sealed interface Step {
        val expected: List<String>
    }

    private data class At(val positionMs: Long, override val expected: List<String>) : Step
    private data class Offset(val offsetMs: Long, val positionMs: Long, override val expected: List<String>) : Step
    private data class Seek(val positionMs: Long, override val expected: List<String>) : Step

    private data class Scenario(
        val name: String,
        val behavior: Int,
        val samples: List<Sample>,
        val steps: List<Step>,
    )

    private val srt = listOf(Sample("A", 1_000, 2_000), Sample("B", 2_000, 2_000), Sample("C", 10_000, 2_000))
    private val pgs = listOf(Sample("A", 1_000, null), Sample("", 2_000, null), Sample("B", 3_000, null), Sample("", 4_000, null))
    private val tx3g = listOf(Sample("A", 1_000, null), Sample("B", 3_000, null), Sample("C", 5_000, 1_000))

    private val scenarios = listOf(
        Scenario(
            "merging cues (SRT, ASS): offset changes apply to the cue on screen at once and survive a seek",
            Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
            srt,
            listOf(
                At(0, emptyList()),
                At(1_500, listOf("A")),
                Offset(1_000, 1_500, emptyList()),
                At(2_500, listOf("A")),
                At(3_500, listOf("A", "B")),
                Offset(-500, 3_500, emptyList()),
                Offset(-250, 3_500, listOf("B")),
                Seek(9_000, emptyList()),
                At(9_800, listOf("C")),
                At(11_800, emptyList()),
            ),
        ),
        Scenario(
            "replacing cues (tx3g, PGS): later and earlier",
            Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE,
            tx3g,
            listOf(
                Offset(500, 1_200, emptyList()),
                At(1_600, listOf("A")),
                At(3_400, listOf("A")),
                At(3_600, listOf("B")),
                At(5_600, listOf("C")),
                At(6_600, emptyList()),
                Offset(-1_500, 4_000, listOf("C")),
                Offset(0, 4_000, listOf("B")),
            ),
        ),
        Scenario(
            "a positive offset keeps a cue read before a seek on screen after it, without duplicates",
            Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
            srt,
            listOf(
                Offset(1_000, 1_500, emptyList()),
                Seek(3_500, listOf("A", "B")),
                Seek(2_000, listOf("A")),
                At(3_100, listOf("A", "B")),
            ),
        ),
        Scenario(
            "a paused offset change of ten minutes brings back cues read long ago",
            Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
            srt + Sample("D", 610_000, 1_000),
            listOf(
                At(610_500, listOf("D")),
                Offset(609_000, 610_500, listOf("A")),
                Offset(0, 610_500, listOf("D")),
            ),
        ),
        Scenario(
            "replacing cues with empty clears (PGS): shifted both ways",
            Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE,
            pgs,
            listOf(
                At(1_500, listOf("A")),
                At(2_500, emptyList()),
                At(3_500, listOf("B")),
                At(4_500, emptyList()),
                Offset(-1_000, 1_500, emptyList()),
                Offset(-2_000, 1_500, listOf("B")),
                Offset(1_500, 4_500, listOf("B")),
            ),
        ),
        Scenario(
            "no offset matches the cue times",
            Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
            srt,
            listOf(At(999, emptyList()), At(1_000, listOf("A")), At(2_999, listOf("A", "B")), At(3_000, listOf("B")), At(4_000, emptyList())),
        ),
    )

    private class RecordingOutput : TextOutput {
        var onScreen: List<String> = emptyList()
        val groups = mutableListOf<CueGroup>()
        override fun onCues(cueGroup: CueGroup) {
            groups += cueGroup
            onScreen = cueGroup.cues.map { it.text.toString() }
        }
    }

    private val period = MediaSource.MediaPeriodId(Any())
    private val MAX_CAP = Long.MAX_VALUE

    private fun cuesFormat(behavior: Int, id: String = "1", source: String = MimeTypes.APPLICATION_SUBRIP) = Format.Builder()
        .setId(id)
        .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
        .setCodecs(source)
        .setCueReplacementBehavior(behavior)
        .build()

    private fun started(format: Format, stream: CuesStream, cap: Long, output: RecordingOutput = RecordingOutput()) =
        ShiftedTextRenderer(output, outputLooper = null, cueHistoryBytes = cap).apply {
            init(0, PlayerId.UNSET, Clock.DEFAULT)
            enable(RendererConfiguration.DEFAULT, arrayOf(format), stream, 0, false, true, 0, 0, period)
            setCurrentStreamFinal()
            start()
        }

    private fun enabled(behavior: Int, samples: List<Sample>): Triple<ShiftedTextRenderer, CuesStream, RecordingOutput> {
        val output = RecordingOutput()
        val renderer = ShiftedTextRenderer(output, outputLooper = null)
        val format = cuesFormat(behavior)
        val stream = CuesStream(format, samples)
        renderer.init(0, PlayerId.UNSET, Clock.DEFAULT)
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(format), stream, 0, false, true, 0, 0, period)
        // A single item: its only period is the final stream, so end of stream is final.
        renderer.setCurrentStreamFinal()
        renderer.start()
        return Triple(renderer, stream, output)
    }

    @Test
    fun scenarios() {
        val failures = mutableListOf<String>()
        for (scenario in scenarios) {
            val (renderer, stream, output) = enabled(scenario.behavior, scenario.samples)
            scenario.steps.forEachIndexed { i, step ->
                when (step) {
                    is At -> renderer.render(step.positionMs * 1000, 0)
                    is Offset -> {
                        renderer.handleMessage(ShiftedTextRenderer.MSG_SET_SUBTITLE_OFFSET_MS, step.offsetMs)
                        renderer.render(step.positionMs * 1000, 0)
                    }
                    is Seek -> {
                        stream.seekTo(step.positionMs * 1000)
                        renderer.resetPosition(step.positionMs * 1000, false)
                        renderer.render(step.positionMs * 1000, 0)
                    }
                }
                if (output.onScreen != step.expected) {
                    failures += "${scenario.name}, step ${i + 1} $step: on screen ${output.onScreen}"
                }
            }
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun outputsOnlyWhenTheCuesOnScreenChange() {
        val (renderer, _, output) = enabled(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, srt)
        listOf(1_100L, 1_200L, 1_300L, 1_400L).forEach { renderer.render(it * 1000, 0) }
        assertEquals(listOf(emptyList(), listOf("A")), output.groups.map { g -> g.cues.map { it.text.toString() } })
        assertEquals(1_000_000L, output.groups.last().presentationTimeUs)
    }

    @Test
    fun endsAfterTheLastShiftedCue() {
        val (renderer, _, _) = enabled(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, srt)
        renderer.handleMessage(ShiftedTextRenderer.MSG_SET_SUBTITLE_OFFSET_MS, 1_000L)
        renderer.render(12_500_000, 0)
        assertFalse(renderer.isEnded)
        renderer.render(13_000_000, 0)
        assertTrue(renderer.isEnded)
    }

    @Test
    fun endsAtEndOfStreamDespiteAnOpenEndedEmptyClear() {
        val (renderer, _, output) = enabled(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE, pgs)
        renderer.render(3_500_000, 0)
        assertEquals(listOf("B"), output.onScreen)
        assertFalse(renderer.isEnded)
        renderer.render(4_500_000, 0)
        assertTrue(renderer.isEnded)
    }

    @Test
    fun theOffsetAndEarlierCuesSurviveATrackSwitchAndBack() {
        val (renderer, _, output) = enabled(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, srt)
        renderer.handleMessage(ShiftedTextRenderer.MSG_SET_SUBTITLE_OFFSET_MS, 1_000L)
        renderer.render(1_500_000, 0)
        assertEquals(emptyList<String>(), output.onScreen)

        fun switchTo(format: Format, stream: CuesStream, positionMs: Long) {
            renderer.stop()
            renderer.disable()
            renderer.enable(RendererConfiguration.DEFAULT, arrayOf(format), stream, positionMs * 1000, false, true, 0, 0, period)
            renderer.setCurrentStreamFinal()
            renderer.start()
        }

        val polish = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, id = "2")
        switchTo(polish, CuesStream(polish, listOf(Sample("P", 2_000, 2_000))), 1_500)
        renderer.render(2_500_000, 0)
        assertEquals(emptyList<String>(), output.onScreen)
        renderer.render(3_100_000, 0)
        assertEquals("the offset stays after a track change", listOf("P"), output.onScreen)

        // Back to the first track at 3.5 s: its source delivers only cues still running (B, C);
        // A, read before the switch, comes from the kept timeline.
        val english = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, id = "1")
        switchTo(english, CuesStream(english, srt).apply { seekTo(3_500_000) }, 3_500)
        renderer.render(3_500_000, 0)
        assertEquals(listOf("A", "B"), output.onScreen)
    }

    @Test
    fun aLongPgsTrackBufferedToTheEndNeverExceedsTheCap() {
        // 20 minutes of 1 s bitmap-sized cues (4 KB each, 4.8 MB in all), all of it buffered at
        // once, against a 64 KB cap.
        val payload = "x".repeat(4_000)
        val long = (0 until 1_200).map { Sample("S$it $payload", it * 1_000L, 1_000) }
        val output = RecordingOutput()
        val cap = 64L * 1024
        val stream = CuesStream(cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE, source = MimeTypes.APPLICATION_PGS), long)
        val renderer = started(cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE, source = MimeTypes.APPLICATION_PGS), stream, cap, output)

        fun shown() = output.onScreen.map { it.substringBefore(' ') }
        var peak = 0L
        for (second in 0 until 1_200) {
            renderer.render(second * 1_000_000L + 500_000, 0)
            peak = maxOf(peak, renderer.heldBytes)
            assertEquals("at $second s", listOf("S$second"), shown())
        }
        assertTrue("peak $peak over the $cap cap", peak <= cap)
        assertEquals("the current track is never dropped", 1, renderer.heldTracks.size)
        assertEquals("each cue decoded once, when shown, never while read ahead", 1_200, renderer.decodedSamples)

        // Seek back into the dropped range: here the stream delivers the cue spanning the seek
        // point again, so it shows once re-delivered (a container may not; see the class doc).
        stream.seekTo(100_500_000)
        renderer.resetPosition(100_500_000, false)
        renderer.render(100_500_000, 0)
        assertEquals(listOf("S100"), shown())
        renderer.render(105_500_000, 0)
        assertEquals(listOf("S105"), shown())
        assertTrue("after the seek ${renderer.heldBytes} over the cap", renderer.heldBytes <= cap)
    }

    @Test
    fun aRetainedBitmapCueWhoseClearWasNotReadIsNotShownAfterASeek() {
        // PGS: A at 5 s, its clear at 5.7 s, B at 20 s; only A is read before the seek to 18 s.
        val pgsCues = listOf(Sample("A", 5_000, null), Sample("", 5_700, null), Sample("B", 20_000, null))
        val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE, source = MimeTypes.APPLICATION_PGS)
        val stream = CuesStream(format, pgsCues).apply { bufferedUntilUs = 5_500_000 }
        val output = RecordingOutput()
        val renderer = started(format, stream, cap = MAX_CAP, output = output)
        renderer.render(5_200_000, 0)
        assertEquals(listOf("A"), output.onScreen)

        stream.seekToFirstStartingAtOrAfter(18_000_000)
        stream.bufferedUntilUs = Long.MAX_VALUE
        renderer.resetPosition(18_000_000, false)
        renderer.render(18_000_000, 0)
        assertEquals("A must not come back at 18 s", emptyList<String>(), output.onScreen)
        renderer.render(20_500_000, 0)
        assertEquals(listOf("B"), output.onScreen)

        // A fresh start: A read, its clear not; a seek to 5.4 s where the source delivers A again:
        // A, removed at the seek as unfinished, is added again and runs until its clear.
        val again = CuesStream(format, pgsCues).apply { bufferedUntilUs = 5_500_000 }
        val output2 = RecordingOutput()
        val renderer2 = started(format, again, cap = MAX_CAP, output = output2)
        renderer2.render(5_200_000, 0)
        again.seekTo(5_400_000)
        again.bufferedUntilUs = 5_500_000
        renderer2.resetPosition(5_400_000, false)
        renderer2.render(5_450_000, 0)
        assertEquals("A delivered again runs on", listOf("A"), output2.onScreen)
        again.bufferedUntilUs = Long.MAX_VALUE
        renderer2.render(6_000_000, 0)
        assertEquals(emptyList<String>(), output2.onScreen)
    }

    @Test
    fun anUnfinishedBitmapCueIsGoneAfterASeekAtAnyOffsetAndOnASeekBack() {
        val pgsCues = listOf(Sample("A", 5_000, null), Sample("", 5_700, null), Sample("B", 20_000, null))
        val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE, source = MimeTypes.APPLICATION_PGS)

        // +2 s offset, seek to 18 s: A, read before the jump without its clear, must not show at
        // 18.5 s (shifted time 16.5 s).
        val laterStream = CuesStream(format, pgsCues).apply { bufferedUntilUs = 5_500_000 }
        val laterOut = RecordingOutput()
        val later = started(format, laterStream, cap = MAX_CAP, output = laterOut)
        later.handleMessage(ShiftedTextRenderer.MSG_SET_SUBTITLE_OFFSET_MS, 2_000L)
        later.render(7_200_000, 0)
        assertEquals(listOf("A"), laterOut.onScreen)
        laterStream.seekToFirstStartingAtOrAfter(18_000_000)
        laterStream.bufferedUntilUs = Long.MAX_VALUE
        later.resetPosition(18_000_000, false)
        later.render(18_500_000, 0)
        assertEquals(emptyList<String>(), laterOut.onScreen)
        later.render(22_500_000, 0)
        assertEquals(listOf("B"), laterOut.onScreen)

        // Zero offset, seek to 18 s, then back to 12 s where the container delivers nothing before
        // B: A must not come back.
        val backStream = CuesStream(format, pgsCues).apply { bufferedUntilUs = 5_500_000 }
        val backOut = RecordingOutput()
        val back = started(format, backStream, cap = MAX_CAP, output = backOut)
        back.render(5_200_000, 0)
        backStream.seekToFirstStartingAtOrAfter(18_000_000)
        backStream.bufferedUntilUs = Long.MAX_VALUE
        back.resetPosition(18_000_000, false)
        back.render(18_000_000, 0)
        backStream.seekToFirstStartingAtOrAfter(12_000_000)
        back.resetPosition(12_000_000, false)
        back.render(12_000_000, 0)
        assertEquals("A must not come back at 12 s", emptyList<String>(), backOut.onScreen)
    }

    @Test
    fun aCueCachedInAnotherReadRunNeverEndsAnUnfinishedOne() {
        // Read C (20 s) and its clear, seek back to 5 s, read A but not its clear (5.7 s), seek to
        // 12 s, then to 8 s: A must not show, for PGS and tx3g, at -200, 0 and +200 ms.
        val cues = listOf(Sample("A", 5_000, null), Sample("", 5_700, null), Sample("C", 20_000, null), Sample("", 21_000, null))
        val failures = mutableListOf<String>()
        for (source in listOf(MimeTypes.APPLICATION_PGS, MimeTypes.APPLICATION_TX3G)) {
            for (offsetMs in listOf(-200L, 0L, 200L)) {
                val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE, source = source)
                val stream = CuesStream(format, cues)
                val output = RecordingOutput()
                val renderer = started(format, stream, cap = MAX_CAP, output = output)
                renderer.handleMessage(ShiftedTextRenderer.MSG_SET_SUBTITLE_OFFSET_MS, offsetMs)
                fun seek(toMs: Long, bufferedToMs: Long) {
                    stream.seekToFirstStartingAtOrAfter(toMs * 1000)
                    stream.bufferedUntilUs = bufferedToMs * 1000
                    renderer.resetPosition(toMs * 1000, false)
                }
                fun at(ms: Long) = renderer.render(ms * 1000, 0).let { output.onScreen }
                seek(19_500, 21_500)
                if (at(20_500 + offsetMs) != listOf("C")) failures += "$source $offsetMs: C not shown"
                at(21_500 + offsetMs)
                seek(5_000, 5_500)
                if (at(5_300 + offsetMs) != listOf("A")) failures += "$source $offsetMs: A not shown at 5.3 s"
                seek(12_000, 12_500)
                if (at(12_000) != emptyList<String>()) failures += "$source $offsetMs: ${output.onScreen} at 12 s"
                seek(8_000, 8_500)
                if (at(8_000) != emptyList<String>()) failures += "$source $offsetMs: ${output.onScreen} at 8 s"
            }
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun evictionRunsInBatchesAndDropsTheCuesFurthestBehindFirst() {
        val payload = "x".repeat(4_000)
        val long = (0 until 1_200).map { Sample("S$it $payload", it * 1_000L, 1_000) }
        val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE, source = MimeTypes.APPLICATION_PGS)
        val cap = 256L * 1024
        val stream = CuesStream(format, long)
        val renderer = started(format, stream, cap = cap)
        for (second in 0 until 600) {
            stream.bufferedUntilUs = second * 1_000_000L + 10_500_000 // ten seconds buffered ahead
            renderer.render(second * 1_000_000L + 500_000, 0)
        }
        // About 8 KB a cue: one pass down to 90 % frees three or more, so far fewer passes than cues.
        assertTrue("${renderer.evictionPasses} passes for about 570 evicted cues", renderer.evictionPasses <= 300)
        // What is kept behind the playhead is the most recent (about 40 s fit): nothing from long ago.
        val oldest = renderer.heldCueStartsUs.min() / 1_000_000
        assertTrue("oldest cue kept starts at $oldest s", oldest >= 540)
    }

    @Test
    fun aLongRunningSignDoesNotBlockEvictionOrHideLaterDialogue() {
        // ASS-like merging track: one sign on screen for ten minutes and a 1.15 KB line every second,
        // everything buffered, a cap of about 85 lines.
        val payload = "x".repeat(200)
        val cues = listOf(Sample("sign", 0, 600_000)) + (1 until 600).map { Sample("D$it $payload", it * 1_000L, 1_000) }
        val output = RecordingOutput()
        val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, source = MimeTypes.TEXT_SSA)
        val renderer = started(format, CuesStream(format, cues), cap = 96L * 1024, output = output)
        for (second in 1 until 400) {
            renderer.render(second * 1_000_000L + 500_000, 0)
            assertEquals("at $second s", listOf("sign", "D$second"), output.onScreen.map { it.substringBefore(' ') })
            assertTrue(renderer.heldBytes <= 96L * 1024)
        }
    }

    @Test
    fun cuesNeededByTheOffsetSurviveEvictionAndTextKeepsTheLastMinute() {
        val payload = "x".repeat(200) // about 1.15 KB encoded per cue (bundle overhead, UTF-16)
        val cues = (0 until 600).map { Sample("S$it $payload", it * 1_000L, 1_000) }
        fun shown(output: RecordingOutput) = output.onScreen.map { it.substringBefore(' ') }

        // Bitmap track, offset +30 s set before playing: eviction follows the shifted playhead.
        val bitmapOut = RecordingOutput()
        val bitmap = started(
            cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE, source = MimeTypes.APPLICATION_PGS),
            CuesStream(cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE, source = MimeTypes.APPLICATION_PGS), cues),
            cap = 16L * 1024,
            output = bitmapOut,
        )
        bitmap.handleMessage(ShiftedTextRenderer.MSG_SET_SUBTITLE_OFFSET_MS, 30_000L)
        for (second in 30 until 400) {
            bitmap.render(second * 1_000_000L + 500_000, 0)
            assertEquals("bitmap at $second s", listOf("S${second - 30}"), shown(bitmapOut))
        }

        // Text track, everything buffered, a cap of about 110 cues (1.15 KB each): the minute behind
        // the playhead stays and the rest of the cap goes to read-ahead, so a paused +55 s change
        // shows the cue at 245 s.
        val textOut = RecordingOutput()
        val text = started(
            cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE),
            CuesStream(cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE), cues),
            cap = 128L * 1024,
            output = textOut,
        )
        for (second in 0..300) {
            text.render(second * 1_000_000L + 500_000, 0)
            assertEquals("text at $second s", listOf("S$second"), shown(textOut))
        }
        text.handleMessage(ShiftedTextRenderer.MSG_SET_SUBTITLE_OFFSET_MS, 55_000L)
        text.render(300_500_000, 0)
        assertEquals(listOf("S245"), shown(textOut))
        assertTrue(text.heldBytes <= 128L * 1024)

        // A cap smaller than a minute of these cues (about 40): the cue due next is still read and
        // shown, the minute gives way.
        val tightOut = RecordingOutput()
        val tight = started(
            cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE),
            CuesStream(cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE), cues),
            cap = 48L * 1024,
            output = tightOut,
        )
        for (second in 0..150) {
            tight.render(second * 1_000_000L + 500_000, 0)
            assertEquals("tight cap at $second s", listOf("S$second"), shown(tightOut))
            assertTrue(tight.heldBytes <= 48L * 1024)
        }
    }

    @Test
    fun otherTracksGoLeastRecentlyUsedAndTheCurrentTrackStays() {
        val payload = "x".repeat(400) // about 0.9 KB encoded (Parcel strings are UTF-16)
        fun track(name: String) = (0 until 20).map { Sample("$name$it $payload", it * 1_000L, 1_000) }
        val formats = listOf("A", "B", "C").associateWith { cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, id = it) }
        val perTrack = started(formats.getValue("A"), CuesStream(formats.getValue("A"), track("A")), cap = Long.MAX_VALUE)
            .apply { render(500_000, 0) }.heldBytes
        // Room for four tracks; the fourth below is one and a half.
        val cap = perTrack * 4
        val renderer = started(formats.getValue("A"), CuesStream(formats.getValue("A"), track("A")), cap = cap)

        fun switchTo(name: String) {
            renderer.stop()
            renderer.disable()
            val format = formats.getValue(name)
            renderer.enable(RendererConfiguration.DEFAULT, arrayOf(format), CuesStream(format, track(name)), 0, false, true, 0, 0, period)
            renderer.setCurrentStreamFinal()
            renderer.start()
            renderer.render(500_000, 0)
        }
        renderer.render(500_000, 0)
        switchTo("B")
        switchTo("C")
        switchTo("A") // A was inserted first but is now the most recently used.
        assertEquals(setOf("A", "B", "C"), renderer.heldTracks.map { it.substringBefore('|') }.toSet())

        // A fourth track that needs room: B (least recently used) goes first; A, inserted first but
        // used more recently, stays; the current track always stays.
        val big = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, id = "D")
        renderer.stop()
        renderer.disable()
        renderer.enable(
            RendererConfiguration.DEFAULT, arrayOf(big),
            CuesStream(big, (0 until 30).map { Sample("D$it $payload", it * 1_000L, 1_000) }), 0, false, true, 0, 0, period,
        )
        renderer.start()
        renderer.render(500_000, 0)
        val held = renderer.heldTracks.map { it.substringBefore('|') }
        assertEquals("B, least recently used, dropped; A and C kept", listOf("C", "A", "D"), held)
        assertTrue(renderer.heldBytes <= cap)
    }

    @Test
    fun velvetFactoryPutsTheShiftedRendererFirstAndTheSelectorGivesItParsedSubtitles() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = VelvetRenderersFactory(context, ObservingMediaCodecAdapterFactory(context, { _, _ -> }))
        val renderers = factory.createRenderers(Handler(Looper.getMainLooper()), object : androidx.media3.exoplayer.video.VideoRendererEventListener {}, object : androidx.media3.exoplayer.audio.AudioRendererEventListener {}, { _: CueGroup -> }, { })
        val textRenderers = renderers.filter { it.trackType == C.TRACK_TYPE_TEXT }
        assertTrue(textRenderers[0] is ShiftedTextRenderer)
        assertTrue(textRenderers[1] is TextRenderer)

        val parsed = TrackGroup("srt", Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).setLanguage("en").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build())
        val captions = TrackGroup("cea608", Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_CEA608).setLanguage("en").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build())
        val selector = DefaultTrackSelector(context).also { it.init({}, DefaultBandwidthMeter.getSingletonInstance(context)) }
        val capabilities = renderers.map { it.capabilities }.toTypedArray()
        val shiftedIndex = renderers.indexOf(textRenderers[0])
        val stockIndex = renderers.indexOf(textRenderers[1])

        val parsedResult = selector.selectTracks(capabilities, TrackGroupArray(parsed), MediaSource.MediaPeriodId(Any()), Timeline.EMPTY)
        assertEquals(MimeTypes.APPLICATION_MEDIA3_CUES, parsedResult.selections[shiftedIndex]?.getFormat(0)?.sampleMimeType)
        assertEquals(null, parsedResult.selections[stockIndex])

        val captionResult = selector.selectTracks(capabilities, TrackGroupArray(captions), MediaSource.MediaPeriodId(Any()), Timeline.EMPTY)
        assertEquals(null, captionResult.selections[shiftedIndex])
        assertEquals(MimeTypes.APPLICATION_CEA608, captionResult.selections[stockIndex]?.getFormat(0)?.sampleMimeType)
    }
}
