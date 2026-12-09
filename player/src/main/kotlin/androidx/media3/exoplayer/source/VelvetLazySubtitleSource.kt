package androidx.media3.exoplayer.source

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.SubtitleExtractor
import androidx.media3.extractor.text.SubtitleParser

/**
 * Builds a lazy external subtitle [MediaSource] matching [DefaultMediaSourceFactory] in Media3
 * 1.9.0: [ProgressiveMediaSource.Factory.enableLazyLoadingWithSingleTrack] announces the track at
 * prepare with zero upstream opens until the track is actually selected, and emits
 * [MimeTypes.APPLICATION_MEDIA3_CUES] so Velvet's `ShiftedTextRenderer` can offset its cues.
 *
 * Uses Media3's default [LoadErrorHandlingPolicy] unless [loadErrorHandlingPolicy] is explicitly
 * provided (never the video stream's fail-fast expired-URL policy).
 */
@OptIn(UnstableApi::class)
internal fun createLazyExternalSubtitleMediaSource(
    subtitleConfig: MediaItem.SubtitleConfiguration,
    subtitleDataSourceFactory: DataSource.Factory,
    subtitleParserFactory: SubtitleParser.Factory,
    loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null,
): MediaSource {
    val format = Format.Builder()
        .setSampleMimeType(subtitleConfig.mimeType)
        .setLanguage(subtitleConfig.language)
        .setSelectionFlags(subtitleConfig.selectionFlags)
        .setRoleFlags(subtitleConfig.roleFlags)
        .setLabel(subtitleConfig.label)
        .setId(subtitleConfig.id)
        .build()
    if (!subtitleParserFactory.supportsFormat(format)) {
        @Suppress("DEPRECATION")
        val singleFactory = SingleSampleMediaSource.Factory(subtitleDataSourceFactory)
        if (loadErrorHandlingPolicy != null) {
            singleFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        }
        return singleFactory.createMediaSource(subtitleConfig, C.TIME_UNSET)
    }
    val cueFormat = format.buildUpon()
        .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
        .setCodecs(format.sampleMimeType)
        .setCueReplacementBehavior(subtitleParserFactory.getCueReplacementBehavior(format))
        .build()
    val extractorsFactory = ExtractorsFactory {
        // Format is null because enableLazyLoadingWithSingleTrack already emits cueFormat on prepare.
        arrayOf(SubtitleExtractor(subtitleParserFactory.create(format), /* format= */ null))
    }
    val progressiveFactory = ProgressiveMediaSource.Factory(subtitleDataSourceFactory, extractorsFactory)
        .enableLazyLoadingWithSingleTrack(/* trackId= */ 0, cueFormat)
        .setLoadOnlySelectedTracks(true)
    if (loadErrorHandlingPolicy != null) {
        progressiveFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
    }
    return progressiveFactory.createMediaSource(MediaItem.fromUri(subtitleConfig.uri.toString()))
}
