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

/** Builds a lazy external subtitle [MediaSource] that announces the track with zero opens until selected. */
@OptIn(UnstableApi::class)
internal fun createLazyExternalSubtitleMediaSource(
    subtitleConfig: MediaItem.SubtitleConfiguration,
    subtitleDataSourceFactory: DataSource.Factory,
    subtitleParserFactory: SubtitleParser.Factory,
    loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null,
): MediaSource {
    val format = Format.Builder()
        .setSampleMimeType(subtitleConfig.mimeType).setLanguage(subtitleConfig.language)
        .setSelectionFlags(subtitleConfig.selectionFlags).setRoleFlags(subtitleConfig.roleFlags)
        .setLabel(subtitleConfig.label).setId(subtitleConfig.id)
        .build()
    if (!subtitleParserFactory.supportsFormat(format)) {
        @Suppress("DEPRECATION")
        return SingleSampleMediaSource.Factory(subtitleDataSourceFactory)
            .apply { loadErrorHandlingPolicy?.let(::setLoadErrorHandlingPolicy) }
            .createMediaSource(subtitleConfig, C.TIME_UNSET)
    }
    val cueFormat = format.buildUpon()
        .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).setCodecs(format.sampleMimeType)
        .setCueReplacementBehavior(subtitleParserFactory.getCueReplacementBehavior(format))
        .build()
    val extractorsFactory = ExtractorsFactory { arrayOf(SubtitleExtractor(subtitleParserFactory.create(format), null)) }
    return ProgressiveMediaSource.Factory(subtitleDataSourceFactory, extractorsFactory)
        .enableLazyLoadingWithSingleTrack(0, cueFormat)
        .setLoadOnlySelectedTracks(true)
        .apply { loadErrorHandlingPolicy?.let(::setLoadErrorHandlingPolicy) }
        .createMediaSource(MediaItem.fromUri(subtitleConfig.uri.toString()))
}
