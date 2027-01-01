package com.velvet.feature.search

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale

enum class VoiceRoute { Scribe, InApp, SystemScreen, None }

fun voiceRoute(context: Context, scribeApiKey: String = ""): VoiceRoute = selectVoiceRoute(
    scribeApiKey = scribeApiKey,
    inAppAvailable = SpeechRecognizer.isRecognitionAvailable(context),
    systemScreenAvailable = recognizeIntent(emptyList()).resolveActivity(context.packageManager) != null,
)

internal const val VOICE_HYPOTHESES = 5

/**
 * The languages voice search listens for: the TV's own first, then each language the viewer speaks.
 * One entry means there is nothing to tell apart.
 */
internal fun voiceLanguages(device: Locale, spoken: List<String>): List<String> {
    val tags = listOf(device.toLanguageTag()) + spoken.map { Locale.forLanguageTag(it.trim()).toLanguageTag() }
    return tags.filter { it.isNotEmpty() && it != "und" }.distinctBy { Locale.forLanguageTag(it).language }
}

/** Asks for partial results and five hypotheses; on Android 13+ biases recognition towards the given titles. */
private fun recognizeIntent(bias: List<String>) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, VOICE_HYPOTHESES)
    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
    .apply { if (Build.VERSION.SDK_INT >= 33 && bias.isNotEmpty()) putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(bias)) }

internal fun scribeStopObserver(
    route: VoiceRoute,
    isScribeRunning: () -> Boolean,
    state: SearchState,
): LifecycleEventObserver = LifecycleEventObserver { _, event ->
    if (event == Lifecycle.Event.ON_STOP && route == VoiceRoute.Scribe && isScribeRunning()) {
        state.onStop()
    }
}

@Composable
fun VoiceBinding(state: SearchState, scribeApiKey: String = "") {
    val context = LocalContext.current
    val route = remember(scribeApiKey) { voiceRoute(context, scribeApiKey) }
    val canUseScreen = remember { recognizeIntent(emptyList()).resolveActivity(context.packageManager) != null }
    val pending = remember { PendingVoice() }
    val screen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val events = pending.take() ?: return@rememberLauncherForActivityResult
        val heard = if (result.resultCode == Activity.RESULT_OK) result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS).orEmpty() else emptyList()
        if (heard.isEmpty()) events.nothing() else events.results(heard)
    }
    val scribe = remember(route, scribeApiKey) { if (route == VoiceRoute.Scribe) ScribeRecognizer(scribeApiKey) else null }
    val recognizer = remember(route) { if (route == VoiceRoute.InApp) InAppRecognizer(context) else null }
    // Only for a listening still pending (Back, the speech screen's answer and leaving Search clear it); SearchState's session guard stops late in-app callbacks first.
    val useScreen: () -> Unit = {
        if (pending.events != null) {
            if (canUseScreen) runCatching { screen.launch(recognizeIntent(pending.bias)) }.onFailure { pending.take()?.let { state.voiceUnavailable() } }
            else pending.take()?.let { state.voiceUnavailable() }
        }
    }
    val startScribe: () -> Unit = {
        pending.events?.let { events ->
            scribe?.listen(events, scribeLanguages(Locale.getDefault(), state.spokenLanguages))
        }
    }
    val inApp: () -> Unit = { pending.events?.let { recognizer?.listen(it, pending.bias) } }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (route == VoiceRoute.Scribe) {
            if (granted) startScribe() else pending.take()?.broken()
        } else {
            if (granted) inApp() else useScreen()
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(state, route, scribe, recognizer, lifecycle) {
        val stopObserver = if (route == VoiceRoute.Scribe) scribeStopObserver(route, { scribe?.isActive == true }, state) else null
        stopObserver?.let(lifecycle::addObserver)
        state.micAvailability(route != VoiceRoute.None)
        state.startVoice = { bias, events ->
            pending.events = events; pending.bias = bias
            when (route) {
                VoiceRoute.Scribe -> if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                    startScribe() else permission.launch(Manifest.permission.RECORD_AUDIO)
                VoiceRoute.InApp -> if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                    inApp() else permission.launch(Manifest.permission.RECORD_AUDIO)
                VoiceRoute.SystemScreen -> useScreen()
                VoiceRoute.None -> pending.take()?.nothing()
            }
        }
        state.retryVoice = if (route == VoiceRoute.Scribe) null else { events ->
            if (pending.events === events) { recognizer?.cancel(); useScreen() }
        }
        state.cancelVoice = {
            scribe?.cancel()
            recognizer?.cancel()
            pending.take()
        }
        onDispose {
            stopObserver?.let(lifecycle::removeObserver)
            state.startVoice = null; state.retryVoice = null; state.cancelVoice = null
            scribe?.destroy()
            recognizer?.destroy()
            pending.take()
            state.voiceDetached()
        }
    }
}

fun heardNothing(error: Int): Boolean = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT

private class PendingVoice {
    var events: VoiceEvents? = null
    var bias: List<String> = emptyList()
    fun take(): VoiceEvents? = events.also { events = null }
}

private class InAppRecognizer(private val context: Context) {
    private var recognizer: SpeechRecognizer? = null

    fun listen(events: VoiceEvents, bias: List<String>) {
        cancel()
        val r = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull() ?: return events.broken()
        recognizer = r
        // Every callback goes through the SearchState session guard; a cancelled recognizer says nothing more.
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                if (heard.isEmpty()) events.nothing() else events.results(heard)
            }
            override fun onError(error: Int) {
                if (recognizer !== r) return
                if (heardNothing(error)) events.nothing() else events.broken()
            }
            override fun onReadyForSpeech(params: Bundle?) = events.ready()
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(events::partial)
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        runCatching { r.startListening(recognizeIntent(bias)) }.onFailure { events.broken() }
    }

    fun cancel() { recognizer?.let { runCatching { it.cancel(); it.destroy() } }; recognizer = null }
    fun destroy() = cancel()
}
