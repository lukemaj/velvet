package com.velvet.player

import android.net.Uri
import android.util.SparseArray
import androidx.annotation.OptIn
import androidx.media3.common.*
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.*
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.*
import androidx.media3.extractor.mkv.EbmlProcessor
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import com.velvet.core.model.skip.ContainerChapter
import java.io.IOException
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wraps Media3's [DefaultExtractorsFactory] to:
 * 1. Upgrade MKV E-AC-3 JOC syncframes to `audio/eac3-joc` for Atmos HAL passthrough.
 * 2. Re-emit track [Format] after seek/IOException to prevent `SampleQueue.commitSample` NPE.
 * 3. Read Matroska role flags, `LanguageBCP47`, chapters, and bulk-parse MKV `Cues`.
 * 4. Keep AV1 tracks on their base codec when their Dolby Vision profile belongs to another codec.
 */
@OptIn(UnstableApi::class)
internal class VelvetExtractorsFactory(
    private val delegate: ExtractorsFactory = DefaultExtractorsFactory(),
    private val onChapters: (List<ContainerChapter>) -> Unit = {},
) : ExtractorsFactory {
    override fun createExtractors(): Array<Extractor> = wrap(delegate.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: MutableMap<String, MutableList<String>>): Array<Extractor> =
        wrap(delegate.createExtractors(uri, responseHeaders))

    private fun wrap(extractors: Array<Extractor>): Array<Extractor> = Array(extractors.size) { i ->
        when (val ex = extractors[i]) {
            is MatroskaExtractor -> {
                val withFlags = TrackFlagsMatroskaExtractor(onChapters = onChapters)
                MatroskaJocAndFormatGuardExtractor(withFlags, withFlags::roleFlags, withFlags::bcp47Language)
            }
            is Mp4Extractor -> Mp4ChaptersExtractor(ex, onChapters = onChapters)
            else -> ex
        }
    }
}

/**
 * ProgressiveMediaSource factory backed by [ReadAheadDataSource] + [OpenGuardedProgressiveMediaExtractor]
 * so a failed `open()` on a seek target preserves `positionHolder.position` for direct retry.
 */
@OptIn(UnstableApi::class)
internal fun createVelvetMediaSourceFactory(
    upstreamDataSourceFactory: DataSource.Factory,
    extractorsFactory: ExtractorsFactory = VelvetExtractorsFactory(),
): ProgressiveMediaSource.Factory {
    val pendingInputActive = ThreadLocal<AtomicBoolean>()
    val dataSourceFactory = DataSource.Factory {
        val active = AtomicBoolean(false)
        pendingInputActive.set(active)
        ReadAheadDataSource(upstreamDataSourceFactory.createDataSource()) { active.set(false) }
    }
    val progressiveExtractorFactory = ProgressiveMediaExtractor.Factory {
        val active = pendingInputActive.get()?.also { pendingInputActive.remove() } ?: AtomicBoolean(false)
        OpenGuardedProgressiveMediaExtractor(BundledExtractorsAdapter(extractorsFactory), active)
    }
    return ProgressiveMediaSource.Factory(dataSourceFactory, progressiveExtractorFactory)
        .setLoadErrorHandlingPolicy(FailFastExpiredUrlLoadErrorHandlingPolicy())
}

@OptIn(UnstableApi::class)
internal fun createVelvetMediaSourceFactoryWithSubtitles(
    videoDataSourceFactory: DataSource.Factory,
    subtitleDataSourceFactory: DataSource.Factory,
    subtitleParserFactory: SubtitleParser.Factory,
    extractorsFactory: ExtractorsFactory = VelvetExtractorsFactory(),
): MediaSource.Factory {
    val videoFactory = createVelvetMediaSourceFactory(videoDataSourceFactory, extractorsFactory)
    var subtitleErrorPolicy: LoadErrorHandlingPolicy? = null
    return object : MediaSource.Factory {
        override fun setDrmSessionManagerProvider(p: DrmSessionManagerProvider) = apply { videoFactory.setDrmSessionManagerProvider(p) }
        override fun setLoadErrorHandlingPolicy(p: LoadErrorHandlingPolicy) = apply {
            videoFactory.setLoadErrorHandlingPolicy(p)
            subtitleErrorPolicy = p
        }
        override fun getSupportedTypes(): IntArray = videoFactory.supportedTypes
        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val subs = mediaItem.localConfiguration?.subtitleConfigurations.orEmpty()
            if (subs.isEmpty()) return videoFactory.createMediaSource(mediaItem)
            val sources = ArrayList<MediaSource>(1 + subs.size).apply {
                add(videoFactory.createMediaSource(mediaItem))
                subs.forEach {
                    add(createLazyExternalSubtitleMediaSource(it, subtitleDataSourceFactory, subtitleParserFactory, subtitleErrorPolicy))
                }
            }
            return MergingMediaSource(*sources.toTypedArray())
        }
    }
}

@OptIn(UnstableApi::class)
internal class OpenGuardedProgressiveMediaExtractor(
    private val delegate: ProgressiveMediaExtractor,
    private val inputActive: AtomicBoolean,
) : ProgressiveMediaExtractor by delegate {
    override fun init(
        dataReader: DataReader,
        uri: Uri,
        responseHeaders: MutableMap<String, MutableList<String>>,
        position: Long,
        length: Long,
        output: ExtractorOutput,
    ) {
        delegate.init(dataReader, uri, responseHeaders, position, length, output)
        inputActive.set(true)
    }

    override fun getCurrentInputPosition(): Long =
        if (inputActive.get()) delegate.getCurrentInputPosition() else C.INDEX_UNSET.toLong()

    override fun release() {
        inputActive.set(false)
        delegate.release()
    }
}

