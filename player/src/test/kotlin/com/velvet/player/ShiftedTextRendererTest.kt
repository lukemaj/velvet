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
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleQueue
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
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
 * ASS (merging cues; replace-mode tracks never reach this renderer), and checks what reaches the
 * subtitle view.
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
        val samples: List<Sample>,
        val steps: List<Step>,
    )

    private val srt = listOf(Sample("A", 1_000, 2_000), Sample("B", 2_000, 2_000), Sample("C", 10_000, 2_000))

    private val scenarios = listOf(
        Scenario(
            "merging cues (SRT, ASS): offset changes apply to the cue on screen at once and survive a seek",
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
            "a positive offset keeps a cue read before a seek on screen after it, without duplicates",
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
            srt + Sample("D", 610_000, 1_000),
            listOf(
                At(610_500, listOf("D")),
                Offset(609_000, 610_500, listOf("A")),
                Offset(0, 610_500, listOf("D")),
            ),
        ),
        Scenario(
            "no offset matches the cue times",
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

    private fun enabled(samples: List<Sample>, source: String = MimeTypes.APPLICATION_SUBRIP): Triple<ShiftedTextRenderer, CuesStream, RecordingOutput> {
        val output = RecordingOutput()
        val renderer = ShiftedTextRenderer(output, outputLooper = null)
        val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, source = source)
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
        for (source in listOf(MimeTypes.APPLICATION_SUBRIP, MimeTypes.TEXT_SSA)) for (scenario in scenarios) {
            val (renderer, stream, output) = enabled(scenario.samples, source)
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
                    failures += "$source ${scenario.name}, step ${i + 1} $step: on screen ${output.onScreen}"
                }
            }
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun eachHeldCueCountsItsEncodedBytesPlusAFixedOverhead() {
        assertEquals("pinned per-cue overhead", 128L, ShiftedTextRenderer.CUE_OVERHEAD_BYTES)
        val one = listOf(Sample("only", 1_000, 1_000))
        val (renderer, _, _) = enabled(one)
        renderer.render(1_500_000, 0)
        val encoded = CueEncoder().encode(listOf(Cue.Builder().setText("only").build()), 1_000_000).size
        assertEquals(encoded + ShiftedTextRenderer.CUE_OVERHEAD_BYTES, renderer.heldBytes)
    }

    @Test
    fun outputsOnlyWhenTheCuesOnScreenChange() {
        val (renderer, _, output) = enabled(srt)
        listOf(1_100L, 1_200L, 1_300L, 1_400L).forEach { renderer.render(it * 1000, 0) }
        assertEquals(listOf(emptyList(), listOf("A")), output.groups.map { g -> g.cues.map { it.text.toString() } })
        assertEquals(1_000_000L, output.groups.last().presentationTimeUs)
    }

    @Test
    fun endsAfterTheLastShiftedCue() {
        val (renderer, _, _) = enabled(srt)
        renderer.handleMessage(ShiftedTextRenderer.MSG_SET_SUBTITLE_OFFSET_MS, 1_000L)
        renderer.render(12_500_000, 0)
        assertFalse(renderer.isEnded)
        renderer.render(13_000_000, 0)
        assertTrue(renderer.isEnded)
    }

    @Test
    fun theOffsetAndEarlierCuesSurviveATrackSwitchAndBack() {
        val (renderer, _, output) = enabled(srt)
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
    fun aLongTextTrackBufferedToTheEndNeverExceedsTheCap() {
        // 20 minutes of 1 s cues (about 8 KB each encoded, 9.6 MB in all), all of it buffered at
        // once, against a 64 KB cap: the last minute cannot fit, so cues due next take its place.
        val payload = "x".repeat(4_000)
        val long = (0 until 1_200).map { Sample("S$it $payload", it * 1_000L, 1_000) }
        val output = RecordingOutput()
        val cap = 64L * 1024
        val stream = CuesStream(cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE), long)
        val renderer = started(cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE), stream, cap, output)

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
    fun aCueLargerThanTheWholeBudgetNeverBlocksTheStream() {
        // A 2 KiB budget and oversized cues of about 3 KiB encoded: none fits even alone.
        val big = "x".repeat(3_000)
        val cap = 2L * 1024
        val n = Sample("N", 3_000, 1_000)
        // Samples, then what is on screen at 1.5 s, 2.2 s and 3.2 s.
        val cases = listOf(
            "ends before the next" to listOf(Sample("A $big", 1_000, 1_000), n),
            "still on screen when the next starts" to listOf(Sample("A $big", 1_000, 9_000), n),
            "two in a row" to listOf(Sample("A $big", 1_000, 1_000), Sample("B $big", 2_000, 500), n),
            "two overlapping: the later one from its start" to listOf(Sample("A $big", 1_000, 9_000), Sample("B $big", 2_000, 500), n),
        )
        val expected = listOf(
            listOf(listOf("A"), emptyList(), listOf("N")),
            listOf(listOf("A"), listOf("A"), listOf("A", "N")),
            listOf(listOf("A"), listOf("B"), listOf("N")),
            listOf(listOf("A"), listOf("B"), listOf("N")),
        )
        for ((i, case) in cases.withIndex()) {
            val (name, samples) = case
            val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)
            val output = RecordingOutput()
            val renderer = started(format, CuesStream(format, samples), cap, output)
            fun shown() = output.onScreen.map { it.substringBefore(' ') }
            for ((j, positionUs) in listOf(1_500_000L, 2_200_000L, 3_200_000L).withIndex()) {
                renderer.render(positionUs, 0)
                assertEquals("$name at $positionUs", expected[i][j], shown())
                assertTrue("$name: ${renderer.heldBytes} over the $cap cap", renderer.heldBytes <= cap)
            }
            renderer.render(10_500_000, 0)
            assertEquals("$name: oversized cues are dropped once they end", listOf(3_000_000L), renderer.heldCueStartsUs)
        }
    }

    /** The longest "big …" text whose encoded sample is at most [bytes] long, and that encoded size. */
    private fun cueOfAtMost(bytes: Int, durationMs: Long): Pair<String, Int> {
        val encoder = CueEncoder()
        fun size(text: String) = encoder.encode(listOf(Cue.Builder().setText(text).build()), durationMs * 1000).size
        var text = "big "
        while (size(text + "x") <= bytes) text += "x"
        return text to size(text)
    }

    @Test
    fun anOversizedCueIsHeldOnceNotTwice() {
        // A 2 KiB budget and one cue of about 9,950 bytes encoded: held at its size plus 128 bytes,
        // with no second copy left in the read buffer.
        val (text, encoded) = cueOfAtMost(9_950, 5_000)
        assertTrue(encoded in 9_900..9_950)
        val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)
        val output = RecordingOutput()
        val renderer = started(format, CuesStream(format, listOf(Sample(text, 1_000, 5_000))), 2L * 1024, output)
        renderer.render(1_500_000, 0)
        assertEquals(listOf("big"), output.onScreen.map { it.substringBefore(' ') })
        assertTrue("retained ${renderer.retainedBytes} for a $encoded B cue", renderer.retainedBytes <= encoded + 128L)
    }

    @Test
    fun twoOversizedCuesInSampleQueueAreNeverHeldAtOnce() {
        // Production 16 MiB cap, two ~17 MiB cues queued in Media3's real SampleQueue: before the
        // second cue is due, peeking it must not allocate or retain its backing array while the
        // first oversized cue is still held.
        val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)
        val queue = SampleQueue.createWithoutDrm(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
        try {
            queue.format(format)
            val encoder = CueEncoder()
            val sampleSize = 17_826_748 // > production 16 MiB cap (16,777,216 B)
            fun enqueue(text: String, startUs: Long, durationUs: Long): Long {
                // Valid CueEncoder payload padded to > 16 MiB (avoids Robolectric ShadowParcel
                // growing a single 17 MiB Java string buffer inside the 512 MiB test worker heap).
                val encoded = encoder.encode(listOf(Cue.Builder().setText(text).build()), durationUs).copyOf(sampleSize)
                queue.sampleData(ParsableByteArray(encoded), encoded.size)
                queue.sampleMetadata(startUs, C.BUFFER_FLAG_KEY_FRAME, encoded.size, 0, null)
                return encoded.size.toLong()
            }
            val firstSize = enqueue("A", 1_000_000L, 9_000_000L)
            val secondSize = enqueue("B", 5_000_000L, 5_000_000L)
            assertTrue("fixture must exceed the 16 MiB cap: $firstSize", firstSize > ShiftedTextRenderer.MAX_CUE_HISTORY_BYTES)

            val output = RecordingOutput()
            lateinit var renderer: ShiftedTextRenderer
            var peakRetainedDuringRead = 0L
            val stream = object : SampleStream {
                override fun isReady() = queue.isReady(true)
                override fun maybeThrowError() = queue.maybeThrowError()
                override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                    val result = queue.read(formatHolder, buffer, readFlags, true)
                    peakRetainedDuringRead = maxOf(peakRetainedDuringRead, renderer.retainedBytes)
                    return result
                }
                override fun skipData(positionUs: Long): Int {
                    val count = queue.getSkipCount(positionUs, true)
                    queue.skip(count)
                    return count
                }
            }
            renderer = ShiftedTextRenderer(output, outputLooper = null).apply {
                init(0, PlayerId.UNSET, Clock.DEFAULT)
                enable(RendererConfiguration.DEFAULT, arrayOf(format), stream, 0, false, true, 0, 0, period)
                setCurrentStreamFinal()
                start()
            }
            val allowance = ShiftedTextRenderer.MAX_CUE_HISTORY_BYTES + firstSize + ShiftedTextRenderer.CUE_OVERHEAD_BYTES

            // Before the second oversized cue is due: only the first is held.
            renderer.render(1_500_000L, 0)
            assertEquals(listOf("A"), output.onScreen.map { it.substringBefore(' ') })
            assertTrue("retained ${renderer.retainedBytes} B over allowance $allowance B", renderer.retainedBytes <= allowance)
            assertEquals(firstSize + ShiftedTextRenderer.CUE_OVERHEAD_BYTES, renderer.retainedBytes)

            // Repeated renders before the second cue is due keep retained bytes flat.
            renderer.render(3_000_000L, 0)
            assertEquals(listOf("A"), output.onScreen.map { it.substringBefore(' ') })
            assertEquals(firstSize + ShiftedTextRenderer.CUE_OVERHEAD_BYTES, renderer.retainedBytes)

            // Once the second cue is due, it replaces the first and still holds only one.
            renderer.render(5_500_000L, 0)
            assertEquals(listOf("B"), output.onScreen.map { it.substringBefore(' ') })
            assertEquals(secondSize + ShiftedTextRenderer.CUE_OVERHEAD_BYTES, renderer.retainedBytes)
            assertTrue("peak during read $peakRetainedDuringRead B over allowance $allowance B", peakRetainedDuringRead <= allowance)

            // Once the second cue ends, nothing oversized remains retained.
            renderer.render(10_500_000L, 0)
            assertEquals(emptyList<String>(), output.onScreen)
            assertEquals(0L, renderer.retainedBytes)
        } finally {
            queue.release()
        }
    }

    @Test
    fun anOversizedCueOfAnotherTrackIsDroppedOnATrackSwitch() {
        val (text, encoded) = cueOfAtMost(9_950, 9_000)
        val english = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, id = "1")
        val output = RecordingOutput()
        val renderer = started(english, CuesStream(english, listOf(Sample(text, 1_000, 9_000))), 2L * 1024, output)
        renderer.render(1_500_000, 0)
        assertTrue(renderer.retainedBytes >= encoded)

        val polish = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, id = "2")
        renderer.stop()
        renderer.disable()
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(polish), CuesStream(polish, listOf(Sample("P", 2_000, 1_000))), 1_500_000, false, true, 0, 0, period)
        renderer.setCurrentStreamFinal()
        renderer.start()
        renderer.render(2_500_000, 0)
        assertEquals(listOf("P"), output.onScreen)
        assertTrue("retained ${renderer.retainedBytes} after the switch", renderer.retainedBytes < encoded)
    }

    @Test
    fun aNegativeOffsetBeyondTheBufferShowsNothingStale() {
        val cues = (0 until 120).map { Sample("S$it", it * 1_000L, 800) }
        val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)
        val stream = CuesStream(format, cues)
        val output = RecordingOutput()
        val renderer = started(format, stream, cap = MAX_CAP, output = output)
        fun at(second: Long) {
            stream.bufferedUntilUs = second * 1_000_000 + 2_000_000 // two seconds buffered ahead
            renderer.render(second * 1_000_000 + 200_000, 0)
        }
        at(10)
        assertEquals(listOf("S10"), output.onScreen)
        // -10 s asks for cues at 20 s, eight seconds past what is buffered: nothing, not S10.
        renderer.handleMessage(ShiftedTextRenderer.MSG_SET_SUBTITLE_OFFSET_MS, -10_000L)
        at(10)
        assertEquals(emptyList<String>(), output.onScreen)
        at(11)
        assertEquals(emptyList<String>(), output.onScreen)
        // A seek forward with the offset kept: still nothing until the cues ahead are read.
        stream.seekTo(60_000_000)
        renderer.resetPosition(60_000_000, false)
        at(60)
        assertEquals(emptyList<String>(), output.onScreen)
        // Once buffered far enough, the shifted cue shows.
        stream.bufferedUntilUs = 75_000_000
        renderer.render(60_200_000, 0)
        assertEquals(listOf("S70"), output.onScreen)
    }

    @Test
    fun evictionRunsInBatchesAndDropsTheCuesFurthestBehindFirst() {
        val payload = "x".repeat(200) // about 1.15 KB encoded
        val long = (0 until 1_200).map { Sample("S$it $payload", it * 1_000L, 1_000) }
        val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE)
        val cap = 256L * 1024
        val stream = CuesStream(format, long)
        val renderer = started(format, stream, cap = cap)
        for (second in 0 until 600) {
            stream.bufferedUntilUs = second * 1_000_000L + 10_500_000 // ten seconds buffered ahead
            renderer.render(second * 1_000_000L + 500_000, 0)
        }
        // About 220 cues fit: one pass down to 90 % frees about 20, so far fewer passes than the
        // about 380 cues evicted.
        assertTrue("${renderer.evictionPasses} passes", renderer.evictionPasses <= 60)
        // What is kept behind the playhead is the most recent: nothing from long ago.
        val oldest = renderer.heldCueStartsUs.min() / 1_000_000
        assertTrue("oldest cue kept starts at $oldest s", oldest >= 350)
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

        // Offset +30 s set before playing, a cap smaller than a minute of cues: eviction follows the
        // shifted playhead, so the cue due under the offset is never dropped.
        val shiftedOut = RecordingOutput()
        val shifted = started(
            cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, source = MimeTypes.TEXT_SSA),
            CuesStream(cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, source = MimeTypes.TEXT_SSA), cues),
            cap = 16L * 1024,
            output = shiftedOut,
        )
        shifted.handleMessage(ShiftedTextRenderer.MSG_SET_SUBTITLE_OFFSET_MS, 30_000L)
        for (second in 30 until 400) {
            shifted.render(second * 1_000_000L + 500_000, 0)
            assertEquals("ASS under +30 s at $second s", listOf("S${second - 30}"), shown(shiftedOut))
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
        val replaceMode = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).setCodecs(MimeTypes.APPLICATION_PGS)
            .setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE).setLanguage("en").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
        assertTrue(ShiftedTextRenderer.isOffsetAdjustable(parsed.getFormat(0)))
        assertTrue(!ShiftedTextRenderer.isOffsetAdjustable(replaceMode))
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

        // Replace-mode tracks (here PGS) go to the stock renderer, not to the shifted one.
        val replaceResult = selector.selectTracks(capabilities, TrackGroupArray(TrackGroup("pgs", replaceMode)), MediaSource.MediaPeriodId(Any()), Timeline.EMPTY)
        assertEquals(null, replaceResult.selections[shiftedIndex])
        assertEquals(replaceMode, replaceResult.selections[stockIndex]?.getFormat(0))
    }

    @Test
    fun disablingDropsAnyHeldOversizedCue() {
        val huge = "x".repeat(4_000)
        val format = cuesFormat(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, id = "oversized")
        val stream = CuesStream(format, listOf(Sample(huge, 0, 10_000)))
        val output = RecordingOutput()
        val renderer = started(format, stream, cap = 1_024, output = output)

        renderer.render(500_000, 0)
        assertEquals(listOf(huge), output.onScreen)
        assertTrue("oversized cue retained before disable", renderer.retainedBytes > 1_024)

        renderer.stop()
        renderer.disable()
        assertEquals(emptyList<String>(), output.onScreen)
        assertEquals("disabling drops the oversized cue held outside the budget", 0L, renderer.retainedBytes)
    }
}
