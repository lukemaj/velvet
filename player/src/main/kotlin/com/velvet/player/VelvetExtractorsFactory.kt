package com.velvet.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.BundledExtractorsAdapter
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaExtractor
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.createLazyExternalSubtitleMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.EbmlProcessor
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import com.velvet.core.model.skip.ContainerChapter
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wraps Media3's [DefaultExtractorsFactory] to fix Matroska playback issues on Google TV:
 * 1. [MatroskaExtractor] tags all `A_EAC3` tracks as `audio/eac3` because Matroska lacks an MP4
 *    `dec3` box; sniffing the first E-AC-3 syncframe via [Ac3Util.parseAc3SyncframeInfo] upgrades
 *    Dolby Atmos JOC streams to `audio/eac3-joc` so the Audio HAL opens `AUDIO_FORMAT_E_AC3_JOC`.
 * 2. Re-emits each track's last [Format] before its next sample after `seek()` or a read
 *    `IOException`, preventing Media3 1.9.0's `SampleQueue.commitSample` `NullPointerException`
 *    when a retry resets `SampleQueue` (`upstreamFormat == null`).
 * 3. [MatroskaExtractor] skips the `FlagCommentary`, `FlagHearingImpaired` and `FlagVisualImpaired`
 *    track flags and the `LanguageBCP47` element; [TrackFlagsMatroskaExtractor] reads the flags into
 *    the format's role flags and the BCP 47 tag over the legacy `Language`, so automatic track
 *    choice sees a flagged commentary track and keeps pt-BR apart from pt-PT.
 * The tracks are announced exactly when Media3 would announce them: the JOC upgrade applies to the
 * playing stream, so the automatic track choice ranks Atmos by label and codec instead.
 * Failed `open()` retries on extractor or viewer seeks are handled at the [ProgressiveMediaExtractor]
 * layer by [createVelvetMediaSourceFactory].
 */
@OptIn(UnstableApi::class)
internal class VelvetExtractorsFactory(
    private val delegate: ExtractorsFactory = DefaultExtractorsFactory(),
    private val onChapters: (List<ContainerChapter>) -> Unit = {},
) : ExtractorsFactory {

    override fun createExtractors(): Array<Extractor> =
        wrapExtractors(delegate.createExtractors())

    override fun createExtractors(
        uri: Uri,
        responseHeaders: MutableMap<String, MutableList<String>>,
    ): Array<Extractor> =
        wrapExtractors(delegate.createExtractors(uri, responseHeaders))

    private fun wrapExtractors(extractors: Array<Extractor>): Array<Extractor> =
        Array(extractors.size) { idx ->
            when (val extractor = extractors[idx]) {
                is MatroskaExtractor -> {
                    // Same configuration DefaultExtractorsFactory uses by default (this factory never
                    // forwards subtitle settings to it): parsed subtitles, no extra Matroska flags.
                    val withFlags = TrackFlagsMatroskaExtractor(onChapters = onChapters)
                    MatroskaJocAndFormatGuardExtractor(
                        withFlags,
                        roleFlagsFor = { trackNumber -> withFlags.roleFlags(trackNumber) },
                        languageFor = { trackNumber -> withFlags.bcp47Language(trackNumber) },
                    )
                }
                is Mp4Extractor -> Mp4ChaptersExtractor(extractor, onChapters = onChapters)
                else -> extractor
            }
        }
}

/**
 * Builds a [ProgressiveMediaSource.Factory] backed by [ReadAheadDataSource] whose extractor
 * reports [C.INDEX_UNSET] after `DataSource.open()` or `close()` until `init()` binds a new input.
 *
 * Media3 1.9.0's `ProgressiveMediaPeriod$ExtractingLoadable.load()` overwrites
 * `positionHolder.position` in its `finally` block with `getCurrentInputPosition()` whenever it
 * differs from [C.INDEX_UNSET]. Because `BundledExtractorsAdapter` keeps the previous load's
 * closed `ExtractorInput`, a failed `open()` (HTTP 5xx, header timeout) at a seek target (an
 * extractor `RESULT_SEEK` such as Matroska Cues, or a viewer seek) replaces that target with the
 * previous load's position. Returning [C.INDEX_UNSET] until `init()` succeeds keeps
 * `positionHolder.position` at the seek target so Media3 retries it directly without an extra open
 * at the old position.
 */