@OptIn(UnstableApi::class)
internal class MatroskaJocAndFormatGuardExtractor(
    private val delegate: Extractor,
    private val roleFlagsFor: (trackNumber: Int) -> Int = { 0 },
    private val languageFor: (trackNumber: Int) -> String? = { null },
) : Extractor {
    private val trackedOutputs = mutableListOf<Eac3JocAndFormatGuardTrackOutput>()
    private val cuesSniffer: CuesHeaderSniffer? =
        (delegate as? TrackFlagsMatroskaExtractor)?.let { target -> CuesHeaderSniffer().also { target.cuesHeaderSniffer = it } }
    private var seekMapEmitted = false

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        val trackFlags = delegate as? TrackFlagsMatroskaExtractor
        delegate.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    trackFlags?.onTrackRegistered(id, type)
                    return Eac3JocAndFormatGuardTrackOutput(
                        output.track(id, type),
                        type,
                        roleFlagsFor(id),
                        languageFor(id),
                        isAv1 = trackFlags?.isCurrentTrackAv1() == true,
                    )
                        .also { trackedOutputs.add(it) }
                }

                override fun endTracks() = output.endTracks()

                override fun seekMap(seekMap: SeekMap) {
                    seekMapEmitted = true
                    val override = trackFlags?.consumePendingBulkSeekMap()
                    trackFlags?.onSeekMapEmitted()
                    output.seekMap(override ?: seekMap)
                }
            },
        )
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val wrapped = if (cuesSniffer != null && !seekMapEmitted) cuesSniffer.wrap(input) else input
        return try {
            delegate.read(wrapped, seekPosition)
        } catch (e: IOException) {
            trackedOutputs.forEach { it.onExtractorSeek() }
            throw e
        }
    }

    override fun seek(position: Long, timeUs: Long) {
        cuesSniffer?.reset()
        trackedOutputs.forEach { it.onExtractorSeek() }
        delegate.seek(position, timeUs)
    }

    override fun release() {
        cuesSniffer?.reset()
        (delegate as? TrackFlagsMatroskaExtractor)?.clearBulkCuesBuffer()
        trackedOutputs.clear()
        delegate.release()
    }
}

@OptIn(UnstableApi::class)
internal class Eac3JocAndFormatGuardTrackOutput(
    private val delegate: TrackOutput,
    private val trackType: Int,
    private val extraRoleFlags: Int = 0,
    private val languageOverride: String? = null,
    private val isAv1: Boolean = false,
) : TrackOutput {
    private var lastFormat: Format? = null
    private var formatNeedsReemit = false
    private var firstSampleCommitted = false
    private var jocSniffNeeded = false
    private var sniffBuffer: ByteArray? = null
    private var sniffLength = 0

    fun onExtractorSeek() {
        if (lastFormat != null) formatNeedsReemit = true
        sniffLength = 0
    }

    override fun format(incoming: Format) {
        val needsFlags = extraRoleFlags != 0 && incoming.roleFlags and extraRoleFlags != extraRoleFlags
        val needsLang = languageOverride != null && incoming.language != languageOverride
        // Media3 can replace the AV1 MIME type with Dolby Vision using a profile for another codec.
        val needsAv1Fallback = isAv1 && incoming.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION &&
            incoming.codecs?.substringBefore('.') in listOf("dvhe", "dvh1", "dvav", "dva1")
        val format = if (needsFlags || needsLang || needsAv1Fallback) {
            incoming.buildUpon()
                .setRoleFlags(incoming.roleFlags or extraRoleFlags)
                .apply { if (needsLang) setLanguage(languageOverride) }
                .apply { if (needsAv1Fallback) setSampleMimeType(MimeTypes.VIDEO_AV1).setCodecs(null) }
                .build()
        } else incoming
        lastFormat = format
        formatNeedsReemit = false
        if (trackType == C.TRACK_TYPE_AUDIO && format.sampleMimeType == MimeTypes.AUDIO_E_AC3 && sniffBuffer == null) {
            jocSniffNeeded = true
            sniffBuffer = ByteArray(MAX_SNIFF_BYTES)
            sniffLength = 0
        }
        delegate.format(format)
    }

    @Throws(IOException::class)
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        if (!jocSniffNeeded) return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
        val tmp = ByteArray(length.coerceAtMost(READ_CHUNK_BYTES))
        val read = input.read(tmp, 0, tmp.size)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw java.io.EOFException()
        }
        appendSniffBytes(tmp, 0, read)
        delegate.sampleData(ParsableByteArray(tmp, read), read, sampleDataPart)
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (jocSniffNeeded && length > 0) appendSniffBytes(data.data, data.position, length)
        delegate.sampleData(data, length, sampleDataPart)
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        if (jocSniffNeeded) {
            jocSniffNeeded = false
            val buf = sniffBuffer
            val len = sniffLength
            sniffBuffer = null
            sniffLength = 0
            val cur = lastFormat
            if (buf != null && cur != null && len >= MIN_EAC3_HEADER_BYTES &&
                sniffEac3MimeType(buf, len) == MimeTypes.AUDIO_E_AC3_JOC && cur.sampleMimeType != MimeTypes.AUDIO_E_AC3_JOC
            ) {
                val upgraded = cur.buildUpon().setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC).build()
                lastFormat = upgraded
                formatNeedsReemit = false
                firstSampleCommitted = true
                delegate.format(upgraded)
            }
        }
        if (formatNeedsReemit || !firstSampleCommitted) {
            formatNeedsReemit = false
            firstSampleCommitted = true
            lastFormat?.let(delegate::format)
        }
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
    }

    private fun appendSniffBytes(src: ByteArray, offset: Int, length: Int) {
        val buf = sniffBuffer ?: return
        val toCopy = minOf(length, buf.size - sniffLength)
        if (toCopy <= 0) return
        System.arraycopy(src, offset, buf, sniffLength, toCopy)
        sniffLength += toCopy
    }

    companion object {
        private const val MAX_SNIFF_BYTES = 256
        private const val MIN_EAC3_HEADER_BYTES = 16
        private const val READ_CHUNK_BYTES = 4096

        internal fun sniffEac3MimeType(bytes: ByteArray, length: Int): String? {
            if (length < MIN_EAC3_HEADER_BYTES || bytes[0] != 0x0B.toByte() || bytes[1] != 0x77.toByte()) return null
            return runCatching { Ac3Util.parseAc3SyncframeInfo(ParsableBitArray(bytes, length)).mimeType }.getOrNull()
        }
    }
}

