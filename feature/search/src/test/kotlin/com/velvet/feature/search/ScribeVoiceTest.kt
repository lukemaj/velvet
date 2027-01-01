package com.velvet.feature.search

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.velvet.feature.api.Episode
import com.velvet.feature.api.HomeRepository
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.PlaybackItem
import com.velvet.feature.api.SearchRepository
import com.velvet.feature.api.SearchResults
import com.velvet.feature.api.Section
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.Title
import com.velvet.feature.api.TitleRepository
import com.velvet.feature.api.TitleWatch
import com.velvet.feature.api.VelvetData
import com.velvet.feature.api.WatchStateRepository
import com.velvet.feature.api.WriteOutcome
import com.velvet.ui.RemoteKey
import com.velvet.ui.Tab
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

class ScribeVoiceTest {

    // --- Route selection (empty key -> Google path, non-empty -> Scribe) ---

    @Test
    fun emptyKeyUsesGoogleVoicePath() {
        assertEquals(VoiceRoute.InApp, selectVoiceRoute("", inAppAvailable = true, systemScreenAvailable = true))
        assertEquals(VoiceRoute.InApp, selectVoiceRoute("   ", inAppAvailable = true, systemScreenAvailable = false))
        assertEquals(VoiceRoute.SystemScreen, selectVoiceRoute("", inAppAvailable = false, systemScreenAvailable = true))
        assertEquals(VoiceRoute.None, selectVoiceRoute("", inAppAvailable = false, systemScreenAvailable = false))
    }

    @Test
    fun nonEmptyKeyUsesScribeEvenWithoutGoogleRecognizer() {
        assertEquals(VoiceRoute.Scribe, selectVoiceRoute("test-key", inAppAvailable = true, systemScreenAvailable = true))
        assertEquals(VoiceRoute.Scribe, selectVoiceRoute("test-key", inAppAvailable = false, systemScreenAvailable = false))
    }

    // --- Language selection ---

    @Test
    fun bilingualViewerGetsFirstNonEnglishPrimaryAndEnglishSecondary() {
        assertEquals(ScribeLanguages("pl", "en"), scribeLanguages(Locale.US, listOf("en", "pl")))
        assertEquals(ScribeLanguages("pl", "en"), scribeLanguages(Locale.US, listOf("pl-PL", "de")))
        assertEquals(ScribeLanguages("pt", "en"), scribeLanguages(Locale.US, listOf("en-GB", "pt-BR")))
    }

    @Test
    fun englishOnlyViewerGetsOnlyEnglishLanguageCode() {
        assertEquals(ScribeLanguages("en", null), scribeLanguages(Locale.US, listOf("en")))
        assertEquals(ScribeLanguages("en", null), scribeLanguages(Locale.forLanguageTag("pl-PL"), listOf("en-GB")))
        assertEquals(ScribeLanguages("en", null), scribeLanguages(Locale.US, emptyList()))
    }

    // --- Transcript cleanup ---

    @Test
    fun transcriptCleanupStripsSurroundingQuotesAndTrailingPunctuation() {
        assertEquals("Harry Potter i Kamień Filozoficzny", cleanTranscript("„Harry Potter i Kamień Filozoficzny”."))
        assertEquals("The Lord of the Rings", cleanTranscript("The Lord of the Rings."))
        assertEquals("The Lord of the Rings", cleanTranscript("\"The Lord of the Rings.\""))
        assertEquals("Inception", cleanTranscript("“Inception”..."))
        assertEquals("Amélie", cleanTranscript("«Amélie»!"))
        assertEquals("Ocean's Eleven", cleanTranscript("Ocean's Eleven."))
        assertEquals("'71", cleanTranscript("'71."))
        assertEquals("", cleanTranscript("„”"))
        assertEquals("", cleanTranscript("..."))
        assertEquals("", cleanTranscript("   "))
    }

    // --- End-of-speech detection on synthetic PCM ---

    private fun silenceChunk(durationMs: Int, sampleRateHz: Int = 16_000): ShortArray =
        ShortArray((sampleRateHz * durationMs) / 1000)