@OptIn(UnstableApi::class)
internal fun createVelvetMediaSourceFactory(
    upstreamDataSourceFactory: DataSource.Factory,
    extractorsFactory: ExtractorsFactory = VelvetExtractorsFactory(),
): ProgressiveMediaSource.Factory {
    val pendingInputActive = ThreadLocal<AtomicBoolean>()
    val dataSourceFactory = DataSource.Factory {
        val inputActive = AtomicBoolean(false)
        pendingInputActive.set(inputActive)
        // Extractors read element headers a few bytes at a time; serve those from memory.
        ReadAheadDataSource(upstreamDataSourceFactory.createDataSource()) {
            inputActive.set(false)
        }
    }
    val progressiveExtractorFactory = ProgressiveMediaExtractor.Factory {
        val inputActive = pendingInputActive.get()?.also { pendingInputActive.remove() } ?: AtomicBoolean(false)
        OpenGuardedProgressiveMediaExtractor(BundledExtractorsAdapter(extractorsFactory), inputActive)
    }
    return ProgressiveMediaSource.Factory(dataSourceFactory, progressiveExtractorFactory)
        .setLoadErrorHandlingPolicy(FailFastExpiredUrlLoadErrorHandlingPolicy())
}

/**
 * Composes [createVelvetMediaSourceFactory] (ReadAheadDataSource + OpenGuardedProgressiveMediaExtractor
 * + VelvetExtractorsFactory + video-only fail-fast expired-URL policy) for the video stream with
 * lazy, header-isolated external addon subtitle sources parsed by [subtitleParserFactory] and
 * merged via [MergingMediaSource].
 *
 * By default, the video stream keeps [FailFastExpiredUrlLoadErrorHandlingPolicy] while external
 * subtitle sources use Media3's default load error policy (and prepare lazily with zero HTTP opens
 * until selected). Calling [MediaSource.Factory.setLoadErrorHandlingPolicy] on the returned factory
 * applies that explicit policy to both the video and subtitle sources.
 */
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
        override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider): MediaSource.Factory {
            videoFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
            return this
        }

        override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy): MediaSource.Factory {
            videoFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            subtitleErrorPolicy = loadErrorHandlingPolicy
            return this
        }

        override fun getSupportedTypes(): IntArray = videoFactory.supportedTypes

        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val subs = mediaItem.localConfiguration?.subtitleConfigurations.orEmpty()
            if (subs.isEmpty()) return videoFactory.createMediaSource(mediaItem)
            val sources = ArrayList<MediaSource>(1 + subs.size)
            sources.add(videoFactory.createMediaSource(mediaItem))
            for (subConfig in subs) {
                sources.add(
                    createLazyExternalSubtitleMediaSource(
                        subtitleConfig = subConfig,
                        subtitleDataSourceFactory = subtitleDataSourceFactory,
                        subtitleParserFactory = subtitleParserFactory,
                        loadErrorHandlingPolicy = subtitleErrorPolicy,
                    ),
                )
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
    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        delegate.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val wrapped = Eac3JocAndFormatGuardTrackOutput(
                        delegate = output.track(id, type),
                        trackType = type,
                        extraRoleFlags = roleFlagsFor(id),
                        languageOverride = languageFor(id),
                    )
                    trackedOutputs.add(wrapped)
                    return wrapped
                }

                override fun endTracks() = output.endTracks()

                override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
            },
        )
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        try {
            delegate.read(input, seekPosition)
        } catch (e: IOException) {
            for (track in trackedOutputs) {
                track.onExtractorSeek()
            }
            throw e
        }

    override fun seek(position: Long, timeUs: Long) {
        for (track in trackedOutputs) {
            track.onExtractorSeek()
        }
        delegate.seek(position, timeUs)
    }

    override fun release() {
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
) : TrackOutput {
    private var lastFormat: Format? = null
    private var formatNeedsReemit: Boolean = false
    private var firstSampleCommitted: Boolean = false
    private var jocSniffNeeded: Boolean = false
    private var sniffBuffer: ByteArray? = null
    private var sniffLength: Int = 0

    fun onExtractorSeek() {
        if (lastFormat != null) {
            formatNeedsReemit = true
        }
        // Discard any partial syncframe bytes buffered before the seek or read error so the next
        // sample starts sniffing at byte 0.
        sniffLength = 0
    }

    override fun format(incoming: Format) {
        val needsFlags = extraRoleFlags != 0 && incoming.roleFlags and extraRoleFlags != extraRoleFlags
        val needsLanguage = languageOverride != null && incoming.language != languageOverride
        val format = if (needsFlags || needsLanguage) {
            incoming.buildUpon()
                .setRoleFlags(incoming.roleFlags or extraRoleFlags)
                .apply { if (needsLanguage) setLanguage(languageOverride) }
                .build()
        } else {
            incoming
        }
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
    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int,
    ): Int {
        if (!jocSniffNeeded) {
            return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
        }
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
        if (jocSniffNeeded && length > 0) {
            appendSniffBytes(data.data, data.position, length)
        }
        delegate.sampleData(data, length, sampleDataPart)
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?,
    ) {
        if (jocSniffNeeded) {
            jocSniffNeeded = false
            val buf = sniffBuffer
            val len = sniffLength
            sniffBuffer = null
            sniffLength = 0
            val current = lastFormat
            val upgraded = when {
                buf == null || current == null -> null
                len >= MIN_EAC3_HEADER_BYTES && sniffEac3MimeType(buf, len) == MimeTypes.AUDIO_E_AC3_JOC &&
                    current.sampleMimeType != MimeTypes.AUDIO_E_AC3_JOC ->
                    current.buildUpon().setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC).build()
                else -> null
            }
            if (upgraded != null) {
                lastFormat = upgraded
                formatNeedsReemit = false
                firstSampleCommitted = true
                delegate.format(upgraded)
            }
        }
        if (formatNeedsReemit || !firstSampleCommitted) {
            formatNeedsReemit = false
            firstSampleCommitted = true
            lastFormat?.let { delegate.format(it) }
        }
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
    }

    private fun appendSniffBytes(src: ByteArray, offset: Int, length: Int) {
        val buf = sniffBuffer ?: return
        val remaining = buf.size - sniffLength
        if (remaining <= 0) return
        val toCopy = minOf(length, remaining)
        System.arraycopy(src, offset, buf, sniffLength, toCopy)
        sniffLength += toCopy
    }

    companion object {
        private const val MAX_SNIFF_BYTES = 256
        private const val MIN_EAC3_HEADER_BYTES = 16
        private const val READ_CHUNK_BYTES = 4096

        internal fun sniffEac3MimeType(bytes: ByteArray, length: Int): String? {
            if (length < MIN_EAC3_HEADER_BYTES) return null
            // Verify E-AC-3 syncword 0x0B 0x77 before invoking Ac3Util bit reader.
            if (bytes[0] != 0x0B.toByte() || bytes[1] != 0x77.toByte()) return null
            return runCatching {
                Ac3Util.parseAc3SyncframeInfo(ParsableBitArray(bytes, length)).mimeType
            }.getOrNull()
        }
    }
}