/**
 * [MatroskaExtractor] adding track role flags (`FlagHearingImpaired`/`FlagVisualImpaired`/`FlagCommentary`),
 * `LanguageBCP47`, in-band `Chapters`, and single-read bulk `Cues` parsing into [BulkMatroskaSeekMap].
 */
@OptIn(UnstableApi::class)
internal class TrackFlagsMatroskaExtractor(
    private val onChapters: (List<ContainerChapter>) -> Unit = {},
    private val maxBulkCuesBytes: Int = DEFAULT_MAX_BULK_CUES_BYTES,
) : MatroskaExtractor(DefaultSubtitleParserFactory(), 0) {
    private val pending = IdentityHashMap<Any, Int>()
    private val byTrackNumber = HashMap<Int, Int>()
    private val pendingLanguage = IdentityHashMap<Any, String>()
    private val languageByTrackNumber = HashMap<Int, String>()

    private class ChapterDisplayDraft(var text: String? = null, var language: String? = null, var languageBcp47: String? = null)
    private class ChapterDraft(
        var startNs: Long? = null,
        var endNs: Long? = null,
        var hidden: Boolean = false,
        var enabled: Boolean = true,
        var hasExternalSegment: Boolean = false,
        var currentDisplay: ChapterDisplayDraft? = null,
        val displays: MutableList<ChapterDisplayDraft> = mutableListOf(),
        val children: MutableList<ContainerChapter> = mutableListOf(),
    )
    private class EditionDraft(
        var isDefault: Boolean = false,
        var hidden: Boolean = false,
        var ordered: Boolean = false,
        var referencesExternalSegment: Boolean = false,
        val chapters: MutableList<ContainerChapter> = mutableListOf(),
    )

    private var inChapters = false
    private val editions = mutableListOf<EditionDraft>()
    private var currentEdition: EditionDraft? = null
    private val chapterStack = ArrayDeque<ChapterDraft>()
    internal var cuesHeaderSniffer: CuesHeaderSniffer? = null
    private var seekMapEmitted = false
    private var pendingBulkSeekMap: SeekMap? = null
    private var bulkCuesBuffer: ByteArray? = null
    private var bulkCuesStartPos = -1L
    private var bulkCuesFilled = 0

    private var segmentContentPosition = -1L
    private var segmentContentSize = -1L
    private var timecodeScale = C.TIME_UNSET
    private var durationTimecode = C.TIME_UNSET
    private var durationUs = C.TIME_UNSET
    private var currentTrackFlagDefault = true
    private val registeredTracks = SparseArray<Int>()
    private val trackDefaultFlags = SparseArray<Boolean>()
    private var primarySeekTrackNumber = -1

    var extractedChapters: List<ContainerChapter> = emptyList()
        private set

    fun onTrackRegistered(trackNumber: Int, trackType: Int) {
        registeredTracks.put(trackNumber, trackType)
        trackDefaultFlags.put(trackNumber, currentTrackFlagDefault)
    }

    fun consumePendingBulkSeekMap(): SeekMap? = pendingBulkSeekMap.also { pendingBulkSeekMap = null }
    fun onSeekMapEmitted() { seekMapEmitted = true }
    fun roleFlags(trackNumber: Int): Int = byTrackNumber[trackNumber] ?: 0
    fun bcp47Language(trackNumber: Int): String? = languageByTrackNumber[trackNumber]
    // Media3 announces each track while closing its TrackEntry, before clearing the current track.
    fun isCurrentTrackAv1(): Boolean = getCurrentTrack(ID_TRACK_ENTRY).codecId == "V_AV1"

    override fun seek(position: Long, timeUs: Long) {
        pendingBulkSeekMap = null; clearBulkCuesBuffer(); resetChapterDrafts(); super.seek(position, timeUs)
    }

    internal fun clearBulkCuesBuffer() { bulkCuesBuffer = null; bulkCuesStartPos = -1L; bulkCuesFilled = 0 }

    override fun isLevel1Element(id: Int): Boolean = id == ID_CHAPTERS || super.isLevel1Element(id)

    override fun getElementType(id: Int): Int = when (id) {
        ID_CUES -> {
            val resuming = bulkCuesBuffer != null && cuesHeaderSniffer?.currentPosition() == bulkCuesStartPos + bulkCuesFilled
            val bulkSize = if (resuming) bulkCuesBuffer!!.size else (cuesHeaderSniffer?.matchBulkCuesSize(maxBulkCuesBytes) ?: -1)
            when {
                bulkSize < 0 -> super.getElementType(id)
                seekMapEmitted -> EbmlProcessor.ELEMENT_TYPE_UNKNOWN
                else -> EbmlProcessor.ELEMENT_TYPE_BINARY
            }
        }
        ID_FLAG_HEARING_IMPAIRED, ID_FLAG_VISUAL_IMPAIRED, ID_FLAG_COMMENTARY,
        ID_EDITION_FLAG_HIDDEN, ID_EDITION_FLAG_DEFAULT, ID_EDITION_FLAG_ORDERED,
        ID_CHAPTER_TIME_START, ID_CHAPTER_TIME_END, ID_CHAPTER_FLAG_HIDDEN, ID_CHAPTER_FLAG_ENABLED,
        -> EbmlProcessor.ELEMENT_TYPE_UNSIGNED_INT
        ID_LANGUAGE_BCP47, ID_CHAP_LANGUAGE, ID_CHAP_LANGUAGE_BCP47 -> EbmlProcessor.ELEMENT_TYPE_STRING
        ID_CHAPTERS, ID_EDITION_ENTRY, ID_CHAPTER_ATOM, ID_CHAPTER_DISPLAY -> EbmlProcessor.ELEMENT_TYPE_MASTER
        ID_CHAP_STRING, ID_CHAPTER_SEGMENT_UID -> EbmlProcessor.ELEMENT_TYPE_BINARY
        else -> super.getElementType(id)
    }

    override fun startMasterElement(id: Int, contentPosition: Long, contentSize: Long) {
        when (id) {
            ID_SEGMENT -> { super.startMasterElement(id, contentPosition, contentSize); segmentContentPosition = contentPosition; segmentContentSize = contentSize }
            ID_TRACK_ENTRY -> { currentTrackFlagDefault = true; super.startMasterElement(id, contentPosition, contentSize) }
            ID_CHAPTERS -> { resetChapterDrafts(); inChapters = true }
            ID_EDITION_ENTRY -> if (inChapters) { currentEdition = EditionDraft(); chapterStack.clear() }
            ID_CHAPTER_ATOM -> if (currentEdition != null) chapterStack.addLast(ChapterDraft())
            ID_CHAPTER_DISPLAY -> chapterStack.lastOrNull()?.currentDisplay = ChapterDisplayDraft()
            else -> super.startMasterElement(id, contentPosition, contentSize)
        }
    }

    override fun floatElement(id: Int, value: Double) {
        if (id == ID_DURATION) durationTimecode = value.toLong()
        super.floatElement(id, value)
    }

    override fun stringElement(id: Int, value: String) {
        when (id) {
            ID_LANGUAGE_BCP47 -> if (value.isNotBlank()) pendingLanguage[getCurrentTrack(id)] = value.trim()
            ID_CHAP_LANGUAGE -> chapterStack.lastOrNull()?.currentDisplay?.language = value.trim().takeIf { it.isNotEmpty() }
            ID_CHAP_LANGUAGE_BCP47 -> chapterStack.lastOrNull()?.currentDisplay?.languageBcp47 = value.trim().takeIf { it.isNotEmpty() }
            else -> super.stringElement(id, value)
        }
    }

    override fun binaryElement(id: Int, contentSize: Int, input: ExtractorInput) {
        when (id) {
            ID_CUES -> {
                val bytes = if (bulkCuesBuffer != null && bulkCuesBuffer!!.size == contentSize && input.position == bulkCuesStartPos + bulkCuesFilled) {
                    bulkCuesBuffer!!
                } else {
                    clearBulkCuesBuffer()
                    ByteArray(contentSize).also { bulkCuesBuffer = it; bulkCuesStartPos = input.position; bulkCuesFilled = 0 }
                }
                if (input.length != C.LENGTH_UNSET.toLong() && bulkCuesStartPos + contentSize > input.length) {
                    clearBulkCuesBuffer()
                    throw ParserException.createForMalformedContainer("Truncated MKV Cues", java.io.EOFException())
                }
                while (bulkCuesFilled < contentSize) {
                    val read = input.read(bytes, bulkCuesFilled, contentSize - bulkCuesFilled)
                    if (read == C.RESULT_END_OF_INPUT) {
                        clearBulkCuesBuffer()
                        throw ParserException.createForMalformedContainer("Truncated MKV Cues", java.io.EOFException())
                    }
                    bulkCuesFilled += read
                }
                val contentPos = bulkCuesStartPos
                clearBulkCuesBuffer()
                cuesHeaderSniffer?.onBulkCuesConsumed()
                pendingBulkSeekMap = if (segmentContentPosition >= 0L && timecodeScale != C.TIME_UNSET) {
                    buildBulkMkvSeekMap(bytes, segmentContentPosition, segmentContentSize, timecodeScale, durationUs, primarySeekTrackNumber)
                } else null
                super.startMasterElement(ID_CUES, contentPos, contentSize.toLong())
                super.endMasterElement(ID_CUES)
            }
            ID_CHAPTER_SEGMENT_UID -> {
                if (contentSize > 0) input.skipFully(contentSize)
                if (chapterStack.isNotEmpty()) {
                    currentEdition?.referencesExternalSegment = true
                    chapterStack.last().hasExternalSegment = true
                }
            }
            ID_CHAP_STRING -> {
                val display = chapterStack.lastOrNull()?.currentDisplay
                if (display == null || contentSize <= 0 || contentSize > MAX_CHAP_STRING_BYTES) {
                    if (contentSize > 0) input.skipFully(contentSize)
                    return
                }
                val bytes = ByteArray(contentSize).also { input.readFully(it, 0, contentSize) }
                var end = contentSize
                while (end > 0 && bytes[end - 1] == 0.toByte()) end--
                display.text = String(bytes, 0, end, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
            }
            else -> super.binaryElement(id, contentSize, input)
        }
    }

    override fun integerElement(id: Int, value: Long) {
        when (id) {
            ID_TIMECODE_SCALE -> { timecodeScale = value; super.integerElement(id, value) }
            ID_FLAG_DEFAULT -> { currentTrackFlagDefault = (value == 1L); super.integerElement(id, value) }
            ID_EDITION_FLAG_HIDDEN -> if (chapterStack.isEmpty()) currentEdition?.hidden = (value == 1L)
            ID_EDITION_FLAG_DEFAULT -> if (chapterStack.isEmpty()) currentEdition?.isDefault = (value == 1L)
            ID_EDITION_FLAG_ORDERED -> if (chapterStack.isEmpty()) currentEdition?.ordered = (value == 1L)
            ID_CHAPTER_TIME_START -> if (value >= 0L) chapterStack.lastOrNull()?.startNs = value
            ID_CHAPTER_TIME_END -> if (value >= 0L) chapterStack.lastOrNull()?.endNs = value
            ID_CHAPTER_FLAG_HIDDEN -> chapterStack.lastOrNull()?.hidden = (value == 1L)
            ID_CHAPTER_FLAG_ENABLED -> chapterStack.lastOrNull()?.enabled = (value != 0L)
            ID_FLAG_HEARING_IMPAIRED -> addRoleFlag(id, value, C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND)
            ID_FLAG_VISUAL_IMPAIRED -> addRoleFlag(id, value, C.ROLE_FLAG_DESCRIBES_VIDEO)
            ID_FLAG_COMMENTARY -> addRoleFlag(id, value, C.ROLE_FLAG_COMMENTARY)
            else -> super.integerElement(id, value)
        }
    }

    private fun addRoleFlag(id: Int, value: Long, role: Int) {
        if (value == 1L) {
            val track = getCurrentTrack(id)
            pending[track] = (pending[track] ?: 0) or role
        }
    }

    override fun endMasterElement(id: Int) {
        when (id) {
            ID_CHAPTER_DISPLAY -> chapterStack.lastOrNull()?.let { atom ->
                atom.currentDisplay?.let(atom.displays::add)
                atom.currentDisplay = null
            }
            ID_CHAPTER_ATOM -> {
                val d = chapterStack.removeLastOrNull() ?: return
                val startNs = d.startNs
                if (d.hidden || !d.enabled || d.hasExternalSegment || startNs == null) return
                val chapter = ContainerChapter(selectChapterTitle(d.displays), startNs, d.endNs, d.children.toList())
                if (chapterStack.isEmpty()) currentEdition?.chapters?.add(chapter) else chapterStack.last().children.add(chapter)
            }
            ID_EDITION_ENTRY -> {
                currentEdition?.let(editions::add)
                currentEdition = null
                chapterStack.clear()
            }
            ID_CHAPTERS -> {
                val eligible = editions.filter { !it.hidden && !(it.ordered && it.referencesExternalSegment) && it.chapters.isNotEmpty() }
                val result = (eligible.firstOrNull { it.isDefault } ?: eligible.firstOrNull())?.chapters?.toList().orEmpty()
                resetChapterDrafts()
                if (result.isNotEmpty()) {
                    extractedChapters = result
                    onChapters(result)
                }
            }
            ID_INFO -> {
                if (timecodeScale == C.TIME_UNSET) timecodeScale = 1_000_000L
                if (durationTimecode != C.TIME_UNSET) durationUs = Util.scaleLargeTimestamp(durationTimecode, timecodeScale, 1_000L)
                super.endMasterElement(id)
            }
            ID_TRACKS -> {
                primarySeekTrackNumber = resolvePrimarySeekTrackNumber()
                super.endMasterElement(id)
            }
            ID_TRACK_ENTRY -> {
                val track = getCurrentTrack(id)
                pending.remove(track)?.let { byTrackNumber[track.number] = it }
                pendingLanguage.remove(track)?.let { languageByTrackNumber[track.number] = it }
                super.endMasterElement(id)
            }
            else -> super.endMasterElement(id)
        }
    }

    private fun resetChapterDrafts() {
        inChapters = false
        editions.clear()
        currentEdition = null
        chapterStack.clear()
    }

    private fun selectChapterTitle(displays: List<ChapterDisplayDraft>): String? {
        val withText = displays.filter { it.text != null }
        if (withText.isEmpty()) return null
        val english = withText.firstOrNull { d ->
            val lang = (d.languageBcp47 ?: d.language ?: "eng").lowercase()
            lang == "eng" || lang == "en" || lang.startsWith("en-") || lang.startsWith("en_")
        }
        return (english ?: withText.first()).text
    }

    private fun resolvePrimarySeekTrackNumber(): Int {
        var defaultVideo = -1; var firstVideo = -1; var defaultAudio = -1; var firstAudio = -1
        for (i in 0 until registeredTracks.size()) {
            val num = registeredTracks.keyAt(i)
            val isDefault = trackDefaultFlags.get(num, true)
            when (registeredTracks.valueAt(i)) {
                C.TRACK_TYPE_VIDEO -> { if (isDefault) defaultVideo = num; if (firstVideo == -1) firstVideo = num }
                C.TRACK_TYPE_AUDIO -> { if (isDefault) defaultAudio = num; if (firstAudio == -1) firstAudio = num }
            }
        }
        return when {
            defaultVideo != -1 -> defaultVideo
            firstVideo != -1 -> firstVideo
            defaultAudio != -1 -> defaultAudio
            firstAudio != -1 -> firstAudio
            registeredTracks.size() > 0 -> registeredTracks.keyAt(0)
            else -> -1
        }
    }

    internal companion object {
        const val DEFAULT_MAX_BULK_CUES_BYTES = 16 * 1024 * 1024
        const val MAX_CHAP_STRING_BYTES = 4096
        const val ID_SEGMENT = 0x18538067; const val ID_INFO = 0x1549A966; const val ID_TIMECODE_SCALE = 0x2AD7B1
        const val ID_DURATION = 0x4489; const val ID_TRACKS = 0x1654AE6B; const val ID_FLAG_DEFAULT = 0x88
        const val ID_CUES = 0x1C53BB6B; const val ID_CUE_POINT = 0xBB; const val ID_CUE_TIME = 0xB3
        const val ID_CUE_TRACK_POSITIONS = 0xB7; const val ID_CUE_TRACK = 0xF7; const val ID_CUE_CLUSTER_POSITION = 0xF1
        const val ID_CUE_RELATIVE_POSITION = 0xF0; const val ID_TRACK_ENTRY = 0xAE; const val ID_LANGUAGE_BCP47 = 0x22B59D
        const val ID_FLAG_HEARING_IMPAIRED = 0x55AB; const val ID_FLAG_VISUAL_IMPAIRED = 0x55AC; const val ID_FLAG_COMMENTARY = 0x55AF
        const val ID_CHAPTERS = 0x1043A770; const val ID_EDITION_ENTRY = 0x45B9; const val ID_EDITION_FLAG_HIDDEN = 0x45BD
        const val ID_EDITION_FLAG_DEFAULT = 0x45DB; const val ID_EDITION_FLAG_ORDERED = 0x45DD; const val ID_CHAPTER_ATOM = 0xB6
        const val ID_CHAPTER_TIME_START = 0x91; const val ID_CHAPTER_TIME_END = 0x92; const val ID_CHAPTER_FLAG_HIDDEN = 0x98
        const val ID_CHAPTER_FLAG_ENABLED = 0x4598; const val ID_CHAPTER_SEGMENT_UID = 0x6E67; const val ID_CHAPTER_DISPLAY = 0x80
        const val ID_CHAP_STRING = 0x85; const val ID_CHAP_LANGUAGE = 0x437C; const val ID_CHAP_LANGUAGE_BCP47 = 0x437D
    }
}

/** Records the last 16 bytes read before the SeekMap is emitted to verify `ID_CUES` payload size. */
@OptIn(UnstableApi::class)
internal class CuesHeaderSniffer {
    private val ring = ByteArray(16)
    private var ringCursor = 0
    private var ringCount = 0
    private var lastEndPos = -1L
    private var lastInputLength = C.LENGTH_UNSET.toLong()
    private var activeInput: ExtractorInput? = null
    private var pendingBulkPos = -1L
    private var pendingBulkSize = -1

    fun reset() {
        ringCursor = 0; ringCount = 0; lastEndPos = -1L
        lastInputLength = C.LENGTH_UNSET.toLong(); activeInput = null
        pendingBulkPos = -1L; pendingBulkSize = -1
    }

    fun currentPosition(): Long = activeInput?.position ?: -1L
    fun onBulkCuesConsumed() { pendingBulkPos = -1L; pendingBulkSize = -1; clearRing() }

    fun wrap(input: ExtractorInput): ExtractorInput {
        activeInput = input
        return object : ExtractorInput by input {
            override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
                val pos = input.position
                return input.readFully(target, offset, length, allowEndOfInput).also { ok ->
                    if (ok) recordBytes(pos, target, offset, length, input.length)
                }
            }
            override fun readFully(target: ByteArray, offset: Int, length: Int) {
                val pos = input.position
                input.readFully(target, offset, length)
                recordBytes(pos, target, offset, length, input.length)
            }
            override fun skipFully(length: Int, allowEndOfInput: Boolean) = run { clearRing(); input.skipFully(length, allowEndOfInput) }
            override fun skipFully(length: Int) { clearRing(); input.skipFully(length) }
            override fun skip(length: Int) = run { clearRing(); input.skip(length) }
            override fun read(buffer: ByteArray, offset: Int, length: Int) = run { clearRing(); input.read(buffer, offset, length) }
        }
    }

    private fun clearRing() { ringCount = 0; lastEndPos = -1L }

    private fun recordBytes(posBefore: Long, src: ByteArray, offset: Int, length: Int, inputLength: Long) {
        if (posBefore != lastEndPos) ringCount = 0
        lastEndPos = posBefore + length
        lastInputLength = inputLength
        if (length !in 1..16) { ringCount = 0; return }
        for (i in 0 until length) ring[ringCursor++ and 15] = src[offset + i]
        ringCount = minOf(ringCount + length, 16)
    }

    fun matchBulkCuesSize(maxBytes: Int): Int {
        val currentPos = activeInput?.position ?: -1L
        if (pendingBulkPos >= 0L && currentPos == pendingBulkPos && pendingBulkSize in 0..maxBytes) return pendingBulkSize
        if (ringCount < 5 || lastEndPos < 0L) return -1
        for (vintLen in 1..8) {
            val need = 4 + vintLen
            if (ringCount < need) break
            val idStart = ringCursor - need
            if (ring[idStart and 15] != 0x1C.toByte() || ring[(idStart + 1) and 15] != 0x53.toByte() ||
                ring[(idStart + 2) and 15] != 0xBB.toByte() || ring[(idStart + 3) and 15] != 0x6B.toByte()
            ) continue
            val sizeStart = ringCursor - vintLen
            val first = ring[sizeStart and 15].toInt() and 0xFF
            if (parseEbmlVintLength(first) != vintLen) continue
            var size = (first and (0xFF ushr vintLen)).toLong()
            for (i in 1 until vintLen) size = (size shl 8) or (ring[(sizeStart + i) and 15].toInt() and 0xFF).toLong()
            if (size == (1L shl (7 * vintLen)) - 1L || size !in 0L..maxBytes.toLong()) return -1
            if (lastInputLength != C.LENGTH_UNSET.toLong() && lastEndPos + size > lastInputLength) return -1
            pendingBulkPos = lastEndPos
            pendingBulkSize = size.toInt()
            return pendingBulkSize
        }
        return -1
    }
}