    private fun toneChunk(durationMs: Int, amplitude: Short = 4_000, sampleRateHz: Int = 16_000): ShortArray {
        val n = (sampleRateHz * durationMs) / 1000
        return ShortArray(n) { i -> (amplitude * sin(2.0 * PI * 440.0 * i / sampleRateHz)).toInt().toShort() }
    }

    @Test
    fun endOfSpeechCompletesAfterSpeechFollowedByTrailingSilence() {
        val detector = EndOfSpeechDetector(
            sampleRateHz = 16_000,
            speechThresholdRms = 500.0,
            minSpeechMs = 150L,
            trailingSilenceMs = 1_000L,
            noSpeechTimeoutMs = 5_000L,
            maxDurationMs = 12_000L,
        )
        // 400 ms initial silence, then 600 ms speech, then 1000 ms silence.
        repeat(4) { assertEquals(EndOfSpeechDecision.Continue, detector.feed(silenceChunk(100))) }
        repeat(6) { assertEquals(EndOfSpeechDecision.Continue, detector.feed(toneChunk(100))) }
        repeat(9) { assertEquals(EndOfSpeechDecision.Continue, detector.feed(silenceChunk(100))) }
        assertEquals(EndOfSpeechDecision.Complete, detector.feed(silenceChunk(100)))
    }

    @Test
    fun briefButtonClickDoesNotArmTrailingSilenceBeforeRealSpeech() {
        val detector = EndOfSpeechDetector(
            sampleRateHz = 16_000,
            speechThresholdRms = 500.0,
            minSpeechMs = 150L,
            trailingSilenceMs = 1_000L,
            noSpeechTimeoutMs = 5_000L,
            maxDurationMs = 12_000L,
        )
        // 40 ms click followed by 1.5 s silence should still be waiting for speech, not Complete.
        assertEquals(EndOfSpeechDecision.Continue, detector.feed(toneChunk(40)))
        repeat(15) { assertEquals(EndOfSpeechDecision.Continue, detector.feed(silenceChunk(100))) }
    }

    @Test
    fun pureSilenceHitsNoSpeechTimeout() {
        val detector = EndOfSpeechDetector(
            sampleRateHz = 16_000,
            speechThresholdRms = 500.0,
            minSpeechMs = 150L,
            trailingSilenceMs = 1_000L,
            noSpeechTimeoutMs = 500L,
            maxDurationMs = 12_000L,
        )
        repeat(4) { assertEquals(EndOfSpeechDecision.Continue, detector.feed(silenceChunk(100))) }
        assertEquals(EndOfSpeechDecision.NoSpeech, detector.feed(silenceChunk(100)))
    }

    @Test
    fun continuousSpeechStopsAtHardCap() {
        val detector = EndOfSpeechDetector(
            sampleRateHz = 16_000,
            speechThresholdRms = 500.0,
            minSpeechMs = 150L,
            trailingSilenceMs = 1_000L,
            noSpeechTimeoutMs = 5_000L,
            maxDurationMs = 1_000L,
        )
        repeat(9) { assertEquals(EndOfSpeechDecision.Continue, detector.feed(toneChunk(100))) }
        assertEquals(EndOfSpeechDecision.Complete, detector.feed(toneChunk(100)))
    }

    // --- Scribe v3 HTTP request & response (MockWebServer) ---