/**
 * [MatroskaExtractor] that also reads:
 * - `FlagHearingImpaired` (0x55AB), `FlagVisualImpaired` (0x55AC), `FlagCommentary` (0x55AF) and
 *   `LanguageBCP47` (0x22B59D), which Media3 1.9.0 skips.
 * - `Chapters` (0x1043A770) -> `EditionEntry` (0x45B9) -> `ChapterAtom` (0xB6) -> `ChapterDisplay`
 *   (0x80) in-band as the header is already being read, adding zero extra HTTP range requests.
 */
@OptIn(UnstableApi::class)
internal class TrackFlagsMatroskaExtractor(
    private val onChapters: (List<ContainerChapter>) -> Unit = {},
) : MatroskaExtractor(DefaultSubtitleParserFactory(), 0) {
    private val pending = java.util.IdentityHashMap<Any, Int>()
    private val byTrackNumber = HashMap<Int, Int>()
    private val pendingLanguage = java.util.IdentityHashMap<Any, String>()
    private val languageByTrackNumber = HashMap<Int, String>()

    private data class ChapterDisplayDraft(
        var text: String? = null,
        var language: String? = null,
        var languageBcp47: String? = null,
    )

    private data class ChapterDraft(
        var startNs: Long? = null,
        var endNs: Long? = null,
        var hidden: Boolean = false,
        var enabled: Boolean = true,
        var hasExternalSegment: Boolean = false,
        var currentDisplay: ChapterDisplayDraft? = null,
        val displays: MutableList<ChapterDisplayDraft> = mutableListOf(),
        val nestedChapters: MutableList<ContainerChapter> = mutableListOf(),
        val parentEndBoundaries: MutableList<Long> = mutableListOf(),
    )

    private data class EditionDraft(
        var isDefault: Boolean = false,
        var hidden: Boolean = false,
        var ordered: Boolean = false,
        var referencesExternalSegment: Boolean = false,
        val chapters: MutableList<ContainerChapter> = mutableListOf(),
        val parentEndBoundaries: MutableList<Long> = mutableListOf(),
    )

    private var inChapters = false
    private val editions = mutableListOf<EditionDraft>()
    private var currentEdition: EditionDraft? = null
    private val chapterStack = ArrayDeque<ChapterDraft>()

    /** Chapters extracted from the chosen edition, if any. */
    var extractedChapters: List<ContainerChapter> = emptyList()
        private set

    fun roleFlags(trackNumber: Int): Int = byTrackNumber[trackNumber] ?: 0

    /** The track's `LanguageBCP47` (pt-BR, zh-Hant), which Matroska prefers over the legacy `Language`. */
    fun bcp47Language(trackNumber: Int): String? = languageByTrackNumber[trackNumber]

    override fun seek(position: Long, timeUs: Long) {
        resetChapterDrafts()
        super.seek(position, timeUs)
    }

    override fun isLevel1Element(id: Int): Boolean =
        id == ID_CHAPTERS || super.isLevel1Element(id)

    override fun getElementType(id: Int): Int = when (id) {
        in ROLE_BY_ELEMENT -> EbmlProcessor.ELEMENT_TYPE_UNSIGNED_INT
        ID_LANGUAGE_BCP47 -> EbmlProcessor.ELEMENT_TYPE_STRING
        ID_CHAPTERS, ID_EDITION_ENTRY, ID_CHAPTER_ATOM, ID_CHAPTER_DISPLAY -> EbmlProcessor.ELEMENT_TYPE_MASTER
        ID_EDITION_FLAG_HIDDEN, ID_EDITION_FLAG_DEFAULT, ID_EDITION_FLAG_ORDERED,
        ID_CHAPTER_TIME_START, ID_CHAPTER_TIME_END,
        ID_CHAPTER_FLAG_HIDDEN, ID_CHAPTER_FLAG_ENABLED -> EbmlProcessor.ELEMENT_TYPE_UNSIGNED_INT
        ID_CHAP_LANGUAGE, ID_CHAP_LANGUAGE_BCP47 -> EbmlProcessor.ELEMENT_TYPE_STRING
        ID_CHAP_STRING, ID_CHAPTER_SEGMENT_UID -> EbmlProcessor.ELEMENT_TYPE_BINARY
        else -> super.getElementType(id)
    }

    override fun startMasterElement(id: Int, contentPosition: Long, contentSize: Long) {
        when (id) {
            ID_CHAPTERS -> {
                resetChapterDrafts()
                inChapters = true
            }
            ID_EDITION_ENTRY -> if (inChapters) {
                currentEdition = EditionDraft()
                chapterStack.clear()
            }
            ID_CHAPTER_ATOM -> if (currentEdition != null) {
                chapterStack.addLast(ChapterDraft())
            }
            ID_CHAPTER_DISPLAY -> {
                chapterStack.lastOrNull()?.currentDisplay = ChapterDisplayDraft()
            }
            else -> super.startMasterElement(id, contentPosition, contentSize)
        }
    }

    override fun stringElement(id: Int, value: String) {
        when (id) {
            ID_LANGUAGE_BCP47 -> if (value.isNotBlank()) pendingLanguage[getCurrentTrack(id)] = value.trim()
            ID_CHAP_LANGUAGE -> {
                chapterStack.lastOrNull()?.currentDisplay?.language = value.trim().takeIf { it.isNotEmpty() }
            }
            ID_CHAP_LANGUAGE_BCP47 -> {
                chapterStack.lastOrNull()?.currentDisplay?.languageBcp47 = value.trim().takeIf { it.isNotEmpty() }
            }
            else -> super.stringElement(id, value)
        }
    }

    override fun binaryElement(id: Int, contentSize: Int, input: ExtractorInput) {
        when (id) {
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
                val bytes = ByteArray(contentSize)
                input.readFully(bytes, 0, contentSize)
                var end = contentSize
                while (end > 0 && bytes[end - 1] == 0.toByte()) {
                    end--
                }
                display.text = String(bytes, 0, end, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
            }
            else -> super.binaryElement(id, contentSize, input)
        }
    }

    override fun integerElement(id: Int, value: Long) {
        when (id) {
            ID_EDITION_FLAG_HIDDEN -> if (chapterStack.isEmpty()) currentEdition?.hidden = (value == 1L)
            ID_EDITION_FLAG_DEFAULT -> if (chapterStack.isEmpty()) currentEdition?.isDefault = (value == 1L)
            ID_EDITION_FLAG_ORDERED -> if (chapterStack.isEmpty()) currentEdition?.ordered = (value == 1L)
            ID_CHAPTER_TIME_START -> if (value >= 0L) chapterStack.lastOrNull()?.startNs = value
            ID_CHAPTER_TIME_END -> if (value >= 0L) chapterStack.lastOrNull()?.endNs = value
            ID_CHAPTER_FLAG_HIDDEN -> chapterStack.lastOrNull()?.hidden = (value == 1L)
            ID_CHAPTER_FLAG_ENABLED -> chapterStack.lastOrNull()?.enabled = (value != 0L)
            else -> {
                val role = ROLE_BY_ELEMENT[id]
                if (role == null) {
                    super.integerElement(id, value)
                    return
                }
                if (value == 1L) {
                    val track = getCurrentTrack(id)
                    pending[track] = (pending[track] ?: 0) or role
                }
            }
        }
    }

    override fun endMasterElement(id: Int) {
        when (id) {
            ID_CHAPTER_DISPLAY -> {
                chapterStack.lastOrNull()?.let { atom ->
                    atom.currentDisplay?.let { atom.displays.add(it) }
                    atom.currentDisplay = null
                }
            }
            ID_CHAPTER_ATOM -> {
                val draft = chapterStack.removeLastOrNull() ?: return
                val valid = !draft.hidden && draft.enabled && !draft.hasExternalSegment && draft.startNs != null
                if (!valid) return
                val startMs = draft.startNs!! / 1_000_000L
                val endMs = draft.endNs?.let { it / 1_000_000L }?.takeIf { it > startMs }
                val chapter = ContainerChapter(
                    title = selectChapterTitle(draft.displays),
                    startMs = startMs,
                    endMs = endMs,
                )
                // Nested atoms inherit their parent's bounds: clamp explicit ends and record the
                // parent's end as a boundary so an open-ended nested atom never escapes its parent.
                val boundedNested = draft.nestedChapters.mapNotNull { child ->
                    val childStart = maxOf(child.startMs, startMs)
                    if (endMs != null && childStart >= endMs) return@mapNotNull null
                    val rawChildEnd = child.endMs
                    val childEnd = if (endMs != null && rawChildEnd != null) minOf(rawChildEnd, endMs) else rawChildEnd
                    if (childEnd != null && childEnd <= childStart) return@mapNotNull null
                    child.copy(startMs = childStart, endMs = childEnd)
                }
                val boundedEndBoundaries = buildList {
                    for (boundary in draft.parentEndBoundaries) {
                        if (boundary > startMs && (endMs == null || boundary <= endMs)) add(boundary)
                    }
                    if (endMs != null && boundedNested.any { it.endMs == null }) add(endMs)
                }
                if (chapterStack.isEmpty()) {
                    currentEdition?.chapters?.add(chapter)
                    currentEdition?.chapters?.addAll(boundedNested)
                    currentEdition?.parentEndBoundaries?.addAll(boundedEndBoundaries)
                } else {
                    val parent = chapterStack.last()
                    parent.nestedChapters.add(chapter)
                    parent.nestedChapters.addAll(boundedNested)
                    parent.parentEndBoundaries.addAll(boundedEndBoundaries)
                }
            }
            ID_EDITION_ENTRY -> {
                currentEdition?.let { editions.add(it) }
                currentEdition = null
                chapterStack.clear()
            }
            ID_CHAPTERS -> {
                val eligible = editions.filter {
                    !it.hidden && !(it.ordered && it.referencesExternalSegment) && it.chapters.isNotEmpty()
                }
                val chosen = eligible.firstOrNull { it.isDefault } ?: eligible.firstOrNull()
                val result = if (chosen == null) {
                    emptyList()
                } else {
                    val existingStarts = chosen.chapters.mapTo(HashSet()) { it.startMs }
                    buildList(chosen.chapters.size + chosen.parentEndBoundaries.size) {
                        addAll(chosen.chapters)
                        for (boundaryMs in chosen.parentEndBoundaries) {
                            if (existingStarts.add(boundaryMs)) {
                                add(ContainerChapter(title = null, startMs = boundaryMs, endMs = null))
                            }
                        }
                    }
                }
                resetChapterDrafts()
                if (result.isNotEmpty()) {
                    extractedChapters = result
                    onChapters(result)
                }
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

    private companion object {
        const val ID_TRACK_ENTRY = 0xAE
        const val ID_LANGUAGE_BCP47 = 0x22B59D
        const val ID_CHAPTERS = 0x1043A770
        const val ID_EDITION_ENTRY = 0x45B9
        const val ID_EDITION_FLAG_HIDDEN = 0x45BD
        const val ID_EDITION_FLAG_DEFAULT = 0x45DB
        const val ID_EDITION_FLAG_ORDERED = 0x45DD
        const val ID_CHAPTER_ATOM = 0xB6
        const val ID_CHAPTER_TIME_START = 0x91
        const val ID_CHAPTER_TIME_END = 0x92
        const val ID_CHAPTER_FLAG_HIDDEN = 0x98
        const val ID_CHAPTER_FLAG_ENABLED = 0x4598
        const val ID_CHAPTER_SEGMENT_UID = 0x6E67
        const val ID_CHAPTER_DISPLAY = 0x80
        const val ID_CHAP_STRING = 0x85
        const val ID_CHAP_LANGUAGE = 0x437C
        const val ID_CHAP_LANGUAGE_BCP47 = 0x437D
        const val MAX_CHAP_STRING_BYTES = 4096
        val ROLE_BY_ELEMENT = mapOf(
            0x55AB to C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND,
            0x55AC to C.ROLE_FLAG_DESCRIBES_VIDEO,
            0x55AF to C.ROLE_FLAG_COMMENTARY,
        )
    }
}