private fun parseEbmlVintLength(firstByteUnsigned: Int): Int =
    if (firstByteUnsigned == 0) -1 else Integer.numberOfLeadingZeros(firstByteUnsigned) - 23

private class TrackCueBuffer(initialCapacity: Int) {
    var size = 0
    var sorted = true
    var timesUs = LongArray(initialCapacity)
    var positions = LongArray(initialCapacity)

    fun add(timeUs: Long, position: Long) {
        val n = size
        if (n > 0 && timeUs < timesUs[n - 1]) sorted = false
        if (n == timesUs.size) {
            timesUs = timesUs.copyOf(n * 2)
            positions = positions.copyOf(n * 2)
        }
        timesUs[n] = timeUs
        positions[n] = position
        size = n + 1
    }

    fun finish(): TrackCueArray {
        val t = if (size == timesUs.size) timesUs else timesUs.copyOf(size)
        val p = if (size == positions.size) positions else positions.copyOf(size)
        if (!sorted && size > 1) stableSortByTime(t, p, size)
        return TrackCueArray(t, p)
    }
}

private class TrackCueArray(val timesUs: LongArray, val positions: LongArray)

private fun stableSortByTime(times: LongArray, positions: LongArray, n: Int) {
    val tmpT = LongArray(n)
    val tmpP = LongArray(n)
    fun sort(lo: Int, hi: Int) {
        if (hi - lo <= 1) return
        val mid = (lo + hi) ushr 1
        sort(lo, mid); sort(mid, hi)
        if (times[mid - 1] <= times[mid]) return
        var i = lo; var j = mid; var k = lo
        while (i < mid && j < hi) {
            if (times[i] <= times[j]) { tmpT[k] = times[i]; tmpP[k++] = positions[i++] }
            else { tmpT[k] = times[j]; tmpP[k++] = positions[j++] }
        }
        while (i < mid) { tmpT[k] = times[i]; tmpP[k++] = positions[i++] }
        while (j < hi) { tmpT[k] = times[j]; tmpP[k++] = positions[j++] }
        System.arraycopy(tmpT, lo, times, lo, hi - lo)
        System.arraycopy(tmpP, lo, positions, lo, hi - lo)
    }
    sort(0, n)
}

