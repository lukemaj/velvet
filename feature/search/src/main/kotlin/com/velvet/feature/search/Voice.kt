package com.velvet.feature.search

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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

/** How this device can take a spoken query, best first. */
enum class VoiceRoute {
    /** The recogniser runs inside Search, which shows "Listening…" itself. */
    InApp,

    /** The system's own speech screen returns the transcript. */
    SystemScreen,

    /** Neither exists: the mic is hidden and the keyboard is the way in. */
    None,
}

fun voiceRoute(context: Context): VoiceRoute = when {
    SpeechRecognizer.isRecognitionAvailable(context) -> VoiceRoute.InApp
    recognizeIntent().resolveActivity(context.packageManager) != null -> VoiceRoute.SystemScreen
    else -> VoiceRoute.None
}

private fun recognizeIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)

/**
 * Connects [state]'s mic key to speech recognition on this device. When the
 * in-app recogniser cannot start (no permission, no service), the system
 * speech screen is tried; with neither, the mic leaves the keyboard.
 */
@Composable
fun VoiceBinding(state: SearchState) {
    val context = LocalContext.current
    val route = remember { voiceRoute(context) }
    val canUseScreen = remember { recognizeIntent().resolveActivity(context.packageManager) != null }
    val holder = remember { PendingResult() }

    val screen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        } else {
            null
        }
        holder.deliver(text)
    }
    val recognizer = remember { InAppRecognizer(context) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        when {
            granted -> recognizer.listen(holder::deliver)
            canUseScreen -> runCatching { screen.launch(recognizeIntent()) }.onFailure { holder.deliver(null) }
            else -> holder.deliver(null)
        }
    }

    DisposableEffect(state) {
        state.micAvailability(route != VoiceRoute.None)
        state.startVoice = { onResult ->
            holder.callback = onResult
            when (route) {
                VoiceRoute.InApp ->
                    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        recognizer.listen(holder::deliver)
                    } else {
                        permission.launch(Manifest.permission.RECORD_AUDIO)
                    }
                VoiceRoute.SystemScreen -> runCatching { screen.launch(recognizeIntent()) }.onFailure { holder.deliver(null) }
                VoiceRoute.None -> holder.deliver(null)
            }
        }
        state.cancelVoice = {
            recognizer.cancel()
            holder.callback = null
        }
        onDispose {
            state.startVoice = null
            state.cancelVoice = null
            recognizer.destroy()
        }
    }
}

private class PendingResult {
    var callback: ((String?) -> Unit)? = null
    fun deliver(text: String?) {
        val cb = callback
        callback = null
        cb?.invoke(text)
    }
}

private class InAppRecognizer(private val context: Context) {
    private var recognizer: SpeechRecognizer? = null

    fun listen(onResult: (String?) -> Unit) {
        cancel()
        val r = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull() ?: return onResult(null)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) =
                onResult(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            override fun onError(error: Int) = onResult(null)
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        runCatching { r.startListening(recognizeIntent()) }.onFailure { onResult(null) }
    }

    fun cancel() {
        recognizer?.let { runCatching { it.cancel(); it.destroy() } }
        recognizer = null
    }

    fun destroy() = cancel()
}
