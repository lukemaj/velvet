package com.velvet.feature.search

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.sqrt

internal data class ScribeLanguages(val primary: String, val secondary: String?)

internal enum class EndOfSpeechDecision { Continue, Complete, NoSpeech }

internal sealed interface ScribeResult {
    data class Transcript(val text: String) : ScribeResult
    data object Failed : ScribeResult
}

internal sealed interface AudioCaptureResult {
    data class Audio(val pcm: ByteArray) : AudioCaptureResult
    data object NoSpeech : AudioCaptureResult
    data object Failed : AudioCaptureResult
}

internal fun selectVoiceRoute(
    scribeApiKey: String,
    inAppAvailable: Boolean,
    systemScreenAvailable: Boolean,
): VoiceRoute = when {
    scribeApiKey.isNotBlank() -> VoiceRoute.Scribe
    inAppAvailable -> VoiceRoute.InApp
    systemScreenAvailable -> VoiceRoute.SystemScreen
    else -> VoiceRoute.None
}

/**
 * Picks ElevenLabs Scribe v3 language parameters: the viewer's first non-English spoken language as
 * `language_code` with English as `secondary_language_codes`, or `language_code=en` alone when the
 * viewer speaks only English.
 */
internal fun scribeLanguages(device: Locale, spoken: List<String>): ScribeLanguages {
    val normalized = spoken
        .map { Locale.forLanguageTag(it.trim()).language.lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() && it != "und" }
    val candidates = normalized.ifEmpty {
        listOf(device.language.lowercase(Locale.ROOT)).filter { it.isNotEmpty() && it != "und" }
    }
    val nonEnglish = candidates.firstOrNull { it != "en" }
    return if (nonEnglish != null) ScribeLanguages(primary = nonEnglish, secondary = "en")
    else ScribeLanguages(primary = "en", secondary = null)
}

private val TRAILING_PUNCTUATION = setOf('.', ',', '!', '?', ';', ':', '…')
private val QUOTE_PAIRS = mapOf(
    '"' to setOf('"'),
    '\'' to setOf('\''),
    '„' to setOf('”', '“'),
    '“' to setOf('”'),
    '‚' to setOf('’', '‘'),
    '‘' to setOf('’'),
    '«' to setOf('»'),
    '‹' to setOf('›'),
)

/** Strips surrounding quotation marks and trailing sentence punctuation from a Scribe transcript. */
internal fun cleanTranscript(raw: String): String {
    var s = raw.trim()
    while (s.isNotEmpty()) {
        val before = s
        s = s.trimEnd { it in TRAILING_PUNCTUATION }.trim()
        if (s.length >= 2) {
            val closing = QUOTE_PAIRS[s.first()]
            if (closing != null && s.last() in closing) {
                s = s.substring(1, s.length - 1).trim()
            }
        }
        if (s == before) break
    }
    return s
}

/**
 * Energy-based end-of-speech detector over 16 kHz mono PCM16 samples. Requires [minSpeechMs] of
 * continuous above-threshold energy before arming trailing-silence detection so a remote button
 * click does not cut off recording before the viewer speaks.
 */
internal class EndOfSpeechDetector(
    val sampleRateHz: Int = SAMPLE_RATE_HZ,
    val speechThresholdRms: Double = 500.0,
    val minSpeechMs: Long = 150L,
    val trailingSilenceMs: Long = 1_100L,
    val noSpeechTimeoutMs: Long = 5_000L,
    val maxDurationMs: Long = 12_000L,
) {
    private var totalSamples = 0L
    private var speechRunSamples = 0L
    private var silenceSamples = 0L
    private var heardSpeech = false

    fun feed(samples: ShortArray, count: Int = samples.size): EndOfSpeechDecision {
        if (count <= 0) return EndOfSpeechDecision.Continue
        totalSamples += count
        var sumSq = 0.0
        for (i in 0 until count) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        val rms = sqrt(sumSq / count)
        val isSpeech = rms >= speechThresholdRms
        if (!heardSpeech) {
            if (isSpeech) {
                speechRunSamples += count
                if (samplesToMs(speechRunSamples) >= minSpeechMs) {
                    heardSpeech = true
                    silenceSamples = 0L
                }
            } else {
                speechRunSamples = 0L
            }
            val totalMs = samplesToMs(totalSamples)
            if (!heardSpeech && (totalMs >= noSpeechTimeoutMs || totalMs >= maxDurationMs)) {
                return EndOfSpeechDecision.NoSpeech
            }
        } else {
            if (isSpeech) {
                silenceSamples = 0L
            } else {
                silenceSamples += count
                if (samplesToMs(silenceSamples) >= trailingSilenceMs) {
                    return EndOfSpeechDecision.Complete
                }
            }
        }
        if (samplesToMs(totalSamples) >= maxDurationMs) {
            return if (heardSpeech) EndOfSpeechDecision.Complete else EndOfSpeechDecision.NoSpeech
        }
        return EndOfSpeechDecision.Continue
    }

    private fun samplesToMs(samples: Long): Long = (samples * 1_000L) / sampleRateHz

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
    }
}