@OptIn(UnstableApi::class)
private class BulkMatroskaSeekMap(
    private val perTrackCues: SparseArray<TrackCueArray>,
    private val durationUs: Long,
    private val primarySeekTrackNumber: Int,
    segmentContentPosition: Long,
    segmentContentSize: Long,
) : TrackAwareSeekMap, ChunkIndexProvider {
    private val chunkIndex: ChunkIndex? = buildChunkIndex(
        perTrackCues.get(primarySeekTrackNumber), durationUs, segmentContentPosition + segmentContentSize,
    )

    override fun isSeekable(): Boolean = isSeekable(primarySeekTrackNumber)
    override fun isSeekable(trackId: Int): Boolean = perTrackCues.get(trackId)?.timesUs?.isNotEmpty() == true
    override fun getDurationUs(): Long = durationUs
    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints = chunkIndex?.getSeekPoints(timeUs) ?: SeekMap.SeekPoints(SeekPoint.START)
    override fun getChunkIndex(): ChunkIndex? = chunkIndex

    override fun getSeekPoints(timeUs: Long, trackId: Int): SeekMap.SeekPoints {
        var cues = perTrackCues.get(trackId)
        if ((cues == null || cues.timesUs.isEmpty()) && trackId != primarySeekTrackNumber) cues = perTrackCues.get(primarySeekTrackNumber)
        if (cues == null || cues.timesUs.isEmpty()) return SeekMap.SeekPoints(SeekPoint.START)
        val times = cues.timesUs
        val positions = cues.positions
        val idx = Util.binarySearchFloor(times, timeUs, /* inclusive= */ true, /* stayInBounds= */ false)
        if (idx == -1) return SeekMap.SeekPoints(SeekPoint(times[0], positions[0]))
        val first = SeekPoint(times[idx], positions[idx])
        return if (first.timeUs < timeUs && idx + 1 < times.size) SeekMap.SeekPoints(first, SeekPoint(times[idx + 1], positions[idx + 1]))
        else SeekMap.SeekPoints(first)
    }

    private companion object {
        fun buildChunkIndex(primary: TrackCueArray?, durationUs: Long, segmentEnd: Long): ChunkIndex? {
            if (primary == null || primary.timesUs.isEmpty()) return null
            val n = primary.timesUs.size
            var timesUs = primary.timesUs
            var offsets = primary.positions
            var sizes = IntArray(n)
            var durationsUs = LongArray(n)
            for (i in 0 until n - 1) {
                sizes[i] = (offsets[i + 1] - offsets[i]).toInt()
                durationsUs[i] = timesUs[i + 1] - timesUs[i]
            }
            var last = n - 1
            while (last > 0 && timesUs[last] >= durationUs) last--
            sizes[last] = (segmentEnd - offsets[last]).toInt()
            durationsUs[last] = durationUs - timesUs[last]
            if (last < n - 1) {
                val keep = last + 1
                sizes = sizes.copyOf(keep); offsets = offsets.copyOf(keep)
                durationsUs = durationsUs.copyOf(keep); timesUs = timesUs.copyOf(keep)
            }
            return ChunkIndex(sizes, offsets, durationsUs, timesUs)
        }
    }
}

