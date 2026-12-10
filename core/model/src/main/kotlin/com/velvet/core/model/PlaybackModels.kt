package com.velvet.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class AudioPlaybackMode {
    PASSTHROUGH,
    PCM_DIRECT,
    PCM_FALLBACK_RETRY,
    UNKNOWN,
}

@Serializable
data class AudioPlaybackState(
    val mode: AudioPlaybackMode = AudioPlaybackMode.UNKNOWN,
    val mimeType: String? = null,
    val encoding: Int = 0,
    val channelCount: Int = 0,
    val decoderName: String? = null,
    val fallbackReason: String? = null,
) {
    val showPcmBadge: Boolean
        get() = mode == AudioPlaybackMode.PCM_DIRECT || mode == AudioPlaybackMode.PCM_FALLBACK_RETRY
}

@Serializable
data class PlaybackResumeRecord(
    val contentKey: String,
    val source: StreamSource,
    val positionMs: Long,
    /** Measured duration in ms, or null when the viewer saved a position before duration was known. */
    val durationMs: Long?,
    val updatedAtMs: Long,
    /**
     * Legacy, no longer written or read by the player: the stream URL always comes from the
     * requested source. The Room column stays; new rows store null.
     */
    val lastResolvedUrl: String? = null,
)

@Serializable
enum class FreezeKind {
    INTER_FRAME,
    INTERVAL_START_EDGE,
    INTERVAL_END_EDGE,
}

@Serializable
data class FreezeEvent(
    val startNs: Long,
    val endNs: Long,
    val durationMs: Double,
    val kind: FreezeKind,
)

@Serializable
data class HttpTransferSummary(
    val totalOpens: Int = 0,
    val excludedOpens: Int = 0,
    val steadyStateOpens: Int = 0,
    val backwardJumps: Int = 0,
    val maxBackwardJumpBytes: Long = 0L,
    val totalBytesTransferred: Long = 0L,
    /** Report-only network opens per exclusion window after a one-shot PCM retry rebuild. */
    val pcmRetryExclusionOpens: List<Int> = emptyList(),
)

@Serializable
data class PlaybackTelemetryReport(
    val fixtureId: String,
    val windowSec: Int,
    val eligibleDurationMs: Long,
    val videoDecoderName: String? = null,
    val videoMimeType: String? = null,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val videoColorInfo: String? = null,
    val subtitlesEnabled: Boolean = false,
    val subtitleCuesObserved: Int = 0,
    val audioState: AudioPlaybackState = AudioPlaybackState(),
    val onFrameRenderedCallbacks: Long = 0L,
    val decoderCountersTotalRendered: Long = 0L,
    val decoderCountersTotalDropped: Long = 0L,
    val eligibleRenderedFrames: Long = 0L,
    val eligibleDroppedFrames: Long = 0L,
    val eligibleDropRatePct: Double = 0.0,
    val freezeCount: Int = 0,
    val maxFreezeMs: Double = 0.0,
    val freezes: List<FreezeEvent> = emptyList(),
    val httpSummary: HttpTransferSummary = HttpTransferSummary(),
    val rebufferCount: Int = 0,
    val ttffMs: Long? = null,
    val seekLatenciesMs: List<Long> = emptyList(),
    val pcmRetryCount: Int = 0,
    val expiredUrlRecoveries: Int = 0,
    val selfCheckInjectedGapMs: Int = 0,
    val selfCheckDetected: Boolean = false,
    val playerErrors: List<String> = emptyList(),
)