internal class ScribeClient(
    private val apiKey: String,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val endpoint: String = DEFAULT_ENDPOINT,
) {
    suspend fun transcribe(pcm: ByteArray, languages: ScribeLanguages): ScribeResult {
        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model_id", "scribe_v3")
            .addFormDataPart("file_format", "pcm_s16le_16")
            .addFormDataPart("timestamps_granularity", "none")
            .addFormDataPart("diarize", "false")
            .addFormDataPart("tag_audio_events", "false")
            .addFormDataPart("language_code", languages.primary)
        if (!languages.secondary.isNullOrEmpty()) {
            bodyBuilder.addFormDataPart("secondary_language_codes", languages.secondary)
        }
        bodyBuilder.addFormDataPart("file", "audio.pcm", pcm.toRequestBody(OCTET_STREAM))

        val request = Request.Builder()
            .url(endpoint)
            .header("xi-api-key", apiKey)
            .post(bodyBuilder.build())
            .build()

        val call = httpClient.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(ScribeResult.Failed)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { res ->
                            if (!res.isSuccessful) return@use ScribeResult.Failed
                            val raw = res.body?.string() ?: return@use ScribeResult.Failed
                            parseTranscript(raw)
                        }
                    }.getOrElse { ScribeResult.Failed }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }
    }

    private fun parseTranscript(json: String): ScribeResult = runCatching {
        val text = Json.parseToJsonElement(json).jsonObject["text"]?.jsonPrimitive?.contentOrNull
            ?: return ScribeResult.Failed
        ScribeResult.Transcript(text)
    }.getOrElse { ScribeResult.Failed }

    companion object {
        const val DEFAULT_ENDPOINT = "https://api.elevenlabs.io/v1/speech-to-text"
        private val OCTET_STREAM = "application/octet-stream".toMediaType()

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }
}

internal suspend fun runScribeVoice(
    capture: suspend (onReady: suspend () -> Unit) -> AudioCaptureResult,
    transcribe: suspend (ByteArray) -> ScribeResult,
    events: VoiceEvents,
) {
    when (val captured = capture { events.ready() }) {
        AudioCaptureResult.NoSpeech -> events.nothing()
        AudioCaptureResult.Failed -> events.broken()
        is AudioCaptureResult.Audio -> when (val result = transcribe(captured.pcm)) {
            ScribeResult.Failed -> events.broken()
            is ScribeResult.Transcript -> {
                val cleaned = cleanTranscript(result.text)
                if (cleaned.isEmpty()) events.nothing() else events.results(listOf(cleaned))
            }
        }
    }
}

internal class ScribeRecognizer internal constructor(
    private val scope: CoroutineScope,
    private val capture: suspend (onReady: suspend () -> Unit) -> AudioCaptureResult,
    private val transcribe: suspend (ByteArray, ScribeLanguages) -> ScribeResult,
) {
    constructor(apiKey: String) : this(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        capture = { onReady -> capturePcm16 { withContext(Dispatchers.Main.immediate) { onReady() } } },
        transcribe = ScribeClient(apiKey)::transcribe,
    )

    private var activeJob: Job? = null
    val isActive: Boolean get() = activeJob?.isActive == true

    fun listen(events: VoiceEvents, languages: ScribeLanguages) {
        cancel()
        activeJob = scope.launch {
            runScribeVoice(
                capture = capture,
                transcribe = { pcm -> transcribe(pcm, languages) },
                events = events,
            )
        }
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
    }

    fun destroy() {
        cancel()
        scope.cancel()
    }

    private companion object {
        const val CHUNK_MS = 20

        @SuppressLint("MissingPermission")
        private suspend fun capturePcm16(onReady: suspend () -> Unit): AudioCaptureResult = withContext(Dispatchers.IO) {
            val sampleRate = EndOfSpeechDetector.SAMPLE_RATE_HZ
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
            if (minBuf <= 0) return@withContext AudioCaptureResult.Failed

            val chunkSamples = (sampleRate * CHUNK_MS) / 1_000
            val bufferBytes = maxOf(minBuf, chunkSamples * 2 * 4)
            val record = runCatching {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sampleRate, channelConfig, encoding, bufferBytes)
            }.getOrNull() ?: return@withContext AudioCaptureResult.Failed

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { record.release() }
                return@withContext AudioCaptureResult.Failed
            }

            val detector = EndOfSpeechDetector(sampleRateHz = sampleRate)
            val samples = ShortArray(chunkSamples)
            val out = ByteArrayOutputStream(sampleRate * 2 * 4)
            try {
                record.startRecording()
                onReady()
                while (currentCoroutineContext().isActive) {
                    val read = record.read(samples, 0, samples.size)
                    if (read < 0) return@withContext AudioCaptureResult.Failed
                    if (read == 0) continue
                    for (i in 0 until read) {
                        val s = samples[i].toInt()
                        out.write(s and 0xFF)
                        out.write((s ushr 8) and 0xFF)
                    }
                    when (detector.feed(samples, read)) {
                        EndOfSpeechDecision.Continue -> Unit
                        EndOfSpeechDecision.Complete -> return@withContext AudioCaptureResult.Audio(out.toByteArray())
                        EndOfSpeechDecision.NoSpeech -> return@withContext AudioCaptureResult.NoSpeech
                    }
                }
                throw CancellationException()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                AudioCaptureResult.Failed
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }
    }
}
