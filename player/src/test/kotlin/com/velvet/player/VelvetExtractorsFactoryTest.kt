package com.velvet.player

import android.net.Uri
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class VelvetExtractorsFactoryTest {

    @Test
    fun av1WithIncompatibleDolbyVisionMappingEmitsTheAv1HdrBaseFormat() {
        val base = videoFormat(dolbyVisionMatroska(dvProfile = null))
        assertEquals(MimeTypes.VIDEO_AV1, base.sampleMimeType)
        assertEquals(C.COLOR_SPACE_BT2020, base.colorInfo?.colorSpace)
        assertEquals(C.COLOR_TRANSFER_ST2084, base.colorInfo?.colorTransfer)
        assertEquals(1, base.initializationData.size)

        for ((mapping, profile, codecs) in listOf(
            Triple("dvcC", 8, "dvhe.08.06"),
            Triple("dvvC", 8, "dvhe.08.06"),
            Triple("dvvC", 9, "dvav.09.06"),
        )) {
            val bytes = dolbyVisionMatroska(dvProfile = profile, mappingType = mapping)
            val stock = videoFormat(bytes, MatroskaExtractor(DefaultSubtitleParserFactory()))
            assertEquals(MimeTypes.VIDEO_DOLBY_VISION, stock.sampleMimeType)
            assertEquals(codecs, stock.codecs)
            assertEquals("AV1 base format for $mapping Profile $profile", base, videoFormat(bytes))
        }
    }

    @Test
    fun keepsDolbyVisionForMatchingHevcAndAv1Profiles() {
        for ((codecId, profile, codecs) in listOf(
            Triple("V_MPEGH/ISO/HEVC", 8, "dvhe.08.06"),
            Triple("V_AV1", 10, "dav1.10.06"),
        )) {
            val bytes = dolbyVisionMatroska(codecId, profile)
            val format = videoFormat(bytes)
            assertEquals(MimeTypes.VIDEO_DOLBY_VISION, format.sampleMimeType)
            assertEquals(codecs, format.codecs)
            assertEquals(videoFormat(bytes, MatroskaExtractor(DefaultSubtitleParserFactory())), format)
        }
    }

    private fun videoFormat(
        bytes: ByteArray,
        extractor: Extractor = VelvetExtractorsFactory().createExtractors()
            .single { it is MatroskaJocAndFormatGuardExtractor },
    ): Format {
        val source = ByteArrayDataSource(bytes)
        val recorder = RecordingTrackOutput()
        try {
            val size = source.open(DataSpec(Uri.parse("memory://video.mkv")))
            val input = DefaultExtractorInput(source, 0, size)
            check(extractor.sniff(input))
            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    check(type == C.TRACK_TYPE_VIDEO)
                    return recorder
                }

                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) = Unit
            })
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(input, PositionHolder()))
            return recorder.formats.first()
        } finally {
            extractor.release()
            source.close()
        }
    }

    private class RecordingTrackOutput : TrackOutput {
        val formats = mutableListOf<Format>()
        var metadataCount = 0

        override fun format(format: Format) {
            formats.add(format)
        }

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int,
        ): Int = input.read(ByteArray(length), 0, length)

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            data.skipBytes(length)
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            metadataCount++
        }
    }

    @Test
    fun upgradesMkvEac3WithJocSyncframeToAudioEac3Joc() {
        // Real E-AC-3 JOC (Dolby Digital Plus + Dolby Atmos) syncframe header bytes (addbsie=1, addbsil=1, flag_ec3_extension_type_a=1).
        val jocHeader = byteArrayOf(
            0x0b, 0x77, 0x05, 0xff.toByte(), 0x3f, 0x86.toByte(), 0x7f, 0xfa.toByte(),
            0x49, 0x00, 0x8c.toByte(), 0x20, 0x80.toByte(), 0x88.toByte(), 0x00, 0xd0.toByte(),
            0x00, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x12,
            0x02, 0x00, 0xc3.toByte(), 0x0c, 0x30, 0xc3.toByte(), 0xfe.toByte(), 0x75,
        )

        val recorder = RecordingTrackOutput()
        val guarded = Eac3JocAndFormatGuardTrackOutput(recorder, C.TRACK_TYPE_AUDIO)
        guarded.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3).setChannelCount(6).build())
        guarded.sampleData(ParsableByteArray(jocHeader), jocHeader.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        guarded.sampleMetadata(0L, C.BUFFER_FLAG_KEY_FRAME, jocHeader.size, 0, null)

        assertEquals(2, recorder.formats.size)
        assertEquals(MimeTypes.AUDIO_E_AC3, recorder.formats[0].sampleMimeType)
        assertEquals(MimeTypes.AUDIO_E_AC3_JOC, recorder.formats[1].sampleMimeType)
        assertEquals(1, recorder.metadataCount)
    }

    @Test
    fun reemitsLastFormatAfterExtractorSeekToAvoidSampleQueueNullFormat() {
        val recorder = RecordingTrackOutput()
        val guarded = Eac3JocAndFormatGuardTrackOutput(recorder, C.TRACK_TYPE_VIDEO)
        val videoFormat = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).build()
        guarded.format(videoFormat)
        guarded.onExtractorSeek()
        guarded.sampleMetadata(1000L, C.BUFFER_FLAG_KEY_FRAME, 128, 0, null)

        assertEquals(2, recorder.formats.size)
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, recorder.formats[1].sampleMimeType)
        assertEquals(1, recorder.metadataCount)
    }

    @Test
    fun addsMatroskaRoleFlagsToTheTrackFormat() {
        val recorder = RecordingTrackOutput()
        val guarded = Eac3JocAndFormatGuardTrackOutput(recorder, C.TRACK_TYPE_AUDIO, extraRoleFlags = C.ROLE_FLAG_COMMENTARY)
        guarded.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setRoleFlags(C.ROLE_FLAG_MAIN).build())
        assertEquals(C.ROLE_FLAG_MAIN or C.ROLE_FLAG_COMMENTARY, recorder.formats.single().roleFlags)
    }

    /** EBML element: id bytes, an 8-byte size, the data. */
    private fun el(id: Long, data: ByteArray): ByteArray {
        val idBytes = generateSequence(id) { it ushr 8 }.takeWhile { it != 0L }.map { it.toByte() }.toList().reversed().toByteArray()
        val size = ByteArray(8).also { b -> b[0] = 0x01; for (i in 1..7) b[i] = (data.size.toLong() ushr (8 * (7 - i))).toByte() }
        return idBytes + size + data
    }
    private fun el(id: Long, vararg children: ByteArray) = el(id, children.fold(ByteArray(0)) { acc, c -> acc + c })
    private fun uint(id: Long, value: Long) = el(id, byteArrayOf(value.toByte()))
    private fun str(id: Long, value: String) = el(id, value.toByteArray())
    private fun float(id: Long, value: Float) = el(id, java.nio.ByteBuffer.allocate(4).putFloat(value).array())

    private fun audioTrack(number: Long, legacy: String, bcp47: String?) = el(
        0xAE,
        uint(0xD7, number), uint(0x73C5, number), uint(0x83, 2), str(0x86, "A_AC3"),
        str(0x22B59C, legacy),
        *listOfNotNull(bcp47?.let { str(0x22B59D, it) }).toTypedArray(),
        el(0xE1, float(0xB5, 48_000f), uint(0x9F, 2)),
    )

    @Test
    fun matroskaLanguageBcp47IsPreferredOverTheLegacyLanguage() {
        // A minimal MKV: two AC-3 tracks whose legacy Language is "por" and whose LanguageBCP47 is
        // pt-BR and pt-PT, and a third with only the legacy Language.
        val header = el(
            0x1A45DFA3,
            uint(0x4286, 1), uint(0x42F7, 1), uint(0x42F2, 4), uint(0x42F3, 8), str(0x4282, "matroska"), uint(0x4287, 4), uint(0x4285, 2),
        )
        val segment = el(
            0x18538067,
            el(0x1549A966, el(0x2AD7B1, byteArrayOf(0x0F, 0x42, 0x40))),
            el(0x1654AE6B, audioTrack(1, "por", "pt-BR"), audioTrack(2, "por", "pt-PT"), audioTrack(3, "por", null)),
            el(0x1F43B675, uint(0xE7, 0), el(0xA3, byteArrayOf(0x81.toByte(), 0, 0, 0x80.toByte(), 0x0B, 0x77, 0, 0))),
        )
        val file = header + segment
        val extractor = VelvetExtractorsFactory().createExtractors().single { it is MatroskaJocAndFormatGuardExtractor }
        val outputs = linkedMapOf<Int, RecordingTrackOutput>()
        var tracksEnded = false
        extractor.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = RecordingTrackOutput().also { outputs[id] = it }
                override fun endTracks() {
                    tracksEnded = true
                }
                override fun seekMap(seekMap: SeekMap) = Unit
            },
        )
        val source = ByteArrayDataSource(file).apply { open(DataSpec(Uri.EMPTY)) }
        val input = DefaultExtractorInput(source, 0, file.size.toLong())
        val position = PositionHolder()
        var guard = 0
        while (!tracksEnded && guard++ < 1_000) {
            if (extractor.read(input, position) == Extractor.RESULT_END_OF_INPUT) break
        }
        assertEquals(listOf("pt-br", "pt-pt", "pt"), outputs.values.map { it.formats.last().language?.lowercase() })
    }

    @Test
    fun onExtractorSeekResetsPartialEac3SniffBufferSoRetriedJocFrameStillUpgrades() {
        val jocHeader = byteArrayOf(
            0x0b, 0x77, 0x05, 0xff.toByte(), 0x3f, 0x86.toByte(), 0x7f, 0xfa.toByte(),
            0x49, 0x00, 0x8c.toByte(), 0x20, 0x80.toByte(), 0x88.toByte(), 0x00, 0xd0.toByte(),
            0x00, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x12,
            0x02, 0x00, 0xc3.toByte(), 0x0c, 0x30, 0xc3.toByte(), 0xfe.toByte(), 0x75,
        )

        val recorder = RecordingTrackOutput()
        val guarded = Eac3JocAndFormatGuardTrackOutput(recorder, C.TRACK_TYPE_AUDIO)
        guarded.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3).setChannelCount(6).build())

        // Feed partial bytes of an aborted first sample, then seek/retry before sampleMetadata().
        val abortedPrefix = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07)
        guarded.sampleData(ParsableByteArray(abortedPrefix), abortedPrefix.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        guarded.onExtractorSeek()

        // Next sample delivers the real JOC syncframe from byte 0.
        guarded.sampleData(ParsableByteArray(jocHeader), jocHeader.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        guarded.sampleMetadata(0L, C.BUFFER_FLAG_KEY_FRAME, jocHeader.size, 0, null)

        assertEquals(MimeTypes.AUDIO_E_AC3_JOC, recorder.formats.last().sampleMimeType)
    }

    @Test
    fun velvetMediaSourceFactoryWithSubtitlesKeepsProgressiveWithoutSubsAndMergesWithSubs() {
        val dsFactory = androidx.media3.datasource.DataSource.Factory { ByteArrayDataSource(ByteArray(0)) }
        val factory = createVelvetMediaSourceFactoryWithSubtitles(
            videoDataSourceFactory = dsFactory,
            subtitleDataSourceFactory = dsFactory,
            subtitleParserFactory = SniffingSubtitleParserFactory(contentTypeForFormatId = { null }),
        )

        val videoOnly = androidx.media3.common.MediaItem.fromUri("https://media.invalid/film.mkv")
        val videoSource = factory.createMediaSource(videoOnly)
        assertEquals(
            androidx.media3.exoplayer.source.ProgressiveMediaSource::class.java,
            videoSource.javaClass,
        )

        val subConfig = androidx.media3.common.MediaItem.SubtitleConfiguration.Builder(Uri.parse("https://subs.invalid/en.srt"))
            .setMimeType(MimeTypes.APPLICATION_SUBRIP)
            .setLanguage("en")
            .setId("addon:en")
            .build()
        val withSubs = videoOnly.buildUpon().setSubtitleConfigurations(listOf(subConfig)).build()
        val merged = factory.createMediaSource(withSubs)
        assertEquals(
            androidx.media3.exoplayer.source.MergingMediaSource::class.java,
            merged.javaClass,
        )
        assertEquals(
            listOf("addon:en"),
            merged.mediaItem.localConfiguration?.subtitleConfigurations?.map { it.id },
        )
    }

    @Test
    fun externalSubtitlesPrepareLazilyWithZeroOpensAndSelected404KeepsVideoPlaying() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val mkvBytes = requireNotNull(javaClass.getResourceAsStream("/media/av-16x16-120s.mkv")).readBytes()
        val videoUri = "https://media.invalid/film.mkv"
        val missingUri = "https://subs.invalid/missing.srt"
        val enUri = "https://subs.invalid/en.srt"
        val frUri = "https://subs.invalid/fr.srt"
        val esUri = "https://subs.invalid/es.srt"
        val subUris = setOf(missingUri, enUri, frUri, esUri)

        val enSrt = "1\n00:00:00,500 --> 00:00:05,000\nHello English\n\n".toByteArray(Charsets.UTF_8)
        val frSrt = "1\n00:00:00,500 --> 00:00:05,000\nBonjour\n\n".toByteArray(Charsets.UTF_8)
        val esSrt = "1\n00:00:00,500 --> 00:00:05,000\nHola\n\n".toByteArray(Charsets.UTF_8)

        val openedSubtitleUris = java.util.concurrent.CopyOnWriteArrayList<String>()
        val subtitleContentTypes = java.util.concurrent.ConcurrentHashMap<String, String>()

        val videoFactory = androidx.media3.datasource.DataSource.Factory { ByteArrayDataSource(mkvBytes) }
        val rawSubFactory = androidx.media3.datasource.DataSource.Factory {
            object : androidx.media3.datasource.DataSource {
                private var delegate: ByteArrayDataSource? = null
                override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit
                override fun open(dataSpec: DataSpec): Long {
                    val uri = dataSpec.uri.toString()
                    openedSubtitleUris += uri
                    if (uri == missingUri) {
                        throw androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
                            404,
                            "Not Found",
                            null,
                            emptyMap(),
                            dataSpec,
                            ByteArray(0),
                        )
                    }
                    val bytes = when (uri) {
                        enUri -> enSrt
                        frUri -> frSrt
                        esUri -> esSrt
                        else -> ByteArray(0)
                    }
                    return ByteArrayDataSource(bytes).also { delegate = it }.open(dataSpec)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

                override fun getUri(): Uri? = delegate?.uri
                override fun close() {
                    delegate?.close()
                    delegate = null
                }
            }
        }
        val isolatedSubFactory = HeaderIsolatingDataSourceFactory(
            videoFactory = videoFactory,
            subtitleFactory = rawSubFactory,
            isSubtitleUri = { uri -> uri.toString() in subUris },
            subtitleContentTypes = subtitleContentTypes,
        )
        val mediaSourceFactory = createVelvetMediaSourceFactoryWithSubtitles(
            videoDataSourceFactory = videoFactory,
            subtitleDataSourceFactory = isolatedSubFactory,
            subtitleParserFactory = SniffingSubtitleParserFactory(contentTypeForFormatId = { null }),
        )

        val selector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
        val player = androidx.media3.exoplayer.ExoPlayer.Builder(
            context,
            VelvetRenderersFactory(context, ObservingMediaCodecAdapterFactory(context, { _, _ -> })),
        )
            .setMediaSourceFactory(mediaSourceFactory)
            .setTrackSelector(selector)
            .build()

        var lastCues: List<String> = emptyList()
        player.addListener(
            object : androidx.media3.common.Player.Listener {
                override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
                    lastCues = cueGroup.cues.map { it.text.toString() }
                }
            },
        )

        fun idleAndWait(what: String, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 10_000L
            while (!condition()) {
                check(System.currentTimeMillis() < deadline) {
                    "timed out waiting for $what (state=${player.playbackState}, error=${player.playerError}, opened=$openedSubtitleUris, cues=$lastCues)"
                }
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(10))
                Thread.sleep(10)
            }
        }

        try {
            val subConfigs = listOf(
                androidx.media3.common.MediaItem.SubtitleConfiguration.Builder(Uri.parse(missingUri))
                    .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                    .setLanguage("de")
                    .setId("addon:missing")
                    .build(),
                androidx.media3.common.MediaItem.SubtitleConfiguration.Builder(Uri.parse(enUri))
                    .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                    .setLanguage("en")
                    .setId("addon:en")
                    .build(),
                androidx.media3.common.MediaItem.SubtitleConfiguration.Builder(Uri.parse(frUri))
                    .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                    .setLanguage("fr")
                    .setId("addon:fr")
                    .build(),
                androidx.media3.common.MediaItem.SubtitleConfiguration.Builder(Uri.parse(esUri))
                    .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                    .setLanguage("es")
                    .setId("addon:es")
                    .build(),
            )
            val mediaItem = androidx.media3.common.MediaItem.Builder()
                .setUri(videoUri)
                .setSubtitleConfigurations(subConfigs)
                .build()

            player.setMediaItem(mediaItem)
            player.playWhenReady = true
            player.prepare()
            idleAndWait("initial STATE_READY") { player.playbackState == androidx.media3.common.Player.STATE_READY }

            assertEquals("no playback error during prepare with 404 unselected subtitle", null, player.playerError)
            assertEquals("zero external subtitle opens at prepare", emptyList<String>(), openedSubtitleUris.toList())
            val textGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            assertEquals("all 4 external subtitle tracks announced lazily", 4, textGroups.size)
            assertEquals(
                listOf(
                    MimeTypes.APPLICATION_MEDIA3_CUES,
                    MimeTypes.APPLICATION_MEDIA3_CUES,
                    MimeTypes.APPLICATION_MEDIA3_CUES,
                    MimeTypes.APPLICATION_MEDIA3_CUES,
                ),
                textGroups.map { it.getTrackFormat(0).sampleMimeType },
            )

            // Select the 404 subtitle: only missing.srt opens, and the video keeps playing with empty cues.
            val missingGroup = textGroups.single { it.getTrackFormat(0).id?.endsWith("addon:missing") == true }
            selector.parameters = selector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setOverrideForType(androidx.media3.common.TrackSelectionOverride(missingGroup.mediaTrackGroup, 0))
                .build()
            idleAndWait("404 subtitle opened") { missingUri in openedSubtitleUris }
            repeat(20) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(10))
                Thread.sleep(10)
            }
            assertEquals("only the selected 404 subtitle was opened", setOf(missingUri), openedSubtitleUris.toSet())
            assertEquals("selecting a 404 subtitle must not fail playback", null, player.playerError)
            assertEquals("video stays READY after 404 subtitle", androidx.media3.common.Player.STATE_READY, player.playbackState)
            assertEquals("404 subtitle produces an empty text track", emptyList<String>(), lastCues)

            // Switch to a healthy subtitle and verify cues render while unselected subtitles stay unopened.
            val enGroup = textGroups.single { it.getTrackFormat(0).id?.endsWith("addon:en") == true }
            selector.parameters = selector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setOverrideForType(androidx.media3.common.TrackSelectionOverride(enGroup.mediaTrackGroup, 0))
                .build()
            player.seekTo(1_000L)
            idleAndWait("English cue delivered") { lastCues == listOf("Hello English") }
            assertEquals(
                "unselected healthy subtitles (fr, es) still have zero opens",
                setOf(missingUri, enUri),
                openedSubtitleUris.toSet(),
            )
            assertEquals(null, player.playerError)
        } finally {
            player.release()
        }
    }

    @Test
    fun setLoadErrorHandlingPolicyOnSubtitleWrapperAppliesToSubtitleSources() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val mkvBytes = requireNotNull(javaClass.getResourceAsStream("/media/av-16x16-120s.mkv")).readBytes()
        val videoUri = "https://media.invalid/film.mkv"
        val failingSubUri = "https://subs.invalid/fail.srt"
        val policySeenUris = java.util.concurrent.CopyOnWriteArrayList<String>()

        val videoFactory = androidx.media3.datasource.DataSource.Factory { ByteArrayDataSource(mkvBytes) }
        val failingSubFactory = androidx.media3.datasource.DataSource.Factory {
            object : androidx.media3.datasource.DataSource {
                override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit
                override fun open(dataSpec: DataSpec): Long {
                    throw androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
                        503,
                        "Service Unavailable",
                        null,
                        emptyMap(),
                        dataSpec,
                        ByteArray(0),
                    )
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = C.RESULT_END_OF_INPUT
                override fun getUri(): Uri? = null
                override fun close() = Unit
            }
        }
        val customPolicy = object : androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(
                loadErrorInfo: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo,
            ): Long {
                policySeenUris += loadErrorInfo.loadEventInfo.dataSpec.uri.toString()
                return C.TIME_UNSET
            }
        }
        val mediaSourceFactory = createVelvetMediaSourceFactoryWithSubtitles(
            videoDataSourceFactory = videoFactory,
            subtitleDataSourceFactory = failingSubFactory,
            subtitleParserFactory = SniffingSubtitleParserFactory(contentTypeForFormatId = { null }),
        ).setLoadErrorHandlingPolicy(customPolicy)

        val selector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
        val player = androidx.media3.exoplayer.ExoPlayer.Builder(
            context,
            VelvetRenderersFactory(context, ObservingMediaCodecAdapterFactory(context, { _, _ -> })),
        )
            .setMediaSourceFactory(mediaSourceFactory)
            .setTrackSelector(selector)
            .build()

        fun idleAndWait(what: String, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 10_000L
            while (!condition()) {
                check(System.currentTimeMillis() < deadline) { "timed out waiting for $what (seen=$policySeenUris)" }
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(10))
                Thread.sleep(10)
            }
        }

        try {
            val subConfig = androidx.media3.common.MediaItem.SubtitleConfiguration.Builder(Uri.parse(failingSubUri))
                .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                .setLanguage("en")
                .setId("addon:fail")
                .build()
            player.setMediaItem(
                androidx.media3.common.MediaItem.Builder()
                    .setUri(videoUri)
                    .setSubtitleConfigurations(listOf(subConfig))
                    .build(),
            )
            player.playWhenReady = true
            player.prepare()
            idleAndWait("STATE_READY") { player.playbackState == androidx.media3.common.Player.STATE_READY }
            assertEquals("unselected failing subtitle never invokes policy", emptyList<String>(), policySeenUris.toList())

            val textGroup = player.currentTracks.groups.single { it.type == C.TRACK_TYPE_TEXT }
            selector.parameters = selector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(androidx.media3.common.TrackSelectionOverride(textGroup.mediaTrackGroup, 0))
                .build()
            idleAndWait("explicit policy consulted for selected failing subtitle") { failingSubUri in policySeenUris }
            assertEquals(listOf(failingSubUri), policySeenUris.toList())
        } finally {
            player.release()
        }
    }
}