    @Test
    fun scribeRequestSendsExactMultipartFieldsForBilingualViewer() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"„Harry Potter i Kamień Filozoficzny”.","language_code":"pol"}"""))
        server.start()
        try {
            val pcm = byteArrayOf(1, 2, 3, 4, 5, 6)
            val client = ScribeClient(apiKey = "fake-scribe-key", endpoint = server.url("/v1/speech-to-text").toString())
            val result = client.transcribe(pcm, ScribeLanguages(primary = "pl", secondary = "en"))

            assertEquals(ScribeResult.Transcript("„Harry Potter i Kamień Filozoficzny”."), result)

            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/v1/speech-to-text", recorded.path)
            assertEquals("fake-scribe-key", recorded.getHeader("xi-api-key"))
            val parts = parseMultipart(recorded.getHeader("Content-Type")!!, recorded.body.readByteArray())
            assertEquals("scribe_v3", parts["model_id"]?.decodeToString())
            assertEquals("pcm_s16le_16", parts["file_format"]?.decodeToString())
            assertEquals("none", parts["timestamps_granularity"]?.decodeToString())
            assertEquals("false", parts["diarize"]?.decodeToString())
            assertEquals("false", parts["tag_audio_events"]?.decodeToString())
            assertEquals("pl", parts["language_code"]?.decodeToString())
            assertEquals("en", parts["secondary_language_codes"]?.decodeToString())
            assertNull(parts["keyterms"])
            assertArrayEquals(pcm, parts["file"])
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun scribeRequestOmitsSecondaryLanguageForEnglishOnlyViewer() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"The Lord of the Rings.","language_code":"eng"}"""))
        server.start()
        try {
            val client = ScribeClient(apiKey = "fake-scribe-key", endpoint = server.url("/v1/speech-to-text").toString())
            val result = client.transcribe(byteArrayOf(0, 1), ScribeLanguages(primary = "en", secondary = null))

            assertEquals(ScribeResult.Transcript("The Lord of the Rings."), result)

            val recorded = server.takeRequest()
            val parts = parseMultipart(recorded.getHeader("Content-Type")!!, recorded.body.readByteArray())
            assertEquals("en", parts["language_code"]?.decodeToString())
            assertFalse(parts.containsKey("secondary_language_codes"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun scribeHttpFailureReportsBrokenWithoutRetrying() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"detail":"server error"}"""))
        server.start()
        try {
            val client = ScribeClient(apiKey = "fake-scribe-key", endpoint = server.url("/v1/speech-to-text").toString())
            val events = RecordingVoiceEvents()
            runScribeVoice(
                capture = { onReady -> onReady(); AudioCaptureResult.Audio(byteArrayOf(1, 2)) },
                transcribe = { pcm -> client.transcribe(pcm, ScribeLanguages("pl", "en")) },
                events = events,
            )
            assertTrue(events.readyCalled)
            assertTrue(events.brokenCalled)
            assertFalse(events.nothingCalled)
            assertTrue(events.results.isEmpty())
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun scribeDisconnectDuringResponseBodyReportsBroken() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"text":"The Lord of the Rings.","language_code":"eng"}""")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        server.start()
        try {
            val client = ScribeClient(apiKey = "fake-scribe-key", endpoint = server.url("/v1/speech-to-text").toString())
            val events = RecordingVoiceEvents()
            withTimeout(3_000L) {
                runScribeVoice(
                    capture = { onReady -> onReady(); AudioCaptureResult.Audio(byteArrayOf(1, 2)) },
                    transcribe = { pcm -> client.transcribe(pcm, ScribeLanguages("en", null)) },
                    events = events,
                )
            }
            assertTrue(events.readyCalled)
            assertTrue(events.brokenCalled)
            assertFalse(events.nothingCalled)
            assertTrue(events.results.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun scribeEmptyTextReportsNothing() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"   ","language_code":"eng"}"""))
        server.start()
        try {
            val client = ScribeClient(apiKey = "fake-scribe-key", endpoint = server.url("/v1/speech-to-text").toString())
            val events = RecordingVoiceEvents()
            runScribeVoice(
                capture = { onReady -> onReady(); AudioCaptureResult.Audio(byteArrayOf(1, 2)) },
                transcribe = { pcm -> client.transcribe(pcm, ScribeLanguages("en", null)) },
                events = events,
            )
            assertTrue(events.readyCalled)
            assertTrue(events.nothingCalled)
            assertFalse(events.brokenCalled)
            assertTrue(events.results.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun scribeSuccessDeliversCleanedTranscriptToResults() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"„Harry Potter i Kamień Filozoficzny”.","language_code":"pol"}"""))
        server.start()
        try {
            val client = ScribeClient(apiKey = "fake-scribe-key", endpoint = server.url("/v1/speech-to-text").toString())
            val events = RecordingVoiceEvents()
            runScribeVoice(
                capture = { onReady -> onReady(); AudioCaptureResult.Audio(byteArrayOf(1, 2)) },
                transcribe = { pcm -> client.transcribe(pcm, ScribeLanguages("pl", "en")) },
                events = events,
            )
            assertTrue(events.readyCalled)
            assertEquals(listOf(listOf("Harry Potter i Kamień Filozoficzny")), events.results)
            assertFalse(events.nothingCalled)
            assertFalse(events.brokenCalled)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun noSpeechDuringCaptureReportsNothingWithoutCallingServer() = runTest {
        var transcribeCalls = 0
        val events = RecordingVoiceEvents()
        runScribeVoice(
            capture = { onReady -> onReady(); AudioCaptureResult.NoSpeech },
            transcribe = { transcribeCalls++; ScribeResult.Failed },
            events = events,
        )
        assertTrue(events.readyCalled)
        assertTrue(events.nothingCalled)
        assertFalse(events.brokenCalled)
        assertEquals(0, transcribeCalls)
    }

    // --- Lifecycle ON_STOP handling (Scribe running vs permission pending vs keyless route) ---

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onStopCancelsRunningScribeJobAndIgnoresLateTranscript() = runTest {
        val state = newSearchState(backgroundScope)
        runCurrent()
        val captureGate = CompletableDeferred<Unit>()
        var captureCancelled = false
        val recognizer = ScribeRecognizer(
            scope = backgroundScope,
            capture = { onReady ->
                onReady()
                try {
                    captureGate.await()
                    AudioCaptureResult.Audio(byteArrayOf(1, 2))
                } catch (e: CancellationException) {
                    captureCancelled = true
                    throw e
                }
            },
            transcribe = { _, _ -> ScribeResult.Transcript("Dune.") },
        )
        var capturedEvents: VoiceEvents? = null
        state.startVoice = { _, events ->
            capturedEvents = events
            recognizer.listen(events, ScribeLanguages("pl", "en"))
        }
        state.cancelVoice = { recognizer.cancel() }
        state.micAvailability(true)

        state.focus.focus(QUERY, MIC_INDEX)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(VoicePhase.Listening, state.voice)
        assertTrue(recognizer.isActive)

        val observer = scribeStopObserver(VoiceRoute.Scribe, { recognizer.isActive }, state)
        observer.onStateChanged(fakeLifecycleOwner(), Lifecycle.Event.ON_STOP)
        runCurrent()

        assertTrue("running Scribe capture should be cancelled on ON_STOP", captureCancelled)
        assertFalse(recognizer.isActive)
        assertEquals(VoicePhase.Idle, state.voice)

        capturedEvents!!.results(listOf("Dune"))
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("", state.query)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onStopDoesNotCancelScribeWhileWaitingForPermission() = runTest {
        val state = newSearchState(backgroundScope)
        runCurrent()
        val recognizer = ScribeRecognizer(
            scope = backgroundScope,
            capture = { onReady -> onReady(); AudioCaptureResult.Audio(byteArrayOf(1, 2)) },
            transcribe = { _, _ -> ScribeResult.Transcript("Dune.") },
        )
        var pendingEvents: VoiceEvents? = null
        state.startVoice = { _, events ->
            // Simulates launching the system permission dialog: recognizer.listen has not started yet.
            pendingEvents = events
        }
        state.cancelVoice = { recognizer.cancel(); pendingEvents = null }
        state.micAvailability(true)

        state.focus.focus(QUERY, MIC_INDEX)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(VoicePhase.Starting, state.voice)
        assertFalse(recognizer.isActive)

        val observer = scribeStopObserver(VoiceRoute.Scribe, { recognizer.isActive }, state)
        observer.onStateChanged(fakeLifecycleOwner(), Lifecycle.Event.ON_STOP)
        runCurrent()

        assertTrue("permission-pending Scribe session must survive ON_STOP", state.listening)
        assertEquals(VoicePhase.Starting, state.voice)

        // Permission granted after returning from dialog: Scribe now starts and delivers transcript.
        recognizer.listen(pendingEvents!!, ScribeLanguages("pl", "en"))
        runCurrent()
        assertEquals("Dune", state.query)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onStopLeavesKeylessVoiceRouteUntouched() = runTest {
        val state = newSearchState(backgroundScope)
        runCurrent()
        var pendingEvents: VoiceEvents? = null
        var cancelled = false
        state.startVoice = { _, events -> pendingEvents = events }
        state.cancelVoice = { cancelled = true; pendingEvents = null }
        state.micAvailability(true)

        state.focus.focus(QUERY, MIC_INDEX)
        state.onRemoteKey(RemoteKey.Enter)
        runCurrent()
        assertEquals(VoicePhase.Starting, state.voice)

        val observer = scribeStopObserver(VoiceRoute.SystemScreen, { false }, state)
        observer.onStateChanged(fakeLifecycleOwner(), Lifecycle.Event.ON_STOP)
        runCurrent()

        assertFalse("keyless SystemScreen route must not be cancelled on ON_STOP", cancelled)
        assertTrue(state.listening)

        pendingEvents!!.results(listOf("The Witcher"))
        runCurrent()
        assertEquals("The Witcher", state.query)
    }

    private fun fakeLifecycleOwner(): LifecycleOwner = object : LifecycleOwner {
        override val lifecycle: Lifecycle get() = error("unused in direct onStateChanged test")
    }

    private fun newSearchState(scope: CoroutineScope): SearchState = SearchState(
        data = VelvetData(
            home = object : HomeRepository {
                override val featured: Flow<List<Title>> = flowOf(emptyList())
                override fun rows(section: Section): Flow<List<HomeRow>> = flowOf(emptyList())
            },
            watchState = object : WatchStateRepository {
                override val watchlist: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override val watched: StateFlow<Set<String>> = MutableStateFlow(emptySet())
                override suspend fun setOnWatchlist(titleId: String, on: Boolean) = WriteOutcome.Saved
                override suspend fun setWatched(titleId: String, watched: Boolean) = WriteOutcome.Saved
            },
            titles = object : TitleRepository {
                override suspend fun details(titleId: String) = null
                override suspend fun episodes(titleId: String, season: Int) = emptyList<Episode>()
                override suspend fun sources(titleId: String, season: Int?, episode: Int?) = emptyList<SourceOption>()
                override suspend fun playback(titleId: String, season: Int?, episode: Int?): PlaybackItem? = null
                override fun watch(titleId: String): Flow<TitleWatch> = flowOf(TitleWatch())
            },
            search = object : SearchRepository {
                override suspend fun trending() = SearchResults("", emptyList(), emptyList())
                override fun search(query: String): Flow<SearchResults> = flowOf(SearchResults(query, emptyList(), emptyList()))
            },
        ),
        nav = object : SearchNavigator {
            override fun openDetails(titleId: String) = Unit
            override fun openTab(tab: Tab) = Unit
        },
        scope = scope,
    )

    private class RecordingVoiceEvents : VoiceEvents {
        var readyCalled = false
        var nothingCalled = false
        var brokenCalled = false
        val results = mutableListOf<List<String>>()
        override fun ready() { readyCalled = true }
        override fun partial(text: String) = Unit
        override fun results(hypotheses: List<String>) { results += hypotheses }
        override fun nothing() { nothingCalled = true }
        override fun broken() { brokenCalled = true }
    }

    private fun parseMultipart(contentType: String, body: ByteArray): Map<String, ByteArray> {
        val boundary = contentType.substringAfter("boundary=").trim().trim('"')
        val delimiter = "--$boundary".toByteArray(Charsets.ISO_8859_1)
        val raw = body.toString(Charsets.ISO_8859_1)
        val delimStr = delimiter.toString(Charsets.ISO_8859_1)
        val result = linkedMapOf<String, ByteArray>()
        val segments = raw.split(delimStr)
        for (segment in segments) {
            if (segment.isEmpty() || segment.startsWith("--")) continue
            val trimmed = segment.removePrefix("\r\n").removeSuffix("\r\n")
            val sep = trimmed.indexOf("\r\n\r\n")
            if (sep < 0) continue
            val headers = trimmed.substring(0, sep)
            val name = Regex("""name="([^"]+)"""").find(headers)?.groupValues?.get(1) ?: continue
            val content = trimmed.substring(sep + 4).toByteArray(Charsets.ISO_8859_1)
            result[name] = content
        }
        return result
    }
}