private fun readMultiByteEbmlId(bytes: ByteArray, startAfterFirst: Int, firstByte: Int, limit: Int): Long {
    val len = parseEbmlVintLength(firstByte)
    if (len !in 2..4 || startAfterFirst + len - 1 > limit) return -1L
    var v = firstByte
    var p = startAfterFirst
    for (i in 1 until len) v = (v shl 8) or (bytes[p++].toInt() and 0xFF)
    return (v.toLong() and 0xFFFF_FFFFL) or (len.toLong() shl 32)
}

private fun readMultiByteEbmlSize(bytes: ByteArray, startAfterFirst: Int, firstByte: Int, limit: Int): Long {
    val len = parseEbmlVintLength(firstByte)
    if (len !in 2..8 || startAfterFirst + len - 1 > limit) return -1L
    var v = (firstByte and (0xFF ushr len)).toLong()
    var p = startAfterFirst
    for (i in 1 until len) v = (v shl 8) or (bytes[p++].toInt() and 0xFF).toLong()
    if (v == (1L shl (7 * len)) - 1L || v < 0L || v > (limit - p).toLong()) return -1L
    return v or (len.toLong() shl 56)
}

private fun readEbmlUint(bytes: ByteArray, pos: Int, len: Int): Long {
    var v = 0L
    for (i in 0 until len) v = (v shl 8) or (bytes[pos + i].toInt() and 0xFF).toLong()
    return v
}

