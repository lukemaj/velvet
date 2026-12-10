package com.velvet.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.model.StreamSource
import com.velvet.core.model.skip.ContainerChapter
import com.velvet.core.model.skip.SkipSegment
import com.velvet.core.model.skip.SkipSegmentMerger
import com.velvet.core.model.skip.SkipSegmentType.CREDITS
import com.velvet.core.model.skip.SkipSegmentType.INTRO
import com.velvet.core.model.skip.SkipSource.CHAPTERS
import com.velvet.core.storage.PlaybackResumeStore
import com.velvet.core.storage.VelvetDatabase
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies MKV and MP4 container chapter extraction through the real [VelvetExtractorsFactory],
 * [ExoPlayer], and [VelvetPlayerController] paths with zero extra HTTP range requests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContainerChaptersTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(context.cacheDir, "container-chapters-test").apply { mkdirs() }
    private var player: ExoPlayer? = null
    private var server: MockWebServer? = null
    private var db: VelvetDatabase? = null
    private var controller: VelvetPlayerController? = null

    @After
    fun tearDown() {
        player?.release()
        player = null
        controller?.release()
        controller = null
        db?.close()
        db = null
        server?.shutdown()
        server = null
        dir.deleteRecursively()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            idle()
            Thread.sleep(10)
        }
    }

    private fun resourceBytes(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/media/$name")) { "missing /media/$name" }.readBytes()

    private fun extractChaptersViaExoPlayer(resourceName: String): List<ContainerChapter> {
        val clip = File(dir, resourceName).apply { writeBytes(resourceBytes(resourceName)) }
        val extracted = mutableListOf<List<ContainerChapter>>()
        val exo = ExoPlayer.Builder(context, VelvetRenderersFactory(context, ObservingMediaCodecAdapterFactory(context, { _, _ -> })))
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    context,
                    VelvetExtractorsFactory(onChapters = { synchronized(extracted) { extracted += it } }),
                ),
            )
            .build()
        player = exo
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(clip)))
        exo.prepare()
        waitUntil("$resourceName ready") { exo.playbackState == Player.STATE_READY }
        exo.release()
        player = null
        return synchronized(extracted) { extracted.lastOrNull().orEmpty() }
    }

    @Test
    fun matroskaExtractorReadsChaptersFromRealMkvFixtureAndFeedsMerger() {
        val chapters = extractChaptersViaExoPlayer("chapters-16x16-20s.mkv")
        assertEquals(
            listOf(
                ContainerChapter.fromMs("Opening", 0L, 4_000L),
                ContainerChapter.fromMs("Episode", 4_000L, 12_000L),
                ContainerChapter.fromMs("End Credits", 12_000L, 16_000L),
                ContainerChapter.fromMs("Post-Credits Scene", 16_000L, 18_000L),
                ContainerChapter.fromMs("Credits", 18_000L, 20_000L),
            ),
            chapters,
        )

        // Post-Credits Scene (16s..18s) is protected and never skipped over.
        val merged = SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(chapters, 20_000L), 20_000L)
        assertEquals(
            listOf(
                SkipSegment(INTRO, 0L, 4_000L, CHAPTERS),
                SkipSegment(CREDITS, 12_000L, 16_000L, CHAPTERS),
                SkipSegment(CREDITS, 18_000L, 20_000L, CHAPTERS),
            ),
            merged,
        )
    }

    @Test
    fun mp4ExtractorReadsNeroChplChaptersFromRealMp4Fixture() {
        val chapters = extractChaptersViaExoPlayer("chapters-16x16-20s.mp4")
        assertEquals(
            listOf(
                ContainerChapter.fromMs("Opening", 0L),
                ContainerChapter.fromMs("Episode", 4_000L),
                ContainerChapter.fromMs("End Credits", 12_000L),
                ContainerChapter.fromMs("Post-Credits Scene", 16_000L),
                ContainerChapter.fromMs("Credits", 18_000L),
            ),
            chapters,
        )

        val merged = SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(chapters, 20_000L), 20_000L)
        assertEquals(
            listOf(
                SkipSegment(INTRO, 0L, 4_000L, CHAPTERS),
                SkipSegment(CREDITS, 12_000L, 16_000L, CHAPTERS),
                SkipSegment(CREDITS, 18_000L, 20_000L, CHAPTERS),
            ),
            merged,
        )
    }

    @Test
    fun filesWithoutChaptersBehaveAsTodayWithEmptyChapters() {
        assertEquals(emptyList<ContainerChapter>(), extractChaptersViaExoPlayer("black-16x16-120s.mkv"))
        assertEquals(emptyList<ContainerChapter>(), extractChaptersViaExoPlayer("black-16x16-60s.mp4"))
    }

    @OptIn(UnstableApi::class)
    private fun recordExtractorOpenPositions(bytes: ByteArray, extractor: Extractor): List<Long> {
        val openPositions = mutableListOf<Long>()
        val countingDataSource = object : DataSource {
            private var inner: ByteArrayDataSource? = null
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun open(dataSpec: DataSpec): Long {
                openPositions += dataSpec.position
                val ds = ByteArrayDataSource(bytes)
                inner = ds
                return ds.open(dataSpec)
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = inner!!.read(buffer, offset, length)
            override fun getUri(): Uri? = inner?.uri
            override fun close() {
                inner?.close()
                inner = null
            }
        }
        val nullTrack = object : TrackOutput {
            override fun format(format: Format) = Unit
            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                val buf = ByteArray(minOf(length, 4096))
                var rem = length
                while (rem > 0) {
                    val n = input.read(buf, 0, minOf(rem, buf.size))
                    if (n == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
                    rem -= n
                }
                return length
            }
            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = data.skipBytes(length)
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) = Unit
        }
        extractor.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = nullTrack
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) = Unit
            },
        )
        val posHolder = PositionHolder()
        val maxSteps = 100_000
        var position = 0L
        var steps = 0
        var reachedEndOfInput = false
        try {
            while (!reachedEndOfInput) {
                check(steps++ < maxSteps) { "extractor did not reach RESULT_END_OF_INPUT within $maxSteps steps" }
                val len = countingDataSource.open(DataSpec(Uri.parse("memory://fixture"), position, C.LENGTH_UNSET.toLong()))
                val input = DefaultExtractorInput(countingDataSource, position, if (len == C.LENGTH_UNSET.toLong()) len else position + len)
                var result = Extractor.RESULT_CONTINUE
                while (result == Extractor.RESULT_CONTINUE) {
                    check(steps++ < maxSteps) { "extractor did not reach RESULT_END_OF_INPUT within $maxSteps steps" }
                    result = extractor.read(input, posHolder)
                }
                countingDataSource.close()
                when (result) {
                    Extractor.RESULT_SEEK -> position = posHolder.position
                    Extractor.RESULT_END_OF_INPUT -> reachedEndOfInput = true
                    else -> error("unexpected extractor result: $result")
                }
            }
        } finally {
            countingDataSource.close()
            extractor.release()
        }
        return openPositions
    }

    @OptIn(UnstableApi::class)
    @Test
    fun controllerPublishesMkvAndMp4ChaptersWithZeroExtraHttpRangeRequests() {
        val mkvWithChapters = resourceBytes("chapters-16x16-20s.mkv")
        val mkvWithoutChapters = resourceBytes("black-16x16-120s.mkv")
        val mp4WithChapters = resourceBytes("chapters-16x16-20s.mp4")

        // Deterministic open-position parity: chapter extraction must issue the exact same DataSource opens
        // as stock Media3 extractors on the same bytes (zero extra seeks/range requests, independent of thread timing).
        val stockMkvOpens = recordExtractorOpenPositions(mkvWithChapters, MatroskaExtractor(DefaultSubtitleParserFactory(), 0))
        val velvetMkvChapters = mutableListOf<ContainerChapter>()
        val velvetMkvExtractor = VelvetExtractorsFactory(onChapters = { velvetMkvChapters += it })
            .createExtractors()
            .first { it is MatroskaJocAndFormatGuardExtractor }
        val velvetMkvOpens = recordExtractorOpenPositions(mkvWithChapters, velvetMkvExtractor)
        assertEquals("MKV chapters must add zero extra DataSource opens", stockMkvOpens, velvetMkvOpens)
        assertEquals(
            listOf("Opening", "Episode", "End Credits", "Post-Credits Scene", "Credits"),
            velvetMkvChapters.map { it.title },
        )

        val stockMp4Opens = recordExtractorOpenPositions(mp4WithChapters, Mp4Extractor(DefaultSubtitleParserFactory()))
        val velvetMp4Chapters = mutableListOf<ContainerChapter>()
        val velvetMp4Extractor = VelvetExtractorsFactory(onChapters = { velvetMp4Chapters += it })
            .createExtractors()
            .first { it is Mp4ChaptersExtractor }
        val velvetMp4Opens = recordExtractorOpenPositions(mp4WithChapters, velvetMp4Extractor)
        assertEquals("MP4 chapters must add zero extra DataSource opens", stockMp4Opens, velvetMp4Opens)
        assertEquals(
            listOf("Opening", "Episode", "End Credits", "Post-Credits Scene", "Credits"),
            velvetMp4Chapters.map { it.title },
        )

        val hitsByPath = ConcurrentHashMap<String, AtomicInteger>()

        val mockServer = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    hitsByPath.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
                    val payload = when (path) {
                        "/chapters.mkv" -> mkvWithChapters
                        "/plain.mkv" -> mkvWithoutChapters
                        "/chapters.mp4" -> mp4WithChapters
                        else -> return MockResponse().setResponseCode(404)
                    }
                    val range = request.getHeader("Range")
                    if (range != null && range.startsWith("bytes=")) {
                        val parts = range.removePrefix("bytes=").split("-")
                        val start = parts[0].toIntOrNull() ?: 0
                        val end = parts.getOrNull(1)?.toIntOrNull()?.coerceAtMost(payload.lastIndex) ?: payload.lastIndex
                        val slice = payload.copyOfRange(start, end + 1)
                        return MockResponse()
                            .setResponseCode(206)
                            .setHeader("Accept-Ranges", "bytes")
                            .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                            .setBody(Buffer().write(slice))
                    }
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Accept-Ranges", "bytes")
                        .setBody(Buffer().write(payload))
                }
            }
            start()
        }
        server = mockServer

        val database = Room.inMemoryDatabaseBuilder(context, VelvetDatabase::class.java).allowMainThreadQueries().build()
        db = database
        val ctrl = VelvetPlayerController(context, PlaybackResumeStore(database.playbackResumeDao()))
        controller = ctrl

        fun startAndWaitForDuration(path: String) {
            ctrl.start(
                PlaybackRequest(
                    fixtureId = path,
                    contentKey = path,
                    source = StreamSource.DirectHttp(mockServer.url(path).toString()),
                    resumeFromSaved = false,
                    telemetryEnabled = false,
                ),
            )
            // Robolectric has no H.264 decoder, so wait for durationMs > 0 (header + SeekMap + Tracks read).
            waitUntil("$path duration known") {
                ctrl.uiState.value.durationMs > 0L || ctrl.uiState.value.lastError != null
            }
            idle()
        }

        // 1. MKV with chapters: chapters published on uiState when duration is known.
        startAndWaitForDuration("/chapters.mkv")
        assertTrue("MKV duration parsed", ctrl.uiState.value.durationMs > 0L)
        assertEquals(
            listOf("Opening", "Episode", "End Credits", "Post-Credits Scene", "Credits"),
            ctrl.uiState.value.chapters.map { it.title },
        )

        // 2. Plain MKV without chapters: chapters reset to empty.
        startAndWaitForDuration("/plain.mkv")
        assertTrue("plain MKV duration parsed", ctrl.uiState.value.durationMs > 0L)
        assertEquals(emptyList<ContainerChapter>(), ctrl.uiState.value.chapters)

        // 3. MP4 with Nero chpl chapters: chapters published on uiState.
        startAndWaitForDuration("/chapters.mp4")
        assertTrue("MP4 duration parsed", ctrl.uiState.value.durationMs > 0L)
        assertEquals(
            listOf("Opening", "Episode", "End Credits", "Post-Credits Scene", "Credits"),
            ctrl.uiState.value.chapters.map { it.title },
        )

        // Release controller before checking HTTP open counts so no loader can issue further requests.
        ctrl.release()
        controller = null
        idle()

        val mkvChapterOpens = hitsByPath["/chapters.mkv"]?.get() ?: 0
        assertTrue(
            "MKV HTTP opens ($mkvChapterOpens) must stay within extractor open sequence (${velvetMkvOpens.size})",
            mkvChapterOpens in 1..velvetMkvOpens.size,
        )
        assertEquals("MP4 chapters must add zero extra HTTP range requests", velvetMp4Opens.size, hitsByPath["/chapters.mp4"]?.get())
    }

    @Test
    fun matroskaEditionsFilterHiddenPreferDefaultKeepNestedBoundaryAndPreferEnglishDisplay() {
        // Build a minimal valid EBML + Segment + Chapters stream containing:
        // - Edition 1: hidden (EditionFlagHidden = 1) -> must be ignored
        // - Edition 2: visible, non-default
        // - Edition 3: visible, default (EditionFlagDefault = 1) -> must win, containing:
        //   - ChapterAtom 1 (0..40s): jpn display first + eng display ("Opening") second + nested sub-chapter (kept as unclassified boundary)
        //   - ChapterAtom 2 (disabled, ChapterFlagEnabled = 0) -> must be skipped
        //   - ChapterAtom 3 (hidden, ChapterFlagHidden = 1) -> must be skipped
        //   - ChapterAtom 4 (40s..120s): untitled (keeps boundary so Opening stops at 40s!)
        val ebmlHeader = ebmlElement(
            0x1A45DFA3,
            ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4),
        )
        val editionHidden = ebmlElement(
            0x45B9,
            ebmlUint(0x45BD, 1) +
                ebmlUint(0x45DB, 1) +
                ebmlElement(0xB6, ebmlUint(0x91, 0L) + ebmlElement(0x80, ebmlString(0x85, "Hidden"))),
        )
        val editionFallback = ebmlElement(
            0x45B9,
            ebmlElement(0xB6, ebmlUint(0x91, 0L) + ebmlElement(0x80, ebmlString(0x85, "Fallback"))),
        )
        val nestedSubChapter = ebmlElement(
            0xB6,
            ebmlUint(0x91, 5_000_000_000L) +
                ebmlElement(0x80, ebmlString(0x85, "Nested Sub")),
        )
        val ch1 = ebmlElement(
            0xB6,
            ebmlUint(0x91, 0L) +
                ebmlUint(0x92, 40_000_000_000L) +
                ebmlElement(0x80, ebmlString(0x85, "オープニング") + ebmlString(0x437C, "jpn")) +
                ebmlElement(0x80, ebmlString(0x85, "Opening") + ebmlString(0x437C, "eng")) +
                nestedSubChapter,
        )
        val chDisabled = ebmlElement(
            0xB6,
            ebmlUint(0x91, 10_000_000_000L) +
                ebmlUint(0x4598, 0L) +
                ebmlElement(0x80, ebmlString(0x85, "Disabled")),
        )
        val chHidden = ebmlElement(
            0xB6,
            ebmlUint(0x91, 20_000_000_000L) +
                ebmlUint(0x98, 1L) +
                ebmlElement(0x80, ebmlString(0x85, "Hidden Chapter")),
        )
        val chUntitled = ebmlElement(
            0xB6,
            ebmlUint(0x91, 40_000_000_000L) + ebmlUint(0x92, 120_000_000_000L),
        )
        val editionDefault = ebmlElement(
            0x45B9,
            ebmlUint(0x45DB, 1) + ch1 + chDisabled + chHidden + chUntitled,
        )
        val chaptersElement = ebmlElement(0x1043A770, editionHidden + editionFallback + editionDefault)
        val segment = ebmlElement(0x18538067, chaptersElement)
        val stream = ebmlHeader + segment

        var captured: List<ContainerChapter> = emptyList()
        val extractor = TrackFlagsMatroskaExtractor(onChapters = { captured = it })
        extractor.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = error("unused")
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) = Unit
            },
        )
        val dataSource = ByteArrayDataSource(stream)
        dataSource.open(DataSpec(Uri.parse("memory://chapters.mkv")))
        val input = DefaultExtractorInput(dataSource, 0L, stream.size.toLong())
        val pos = PositionHolder()
        while (extractor.read(input, pos) != Extractor.RESULT_END_OF_INPUT) {
            // drain header
        }
        assertEquals(
            listOf(
                ContainerChapter.fromMs(
                    "Opening",
                    0L,
                    40_000L,
                    children = listOf(ContainerChapter.fromMs("Nested Sub", 5_000L, null)),
                ),
                ContainerChapter.fromMs(null, 40_000L, 120_000L),
            ),
            captured,
        )
    }

    @Test
    fun parseNeroChplHandlesVersion0AndMalformedBoxesSafely() {
        // Version 0 chpl (no extra 4 reserved bytes between flags and count) inside udta.
        val chplPayload = ByteArrayOutputStream().apply {
            write(0) // version 0
            write(byteArrayOf(0, 0, 0)) // flags
            write(2) // count = 2
            // Chapter 1: 0ms, "Intro"
            write(longToBeBytes(0L))
            write(5)
            write("Intro".toByteArray(Charsets.UTF_8))
            // Chapter 2: 30_000ms (300_000_000 * 100ns), "Story"
            write(longToBeBytes(300_000_000L))
            write(5)
            write("Story".toByteArray(Charsets.UTF_8))
        }.toByteArray()
        val chplBox = mp4Box("chpl", chplPayload)
        val parsed = parseNeroChplFromUdta(chplBox, 0, chplBox.size)
        assertEquals(
            listOf(ContainerChapter.fromMs("Intro", 0L), ContainerChapter.fromMs("Story", 30_000L)),
            parsed,
        )

        // Truncated/corrupted udta returns empty cleanly without throwing.
        assertEquals(emptyList<ContainerChapter>(), parseNeroChplFromUdta(byteArrayOf(0, 0, 0, 4), 0, 4))
    }

    @Test
    fun matroskaIgnoresChapterSegmentUidAtomsAndOrderedEditionsReferencingExternalSegments() {
        val ebmlHeader = ebmlElement(
            0x1A45DFA3,
            ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4),
        )
        val externalUid = ByteArray(16) { (it + 1).toByte() }

        // Case 1: Ordered edition referencing an external OP.mkv via ChapterSegmentUID (0x6E67).
        // Even its local-looking "Episode" chapter belongs to the stitched virtual timeline, so
        // the whole ordered external edition must be ignored.
        val orderedExternalEdition = ebmlElement(
            0x45B9,
            ebmlUint(0x45DB, 1) + // EditionFlagDefault = 1
                ebmlUint(0x45DD, 1) + // EditionFlagOrdered = 1
                ebmlElement(
                    0xB6,
                    ebmlUint(0x91, 0L) +
                        ebmlUint(0x92, 90_000_000_000L) +
                        ebmlElement(0x6E67, externalUid) +
                        ebmlElement(0x80, ebmlString(0x85, "Opening")),
                ) +
                ebmlElement(
                    0xB6,
                    ebmlUint(0x91, 0L) +
                        ebmlUint(0x92, 1_200_000_000_000L) +
                        ebmlElement(0x80, ebmlString(0x85, "Episode")),
                ),
        )
        val orderedOnlyStream = ebmlHeader + ebmlElement(0x18538067, ebmlElement(0x1043A770, orderedExternalEdition))
        assertEquals(emptyList<ContainerChapter>(), extractMkvChaptersFromBytes(orderedOnlyStream))

        // Case 2: Non-ordered edition with one ChapterAtom carrying ChapterSegmentUID (0x6E67)
        // alongside local chapters -> only the external-segment atom is ignored; local chapters stay.
        val mixedNonOrderedEdition = ebmlElement(
            0x45B9,
            ebmlElement(
                0xB6,
                ebmlUint(0x91, 0L) +
                    ebmlUint(0x92, 90_000_000_000L) +
                    ebmlElement(0x6E67, externalUid) +
                    ebmlElement(0x80, ebmlString(0x85, "Opening")),
            ) +
                ebmlElement(
                    0xB6,
                    ebmlUint(0x91, 1_200_000_000_000L) +
                        ebmlUint(0x92, 1_300_000_000_000L) +
                        ebmlElement(0x80, ebmlString(0x85, "End Credits")),
                ),
        )
        // When paired with the ordered external edition above, the ordered external edition is
        // ignored so this non-ordered edition wins, minus its external atom.
        val fallbackStream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, orderedExternalEdition + mixedNonOrderedEdition),
        )
        assertEquals(
            listOf(ContainerChapter.fromMs("End Credits", 1_200_000L, 1_300_000L)),
            extractMkvChaptersFromBytes(fallbackStream),
        )
    }

    @Test
    fun parseNeroChplRejects64BitBoxSizeOverflowWithoutCrashing() {
        // Place a decoy chpl box inside a `free` box payload starting at byte 8, followed by a
        // 64-bit extended box whose size overflows `pos + boxSize` to a negative Long whose low
        // 32 bits equal 8. Without the overflow-safe `boxSize > limit - pos` check, the parser
        // wraps backwards to byte 8 and mistakenly parses the decoy chpl inside `free`.
        val decoyChplPayload = ByteArrayOutputStream().apply {
            write(0)
            write(byteArrayOf(0, 0, 0))
            write(1)
            write(longToBeBytes(0L))
            write(5)
            write("Intro".toByteArray(Charsets.UTF_8))
        }.toByteArray()
        val decoyChpl = mp4Box("chpl", decoyChplPayload)
        val freeWithDecoy = mp4Box("free", decoyChpl)
        val pos = freeWithDecoy.size
        // pos + overflowSize == Long.MIN_VALUE + 8 (negative Long, low 32 bits == 8).
        val overflowSize = Long.MAX_VALUE - pos + 9L
        val overflowBox = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 1)) // size == 1 -> 64-bit extended size follows
            write("free".toByteArray(Charsets.US_ASCII))
            write(longToBeBytes(overflowSize))
        }.toByteArray()
        val udta = freeWithDecoy + overflowBox
        assertEquals(emptyList<ContainerChapter>(), parseNeroChplFromUdta(udta, 0, udta.size))
    }

    @Test
    fun mp4ChaptersExtractorReadsChplInsideUdtaLargerThanOneMegabyte() {
        // Construct a synthetic moov -> udta (> 1 MB, e.g. large cover art before chpl) and feed
        // it through Mp4ChaptersExtractor's readFully path.
        val bigCoverPadding = mp4Box("free", ByteArray(1_100_000))
        val chplPayload = ByteArrayOutputStream().apply {
            write(1) // version 1
            write(byteArrayOf(0, 0, 0)) // flags
            write(byteArrayOf(0, 0, 0, 0)) // reserved
            write(2)
            write(longToBeBytes(0L))
            write(7)
            write("Opening".toByteArray(Charsets.UTF_8))
            write(longToBeBytes(900_000_000L))
            write(7)
            write("Episode".toByteArray(Charsets.UTF_8))
        }.toByteArray()
        val udtaBox = mp4Box("udta", bigCoverPadding + mp4Box("chpl", chplPayload))
        val moovBox = mp4Box("moov", udtaBox)

        // Drive the exact 4-arg header / 3-arg payload read sequence Mp4Extractor uses.
        var captured: List<ContainerChapter> = emptyList()
        val fakeMp4Delegate = object : Extractor {
            override fun sniff(input: androidx.media3.extractor.ExtractorInput) = true
            override fun init(output: ExtractorOutput) = Unit
            override fun read(input: androidx.media3.extractor.ExtractorInput, seekPosition: PositionHolder): Int {
                val hdr = ByteArray(8)
                // Read moov header (4-arg)
                if (!input.readFully(hdr, 0, 8, true)) return Extractor.RESULT_END_OF_INPUT
                // Read udta header (4-arg)
                if (!input.readFully(hdr, 0, 8, true)) return Extractor.RESULT_END_OF_INPUT
                // Read udta payload (3-arg)
                val payload = ByteArray(udtaBox.size - 8)
                input.readFully(payload, 0, payload.size)
                return Extractor.RESULT_END_OF_INPUT
            }
            override fun seek(position: Long, timeUs: Long) = Unit
            override fun release() = Unit
        }
        val wrapped = Mp4ChaptersExtractor(fakeMp4Delegate) { captured = it }
        wrapped.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = error("unused")
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) = Unit
            },
        )
        val ds = ByteArrayDataSource(moovBox)
        ds.open(DataSpec(Uri.parse("memory://big-udta.mp4")))
        wrapped.read(DefaultExtractorInput(ds, 0L, moovBox.size.toLong()), PositionHolder())

        assertEquals(
            listOf(ContainerChapter.fromMs("Opening", 0L), ContainerChapter.fromMs("Episode", 90_000L)),
            captured,
        )
    }

    @Test
    fun parseNeroChplBoundsChildBoxScanCountInLargePathologicalUdta() {
        val chplPayload = ByteArrayOutputStream().apply {
            write(0)
            write(byteArrayOf(0, 0, 0))
            write(1)
            write(longToBeBytes(0L))
            write(7)
            write("Opening".toByteArray(Charsets.UTF_8))
        }.toByteArray()
        val chplBox = mp4Box("chpl", chplPayload)
        val tinyFree = mp4Box("free", ByteArray(0))

        // Pathological udta with 300 tiny boxes before chpl exceeds the scan cap and stops early.
        val out = ByteArrayOutputStream(300 * tinyFree.size + chplBox.size)
        repeat(300) { out.write(tinyFree) }
        out.write(chplBox)
        val pathological = out.toByteArray()
        assertEquals(emptyList<ContainerChapter>(), parseNeroChplFromUdta(pathological, 0, pathological.size))
    }

    @Test
    fun nestedMatroskaChapterAtomEndsPrecedingCreditsSpan() {
        val ebmlHeader = ebmlElement(
            0x1A45DFA3,
            ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4),
        )
        val nestedMidCreditsScene = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_250_000_000_000L) + // 20:50
                ebmlUint(0x92, 1_290_000_000_000L) + // 21:30
                ebmlElement(0x80, ebmlString(0x85, "Mid-credits scene")),
        )
        val creditsWithNestedScene = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_200_000_000_000L) + // 20:00
                ebmlUint(0x92, 1_440_000_000_000L) + // 24:00
                ebmlElement(0x80, ebmlString(0x85, "End Credits")) +
                nestedMidCreditsScene,
        )
        val hiddenParentWithNested = ebmlElement(
            0xB6,
            ebmlUint(0x91, 600_000_000_000L) +
                ebmlElement(0xB6, ebmlUint(0x91, 610_000_000_000L)) +
                ebmlUint(0x98, 1L), // ChapterFlagHidden = 1 placed AFTER nested child
        )
        val edition = ebmlElement(0x45B9, creditsWithNestedScene + hiddenParentWithNested)
        val stream = ebmlHeader + ebmlElement(0x18538067, ebmlElement(0x1043A770, edition))

        val chapters = extractMkvChaptersFromBytes(stream)
        assertEquals(
            listOf(
                ContainerChapter.fromMs(
                    "End Credits",
                    1_200_000L,
                    1_440_000L,
                    children = listOf(ContainerChapter.fromMs("Mid-credits scene", 1_250_000L, 1_290_000L)),
                ),
            ),
            chapters,
        )
        val merged = SkipSegmentMerger.merge(
            SkipSegmentMerger.chapterEvidence(chapters, durationMs = 1_440_000L),
            durationMs = 1_440_000L,
        )
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_200_000L, 1_250_000L, CHAPTERS)),
            merged,
        )
    }

    @Test
    fun nestedMidCreditsSceneInsideOrdinaryChapterProtectsRemoteCredits() {
        val ebmlHeader = ebmlElement(
            0x1A45DFA3,
            ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4),
        )
        val nestedMidCreditsScene = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_250_000_000_000L) + // 20:50
                ebmlUint(0x92, 1_290_000_000_000L) + // 21:30
                ebmlElement(0x80, ebmlString(0x85, "Mid-credits scene")),
        )
        val ordinaryChapterWithNestedScene = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_080_000_000_000L) + // 18:00
                ebmlUint(0x92, 1_440_000_000_000L) + // 24:00
                ebmlElement(0x80, ebmlString(0x85, "Chapter 12")) +
                nestedMidCreditsScene,
        )
        val edition = ebmlElement(0x45B9, ordinaryChapterWithNestedScene)
        val stream = ebmlHeader + ebmlElement(0x18538067, ebmlElement(0x1043A770, edition))

        val chapters = extractMkvChaptersFromBytes(stream)
        assertEquals(
            listOf(
                ContainerChapter.fromMs(
                    "Chapter 12",
                    1_080_000L,
                    1_440_000L,
                    children = listOf(ContainerChapter.fromMs("Mid-credits scene", 1_250_000L, 1_290_000L)),
                ),
            ),
            chapters,
        )
        val remoteCredits = listOf(
            com.velvet.core.model.skip.SkipEvidence.Segment(
                source = com.velvet.core.model.skip.SkipSource.THE_INTRO_DB,
                type = CREDITS,
                startMs = 1_200_000L, // 20:00
                endMs = 1_440_000L, // 24:00
            ),
        )
        val merged = SkipSegmentMerger.merge(
            SkipSegmentMerger.chapterEvidence(chapters, durationMs = 1_440_000L) + remoteCredits,
            durationMs = 1_440_000L,
        )
        assertEquals(
            listOf(
                SkipSegment(CREDITS, 1_200_000L, 1_250_000L, com.velvet.core.model.skip.SkipSource.THE_INTRO_DB),
            ),
            merged,
        )
    }

    @Test
    fun nestedEndingWithoutExplicitEndNeverExtendsPastParentEnd() {
        val ebmlHeader = ebmlElement(
            0x1A45DFA3,
            ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4),
        )
        // Parent End Credits 20:00..21:30 with final nested Ending starting at 20:30 and NO explicit end.
        // Media duration is 24:00; Skip Credits must stop at 21:30 (parent end), never 24:00.
        val nestedEnding = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_230_000_000_000L) + // 20:30, no ChapterTimeEnd
                ebmlElement(0x80, ebmlString(0x85, "Ending")),
        )
        val parentCredits = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_200_000_000_000L) + // 20:00
                ebmlUint(0x92, 1_290_000_000_000L) + // 21:30
                ebmlElement(0x80, ebmlString(0x85, "End Credits")) +
                nestedEnding,
        )
        val stream = ebmlHeader + ebmlElement(0x18538067, ebmlElement(0x1043A770, ebmlElement(0x45B9, parentCredits)))
        val chapters = extractMkvChaptersFromBytes(stream)
        val merged = SkipSegmentMerger.merge(
            SkipSegmentMerger.chapterEvidence(chapters, durationMs = 1_440_000L),
            durationMs = 1_440_000L,
        )
        assertEquals(
            listOf(
                SkipSegment(CREDITS, 1_200_000L, 1_230_000L, CHAPTERS),
                SkipSegment(CREDITS, 1_230_000L, 1_290_000L, CHAPTERS),
            ),
            merged,
        )

        // Nested Opening without explicit end inside a 21-min Episode parent must NOT turn into a 21-min skip.
        val nestedOpening = ebmlElement(
            0xB6,
            ebmlUint(0x91, 0L) + ebmlElement(0x80, ebmlString(0x85, "Opening")),
        )
        val parentEpisode = ebmlElement(
            0xB6,
            ebmlUint(0x91, 0L) +
                ebmlUint(0x92, 1_260_000_000_000L) + // 21:00
                ebmlElement(0x80, ebmlString(0x85, "Episode")) +
                nestedOpening,
        )
        val epStream = ebmlHeader + ebmlElement(0x18538067, ebmlElement(0x1043A770, ebmlElement(0x45B9, parentEpisode)))
        val epChapters = extractMkvChaptersFromBytes(epStream)
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(epChapters, durationMs = 1_440_000L),
                durationMs = 1_440_000L,
            ),
        )
    }

    @Test
    fun protectedPostCreditsSceneIsNotShortenedByNestedChapterWithOpenEndedChild() {
        val ebmlHeader = ebmlElement(
            0x1A45DFA3,
            ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4),
        )
        // Post-Credits Scene 21:00..22:00 containing a 21:00..21:30 chapter with an open-ended child.
        // Neither the nested chapter nor its child's parent-end bound (21:30) may shorten the
        // 21:00..22:00 protected scene: no Skip Credits may appear before 22:00.
        val openEndedGrandchild = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) + // 21:00, no ChapterTimeEnd
                ebmlElement(0x80, ebmlString(0x85, "Dialogue")),
        )
        val innerChapter = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) + // 21:00
                ebmlUint(0x92, 1_290_000_000_000L) + // 21:30
                ebmlElement(0x80, ebmlString(0x85, "Part 1")) +
                openEndedGrandchild,
        )
        val postCreditsScene = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) + // 21:00
                ebmlUint(0x92, 1_320_000_000_000L) + // 22:00
                ebmlElement(0x80, ebmlString(0x85, "Post-Credits Scene")) +
                innerChapter,
        )
        val nestedStream = ebmlHeader + ebmlElement(0x18538067, ebmlElement(0x1043A770, ebmlElement(0x45B9, postCreditsScene)))
        val nestedChapters = extractMkvChaptersFromBytes(nestedStream)

        // Remote credits 21:00..24:00 must shift past the full 21:00..22:00 scene -> 22:00..24:00 (no skip at 21:30).
        val remoteFromSceneStart = listOf(
            com.velvet.core.model.skip.SkipEvidence.Segment(
                source = com.velvet.core.model.skip.SkipSource.THE_INTRO_DB,
                type = CREDITS,
                startMs = 1_260_000L, // 21:00
                endMs = 1_440_000L, // 24:00
            ),
        )
        assertEquals(
            listOf(
                SkipSegment(CREDITS, 1_320_000L, 1_440_000L, com.velvet.core.model.skip.SkipSource.THE_INTRO_DB),
            ),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(nestedChapters, durationMs = 1_440_000L) + remoteFromSceneStart,
                durationMs = 1_440_000L,
            ),
        )

        // Remote credits 20:00..24:00 must clip to the scene start 21:00 (never skip into or across 21:00..22:00).
        val remoteBeforeScene = listOf(
            com.velvet.core.model.skip.SkipEvidence.Segment(
                source = com.velvet.core.model.skip.SkipSource.THE_INTRO_DB,
                type = CREDITS,
                startMs = 1_200_000L, // 20:00
                endMs = 1_440_000L, // 24:00
            ),
        )
        assertEquals(
            listOf(
                SkipSegment(CREDITS, 1_200_000L, 1_260_000L, com.velvet.core.model.skip.SkipSource.THE_INTRO_DB),
            ),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(nestedChapters, durationMs = 1_440_000L) + remoteBeforeScene,
                durationMs = 1_440_000L,
            ),
        )

        // Same check when the 21:00..21:30 chapter with an open-ended child is a top-level sibling of Post-Credits Scene 21:00..22:00.
        val plainPostCredits = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) +
                ebmlUint(0x92, 1_320_000_000_000L) +
                ebmlElement(0x80, ebmlString(0x85, "Post-Credits Scene")),
        )
        val siblingStream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, plainPostCredits + innerChapter)),
        )
        val siblingChapters = extractMkvChaptersFromBytes(siblingStream)
        assertEquals(
            listOf(
                SkipSegment(CREDITS, 1_320_000L, 1_440_000L, com.velvet.core.model.skip.SkipSource.THE_INTRO_DB),
            ),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(siblingChapters, durationMs = 1_440_000L) + remoteFromSceneStart,
                durationMs = 1_440_000L,
            ),
        )

        // Post-Credits Scene without explicit end (21:00..null) containing a nested child at 21:10..21:30
        // followed by a top-level sibling at 22:00 still protects the full 21:00..22:00 span.
        val openPostCredits = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) +
                ebmlElement(0x80, ebmlString(0x85, "Post-Credits Scene")) +
                ebmlElement(
                    0xB6,
                    ebmlUint(0x91, 1_270_000_000_000L) +
                        ebmlUint(0x92, 1_290_000_000_000L) +
                        ebmlElement(0x80, ebmlString(0x85, "Subbeat")),
                ),
        )
        val finalCreditsSibling = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_320_000_000_000L) +
                ebmlElement(0x80, ebmlString(0x85, "Credits")),
        )
        val openSceneStream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, openPostCredits + finalCreditsSibling)),
        )
        val openSceneChapters = extractMkvChaptersFromBytes(openSceneStream)
        assertEquals(
            listOf(
                SkipSegment(CREDITS, 1_320_000L, 1_440_000L, CHAPTERS),
            ),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(openSceneChapters, durationMs = 1_440_000L) + remoteFromSceneStart,
                durationMs = 1_440_000L,
            ),
        )
    }

    @Test
    fun overlappingSiblingCreditsDoesNotShortenNestedProtectedSceneInsideParentExplicitEnd() {
        val ebmlHeader = ebmlElement(
            0x1A45DFA3,
            ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4),
        )
        // Parent chapter explicitly encloses a nested Post-Credits Scene from 21:00 to 22:00,
        // while a sibling chapter starts End Credits at 21:30..24:00.
        // The overlapping sibling must NOT clip the protected scene to 21:30:
        // - No Skip Credits at 21:30 (chapter credits shift to 22:00..24:00).
        // - Remote credits 20:00..24:00 are cut at 21:00.
        val nestedProtectedScene = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) + // 21:00
                ebmlUint(0x92, 1_320_000_000_000L) + // 22:00
                ebmlElement(0x80, ebmlString(0x85, "Post-Credits Scene")),
        )
        val parentChapter = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) + // 21:00
                ebmlUint(0x92, 1_320_000_000_000L) + // 22:00
                ebmlElement(0x80, ebmlString(0x85, "Chapter 12")) +
                nestedProtectedScene,
        )
        val overlappingSiblingCredits = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_290_000_000_000L) + // 21:30
                ebmlUint(0x92, 1_440_000_000_000L) + // 24:00
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val stream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, parentChapter + overlappingSiblingCredits)),
        )
        val chapters = extractMkvChaptersFromBytes(stream)
        val chapterOnlyMerged = SkipSegmentMerger.merge(
            SkipSegmentMerger.chapterEvidence(chapters, durationMs = 1_440_000L),
            durationMs = 1_440_000L,
        )
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_320_000L, 1_440_000L, CHAPTERS)),
            chapterOnlyMerged,
        )

        // Same check when remote credits span 20:00..24:00 alongside the chapters.
        val remoteCredits = listOf(
            com.velvet.core.model.skip.SkipEvidence.Segment(
                source = com.velvet.core.model.skip.SkipSource.THE_INTRO_DB,
                type = CREDITS,
                startMs = 1_200_000L, // 20:00
                endMs = 1_440_000L, // 24:00
            ),
        )
        val remoteOnlyWithParent = extractMkvChaptersFromBytes(
            ebmlHeader + ebmlElement(0x18538067, ebmlElement(0x1043A770, ebmlElement(0x45B9, parentChapter))),
        )
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_200_000L, 1_260_000L, com.velvet.core.model.skip.SkipSource.THE_INTRO_DB)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(remoteOnlyWithParent, durationMs = 1_440_000L) + remoteCredits,
                durationMs = 1_440_000L,
            ),
        )
    }

    @Test
    fun openEndedParentWithProtectedChildSurvivesEarlierAndOverlappingSiblings() {
        val ebmlHeader = ebmlElement(
            0x1A45DFA3,
            ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4),
        )
        val nestedProtected = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) + // 21:00
                ebmlUint(0x92, 1_320_000_000_000L) + // 22:00
                ebmlElement(0x80, ebmlString(0x85, "Post-Credits Scene")),
        )
        val openEndedParent = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_080_000_000_000L) + // 18:00, NO ChapterTimeEnd
                ebmlElement(0x80, ebmlString(0x85, "Chapter 12")) +
                nestedProtected,
        )

        // 1a. Credits sibling at 20:30 under open-ended parent must NOT hide the 21:00..22:00 scene.
        val creditsAt2030 = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_230_000_000_000L) + // 20:30
                ebmlUint(0x92, 1_440_000_000_000L) + // 24:00
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val stream2030 = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, openEndedParent + creditsAt2030)),
        )
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_230_000L, 1_260_000L, CHAPTERS)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(stream2030), 1_440_000L),
                1_440_000L,
            ),
        )

        // 1b. Ordinary sibling at 20:30 under open-ended parent + remote credits 20:00..24:00 -> cut at 21:00.
        val ordinaryAt2030 = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_230_000_000_000L) +
                ebmlElement(0x80, ebmlString(0x85, "Chapter 13")),
        )
        val streamOrdinary2030 = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, openEndedParent + ordinaryAt2030)),
        )
        val remoteCredits = listOf(
            com.velvet.core.model.skip.SkipEvidence.Segment(
                source = com.velvet.core.model.skip.SkipSource.THE_INTRO_DB,
                type = CREDITS,
                startMs = 1_200_000L, // 20:00
                endMs = 1_440_000L, // 24:00
            ),
        )
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_200_000L, 1_260_000L, com.velvet.core.model.skip.SkipSource.THE_INTRO_DB)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(streamOrdinary2030), 1_440_000L) + remoteCredits,
                1_440_000L,
            ),
        )

        // 1c. Credits sibling at 21:30 under open-ended parent must NOT clip the 21:00..22:00 scene to 21:30.
        val creditsAt2130 = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_290_000_000_000L) + // 21:30
                ebmlUint(0x92, 1_440_000_000_000L) + // 24:00
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val stream2130 = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, openEndedParent + creditsAt2130)),
        )
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_320_000L, 1_440_000L, CHAPTERS)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(stream2130), 1_440_000L),
                1_440_000L,
            ),
        )

        // 1d. Explicit parent ending at 21:00 with a protected child starting exactly at 21:00 must
        // NOT lose the child's start in the extractor before merging.
        val parentEndingAt2100 = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_080_000_000_000L) + // 18:00
                ebmlUint(0x92, 1_260_000_000_000L) + // 21:00
                ebmlElement(0x80, ebmlString(0x85, "Chapter 12")) +
                nestedProtected,
        )
        val streamBoundary2100 = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, parentEndingAt2100)),
        )
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_200_000L, 1_260_000L, com.velvet.core.model.skip.SkipSource.THE_INTRO_DB)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(streamBoundary2100), 1_440_000L) + remoteCredits,
                1_440_000L,
            ),
        )
    }

    @Test
    fun zeroAndSubMillisecondCreditsChaptersNeverProduceSkipSpans() {
        val ebmlHeader = ebmlElement(
            0x1A45DFA3,
            ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4),
        )
        // Zero-length End Credits (start == end == 21:00) in a 24-minute episode must NOT become 21:00..24:00.
        val zeroCredits = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) +
                ebmlUint(0x92, 1_260_000_000_000L) +
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val zeroStream = ebmlHeader + ebmlElement(0x18538067, ebmlElement(0x1043A770, ebmlElement(0x45B9, zeroCredits)))
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(zeroStream), 1_440_000L),
                1_440_000L,
            ),
        )

        // Sub-millisecond End Credits (length 0.5 ms = 500_000 ns) must also produce no skip span.
        val halfMsCredits = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) +
                ebmlUint(0x92, 1_260_000_500_000L) +
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val halfMsStream = ebmlHeader + ebmlElement(0x18538067, ebmlElement(0x1043A770, ebmlElement(0x45B9, halfMsCredits)))
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(halfMsStream), 1_440_000L),
                1_440_000L,
            ),
        )

        // Sub-second End Credits (length 500 ms) also produces no skip span, yet still acts as a boundary.
        val halfSecCredits = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) +
                ebmlUint(0x92, 1_260_500_000_000L) +
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val precedingCredits = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_200_000_000_000L) +
                ebmlElement(0x80, ebmlString(0x85, "Credits")),
        )
        val boundaryStream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, precedingCredits + halfSecCredits)),
        )
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_200_000L, 1_260_000L, CHAPTERS)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(boundaryStream), 1_440_000L),
                1_440_000L,
            ),
        )
    }

    @Test
    fun malformedCreditsBeforeParentAndInvertedEndSuppressChapterSkipsWhileGuardingRemote() {
        val ebmlHeader = ebmlElement(
            0x1A45DFA3,
            ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4),
        )
        val remoteCredits = listOf(
            com.velvet.core.model.skip.SkipEvidence.Segment(
                source = com.velvet.core.model.skip.SkipSource.THE_INTRO_DB,
                type = CREDITS,
                startMs = 1_200_000L, // 20:00
                endMs = 1_440_000L, // 24:00
            ),
        )

        // 1. Credits child placed before its parent (Episode 0..21:00, Closing 21:00..24:00 with
        //    nested End Credits 20:30..20:45) fails well-formedness -> zero chapter skips.
        val episodeChapter = ebmlElement(
            0xB6,
            ebmlUint(0x91, 0L) +
                ebmlUint(0x92, 1_260_000_000_000L) + // 21:00
                ebmlElement(0x80, ebmlString(0x85, "Episode")),
        )
        val creditsBeforeParent = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_230_000_000_000L) + // 20:30 (before parent 21:00!)
                ebmlUint(0x92, 1_245_000_000_000L) + // 20:45
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val protectedSceneAt2130 = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_290_000_000_000L) + // 21:30
                ebmlUint(0x92, 1_320_000_000_000L) + // 22:00
                ebmlElement(0x80, ebmlString(0x85, "Post-Credits Scene")),
        )
        val closingWithEarlyChild = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) + // 21:00
                ebmlUint(0x92, 1_440_000_000_000L) + // 24:00
                ebmlElement(0x80, ebmlString(0x85, "Closing")) +
                creditsBeforeParent +
                protectedSceneAt2130,
        )
        val earlyChildStream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, episodeChapter + closingWithEarlyChild)),
        )
        val earlyChildChapters = extractMkvChaptersFromBytes(earlyChildStream)
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(earlyChildChapters, 1_440_000L), 1_440_000L),
        )
        // Remote skips still apply and are still guarded by the file's protected scene at 21:30.
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_200_000L, 1_290_000L, com.velvet.core.model.skip.SkipSource.THE_INTRO_DB)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(earlyChildChapters, 1_440_000L) + remoteCredits,
                1_440_000L,
            ),
        )

        // 2a. Inverted credits marker: explicit end 0.5 ms before start (21:00 -> 20:59.9995) fails
        //     well-formedness -> zero chapter skips (never falls back to 24:00 duration).
        val invertedCredits = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) + // 21:00.000
                ebmlUint(0x92, 1_259_999_500_000L) + // 20:59.9995 (0.5 ms before start)
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val invertedStream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, invertedCredits + protectedSceneAt2130)),
        )
        val invertedChapters = extractMkvChaptersFromBytes(invertedStream)
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(SkipSegmentMerger.chapterEvidence(invertedChapters, 1_440_000L), 1_440_000L),
        )
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_200_000L, 1_290_000L, com.velvet.core.model.skip.SkipSource.THE_INTRO_DB)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(invertedChapters, 1_440_000L) + remoteCredits,
                1_440_000L,
            ),
        )

        // 2b. Inverted credits marker within the SAME millisecond (0.5 ms before start: .8ms -> .3ms).
        val sameMsInvertedCredits = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_800_000L) +
                ebmlUint(0x92, 1_260_000_300_000L) +
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val sameMsInvertedStream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, sameMsInvertedCredits)),
        )
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(sameMsInvertedStream), 1_440_000L),
                1_440_000L,
            ),
        )

        // 3. Sub-second rounding: a 999.2 ms credits interval straddling a millisecond boundary
        //    (1260000.9 ms -> 1261000.1 ms) must NOT inflate to 1_000 ms on independent truncation.
        val almostOneSecondCredits = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_900_000L) +
                ebmlUint(0x92, 1_261_000_100_000L) +
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val almostOneSecondStream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, almostOneSecondCredits)),
        )
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(almostOneSecondStream), 1_440_000L),
                1_440_000L,
            ),
        )

        // 4. Well-formed file still produces its expected chapter skips.
        val wellFormedEdition = ebmlElement(
            0x45B9,
            ebmlElement(
                0xB6,
                ebmlUint(0x91, 0L) +
                    ebmlUint(0x92, 90_000_000_000L) +
                    ebmlElement(0x80, ebmlString(0x85, "Opening")),
            ) +
                ebmlElement(
                    0xB6,
                    ebmlUint(0x91, 90_000_000_000L) +
                        ebmlUint(0x92, 1_260_000_000_000L) +
                        ebmlElement(0x80, ebmlString(0x85, "Episode")),
                ) +
                ebmlElement(
                    0xB6,
                    ebmlUint(0x91, 1_260_000_000_000L) +
                        ebmlUint(0x92, 1_440_000_000_000L) +
                        ebmlElement(0x80, ebmlString(0x85, "End Credits")),
                ),
        )
        val wellFormedStream = ebmlHeader + ebmlElement(0x18538067, ebmlElement(0x1043A770, wellFormedEdition))
        assertEquals(
            listOf(
                SkipSegment(INTRO, 0L, 90_000L, CHAPTERS),
                SkipSegment(CREDITS, 1_260_000L, 1_440_000L, CHAPTERS),
            ),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(wellFormedStream), 1_440_000L),
                1_440_000L,
            ),
        )
    }

    @Test
    fun sameMillisecondAndSameTimestampNextChapterBoundsOpenEndedCredits() {
        val ebmlHeader = ebmlElement(
            0x1A45DFA3,
            ebmlString(0x4282, "matroska") + ebmlUint(0x4287, 4),
        )

        // 1. Round-10 fixture: in a 24-minute episode, open-ended End Credits at 21:00.0003
        //    followed by Episode at 21:00.0008 (0.5 ms apart, same millisecond) must be bounded
        //    by Episode and dropped under the < 1 s rule rather than falling back to 24:00.
        val creditsAt21000003 = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_300_000L) +
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val episodeAt21000008 = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_800_000L) +
                ebmlElement(0x80, ebmlString(0x85, "Episode")),
        )
        val sameMsStream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, creditsAt21000003 + episodeAt21000008)),
        )
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(sameMsStream), 1_440_000L),
                1_440_000L,
            ),
        )

        // 2. Exact same nanosecond start: open-ended End Credits at 21:00.0000 followed by Episode
        //    at 21:00.0000 must also be bounded (>=, not >) and yield no credits skip.
        val creditsAtExact2100 = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) +
                ebmlElement(0x80, ebmlString(0x85, "End Credits")),
        )
        val episodeAtExact2100 = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_000_000L) +
                ebmlElement(0x80, ebmlString(0x85, "Episode")),
        )
        val sameNsStream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, creditsAtExact2100 + episodeAtExact2100)),
        )
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(sameNsStream), 1_440_000L),
                1_440_000L,
            ),
        )

        // 3. Parent and child sharing an exact sub-ms nanosecond end (24:00.0005) stay well-formed
        //    and produce the expected credits skip instead of disagreeing on rounded end ms.
        val sharedSubMsEndParent = ebmlElement(
            0xB6,
            ebmlUint(0x91, 1_260_000_100_000L) +
                ebmlUint(0x92, 1_440_000_500_000L) +
                ebmlElement(0x80, ebmlString(0x85, "Closing")) +
                ebmlElement(
                    0xB6,
                    ebmlUint(0x91, 1_260_000_900_000L) +
                        ebmlUint(0x92, 1_440_000_500_000L) +
                        ebmlElement(0x80, ebmlString(0x85, "End Credits")),
                ),
        )
        val sharedSubMsEndStream = ebmlHeader + ebmlElement(
            0x18538067,
            ebmlElement(0x1043A770, ebmlElement(0x45B9, sharedSubMsEndParent)),
        )
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_260_001L, 1_440_000L, CHAPTERS)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(extractMkvChaptersFromBytes(sharedSubMsEndStream), 1_440_000L),
                1_440_000L,
            ),
        )

        // 4. MP4 Nero chpl same-millisecond boundary (100-ns precision): End Credits at 21:00.0003
        //    followed by Episode at 21:00.0008 must also yield no credits skip.
        val chplPayload = ByteArrayOutputStream().apply {
            write(0)
            write(byteArrayOf(0, 0, 0))
            write(2)
            write(longToBeBytes(12_600_003_000L)) // 21:00.0003 in 100-ns units
            write(11)
            write("End Credits".toByteArray(Charsets.UTF_8))
            write(longToBeBytes(12_600_008_000L)) // 21:00.0008 in 100-ns units
            write(7)
            write("Episode".toByteArray(Charsets.UTF_8))
        }.toByteArray()
        val chplBox = mp4Box("chpl", chplPayload)
        val chplChapters = parseNeroChplFromUdta(chplBox, 0, chplBox.size)
        assertEquals(
            emptyList<SkipSegment>(),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(chplChapters, 1_440_000L),
                1_440_000L,
            ),
        )
    }

    @Test
    fun mp4ChplTruncatedAndUnreadableTitlesStillActAsBoundaries() {
        // Case 1: Entry 2 has a valid timestamp at 20:50 (1_250_000ms), but its title bytes are truncated.
        // It must still emit an unclassified boundary at 20:50 so End Credits ends at 20:50, not 24:00.
        val truncatedPayload = ByteArrayOutputStream().apply {
            write(0) // version 0
            write(byteArrayOf(0, 0, 0)) // flags
            write(2) // count = 2
            write(longToBeBytes(12_000_000_000L)) // 1_200_000 ms (20:00)
            write(11)
            write("End Credits".toByteArray(Charsets.UTF_8))
            write(longToBeBytes(12_500_000_000L)) // 1_250_000 ms (20:50)
            write(20) // claims 20 bytes, only 4 follow
            write("Mid-".toByteArray(Charsets.UTF_8))
        }.toByteArray()
        val truncatedBox = mp4Box("chpl", truncatedPayload)
        val truncatedChapters = parseNeroChplFromUdta(truncatedBox, 0, truncatedBox.size)
        assertEquals(
            listOf(
                ContainerChapter.fromMs("End Credits", 1_200_000L),
                ContainerChapter.fromMs(null, 1_250_000L),
            ),
            truncatedChapters,
        )
        assertEquals(
            listOf(SkipSegment(CREDITS, 1_200_000L, 1_250_000L, CHAPTERS)),
            SkipSegmentMerger.merge(
                SkipSegmentMerger.chapterEvidence(truncatedChapters, 1_440_000L),
                1_440_000L,
            ),
        )

        // Case 2: Entry 2 has invalid UTF-8 bytes as its title; it stays an unclassified boundary at 90s.
        val unreadablePayload = ByteArrayOutputStream().apply {
            write(0)
            write(byteArrayOf(0, 0, 0))
            write(2)
            write(longToBeBytes(0L))
            write(7)
            write("Opening".toByteArray(Charsets.UTF_8))
            write(longToBeBytes(900_000_000L)) // 90_000 ms
            write(3)
            write(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte()))
        }.toByteArray()
        val unreadableBox = mp4Box("chpl", unreadablePayload)
        val unreadableChapters = parseNeroChplFromUdta(unreadableBox, 0, unreadableBox.size)
        assertEquals(
            listOf(
                ContainerChapter.fromMs("Opening", 0L),
                ContainerChapter.fromMs(null, 90_000L),
            ),
            unreadableChapters,
        )
    }

    private fun extractMkvChaptersFromBytes(stream: ByteArray): List<ContainerChapter> {
        var captured: List<ContainerChapter> = emptyList()
        val extractor = TrackFlagsMatroskaExtractor(onChapters = { captured = it })
        extractor.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = error("unused")
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) = Unit
            },
        )
        val dataSource = ByteArrayDataSource(stream)
        dataSource.open(DataSpec(Uri.parse("memory://chapters.mkv")))
        val input = DefaultExtractorInput(dataSource, 0L, stream.size.toLong())
        val pos = PositionHolder()
        while (extractor.read(input, pos) != Extractor.RESULT_END_OF_INPUT) {
            // drain
        }
        return captured
    }

    // ---- minimal EBML & MP4 box builders for unit fixtures ----

    private fun ebmlElement(id: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeId(out, id)
        writeVintSize(out, payload.size)
        out.write(payload)
        return out.toByteArray()
    }

    private fun ebmlUint(id: Int, value: Long): ByteArray {
        val bytes = ByteArrayOutputStream()
        var v = value
        val stack = ArrayDeque<Byte>()
        do {
            stack.addFirst((v and 0xFF).toByte())
            v = v ushr 8
        } while (v > 0L)
        for (b in stack) bytes.write(b.toInt())
        return ebmlElement(id, bytes.toByteArray())
    }

    private fun ebmlString(id: Int, value: String): ByteArray = ebmlElement(id, value.toByteArray(Charsets.UTF_8))

    private fun writeId(out: ByteArrayOutputStream, id: Int) {
        when {
            id > 0xFFFFFF -> {
                out.write((id ushr 24) and 0xFF)
                out.write((id ushr 16) and 0xFF)
                out.write((id ushr 8) and 0xFF)
                out.write(id and 0xFF)
            }
            id > 0xFFFF -> {
                out.write((id ushr 16) and 0xFF)
                out.write((id ushr 8) and 0xFF)
                out.write(id and 0xFF)
            }
            id > 0xFF -> {
                out.write((id ushr 8) and 0xFF)
                out.write(id and 0xFF)
            }
            else -> out.write(id and 0xFF)
        }
    }

    private fun writeVintSize(out: ByteArrayOutputStream, size: Int) {
        when {
            size < 0x7F -> out.write(0x80 or size)
            size < 0x3FFF -> {
                out.write(0x40 or (size ushr 8))
                out.write(size and 0xFF)
            }
            else -> {
                out.write(0x20 or (size ushr 16))
                out.write((size ushr 8) and 0xFF)
                out.write(size and 0xFF)
            }
        }
    }

    private fun mp4Box(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        val out = ByteArrayOutputStream(size)
        out.write((size ushr 24) and 0xFF)
        out.write((size ushr 16) and 0xFF)
        out.write((size ushr 8) and 0xFF)
        out.write(size and 0xFF)
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun longToBeBytes(v: Long): ByteArray = ByteArray(8) { i -> ((v ushr ((7 - i) * 8)) and 0xFF).toByte() }
}