/** Reads one EBML element header (ID + size) starting at [startPos]; invokes [body] with `(id, dataStart, dataEnd)` or returns -1 on malformed EBML. */
private inline fun nextEbmlElement(
    bytes: ByteArray,
    startPos: Int,
    limit: Int,
    body: (id: Int, dataStart: Int, dataEnd: Int) -> Boolean,
): Int {
    var pos = startPos
    val idFirst = bytes[pos++].toInt() and 0xFF
    val id = if ((idFirst and 0x80) != 0) idFirst else {
        val packed = readMultiByteEbmlId(bytes, pos, idFirst, limit)
        if (packed < 0L) return -1
        pos += (packed ushr 32).toInt() - 1
        packed.toInt()
    }
    if (pos >= limit) return -1
    val szFirst = bytes[pos++].toInt() and 0xFF
    val elemSize = if ((szFirst and 0x80) != 0) {
        val s = szFirst and 0x7F
        if (s == 0x7F || s > limit - pos) return -1
        s
    } else {
        val packed = readMultiByteEbmlSize(bytes, pos, szFirst, limit)
        if (packed < 0L) return -1
        pos += (packed ushr 56).toInt() - 1
        (packed and 0x00FF_FFFF_FFFF_FFFFL).toInt()
    }
    val dataEnd = pos + elemSize
    return if (body(id, pos, dataEnd)) dataEnd else -1
}

/** Parses an in-memory `Cues` payload directly into [BulkMatroskaSeekMap]; returns null on malformed EBML. */
@OptIn(UnstableApi::class)
internal fun buildBulkMkvSeekMap(
    bytes: ByteArray,
    segmentContentPosition: Long,
    segmentContentSize: Long,
    timecodeScale: Long,
    durationUs: Long,
    primarySeekTrackNumber: Int,
): SeekMap? {
    val end = bytes.size
    val defaultScale = (timecodeScale == 1_000_000L)
    val initialTrackCap = (end / 18).coerceAtLeast(16)
    val buffers = SparseArray<TrackCueBuffer>(4)
    var cachedTrackId = Int.MIN_VALUE
    var cachedBuffer: TrackCueBuffer? = null
    var totalCues = 0

    var pos = 0
    while (pos < end) {
        pos = nextEbmlElement(bytes, pos, end) { id, ptStart, ptEnd ->
            if (id != TrackFlagsMatroskaExtractor.ID_CUE_POINT) return@nextEbmlElement true
            var cueTimeUs = C.TIME_UNSET
            var p = ptStart
            while (p < ptEnd) {
                p = nextEbmlElement(bytes, p, ptEnd) { cId, cStart, cEnd ->
                    val cSize = cEnd - cStart
                    when (cId) {
                        TrackFlagsMatroskaExtractor.ID_CUE_TIME -> {
                            if (cSize > 8) return@nextEbmlElement false
                            val v = readEbmlUint(bytes, cStart, cSize)
                            cueTimeUs = if (defaultScale && v in 0L..(Long.MAX_VALUE / 1_000L)) v * 1_000L
                            else Util.scaleLargeTimestamp(v, timecodeScale, 1_000L)
                        }
                        TrackFlagsMatroskaExtractor.ID_CUE_TRACK_POSITIONS -> {
                            var track = -1
                            var clusterPos = -1L
                            var tp = cStart
                            while (tp < cEnd) {
                                tp = nextEbmlElement(bytes, tp, cEnd) { tId, tStart, tEnd ->
                                    val tSize = tEnd - tStart
                                    when (tId) {
                                        TrackFlagsMatroskaExtractor.ID_CUE_TRACK -> {
                                            if (tSize > 8) return@nextEbmlElement false
                                            track = readEbmlUint(bytes, tStart, tSize).toInt()
                                        }
                                        TrackFlagsMatroskaExtractor.ID_CUE_CLUSTER_POSITION -> {
                                            if (tSize > 8) return@nextEbmlElement false
                                            if (clusterPos == -1L) clusterPos = readEbmlUint(bytes, tStart, tSize)
                                        }
                                        TrackFlagsMatroskaExtractor.ID_CUE_RELATIVE_POSITION -> if (tSize > 8) return@nextEbmlElement false
                                    }
                                    true
                                }
                                if (tp < 0) return@nextEbmlElement false
                            }
                            if (cueTimeUs != C.TIME_UNSET && track != -1 && clusterPos != -1L) {
                                val buf = if (track == cachedTrackId) cachedBuffer!! else {
                                    (buffers.get(track) ?: TrackCueBuffer(if (buffers.size() == 0) initialTrackCap else 64).also { buffers.put(track, it) })
                                        .also { cachedTrackId = track; cachedBuffer = it }
                                }
                                buf.add(cueTimeUs, segmentContentPosition + clusterPos)
                                totalCues++
                            }
                        }
                    }
                    true
                }
                if (p < 0) return@nextEbmlElement false
            }
            true
        }
        if (pos < 0) return null
    }
    if (totalCues == 0 || durationUs == C.TIME_UNSET) return SeekMap.Unseekable(durationUs)
    val finalized = SparseArray<TrackCueArray>(buffers.size())
    for (i in 0 until buffers.size()) finalized.put(buffers.keyAt(i), buffers.valueAt(i).finish())
    return BulkMatroskaSeekMap(finalized, durationUs, primarySeekTrackNumber, segmentContentPosition, segmentContentSize)
}
