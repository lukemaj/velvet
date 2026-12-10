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

enum class VoiceRoute { InApp, SystemScreen, None }

fun voiceRoute(context: Context): VoiceRoute = when {
    SpeechRecognizer.isRecognitionAvailable(context) -> VoiceRoute.InApp
    recognizeIntent().resolveActivity(context.packageManager) != null -> VoiceRoute.SystemScreen
    else -> VoiceRoute.None
}

private fun recognizeIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)

@Composable
fun VoiceBinding(state: SearchState) {
    val context = LocalContext.current
    val route = remember { voiceRoute(context) }
    val canUseScreen = remember { recognizeIntent().resolveActivity(context.packageManager) != null }
    val holder = remember { PendingResult() }
    val screen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        holder.deliver(if (result.resultCode == Activity.RESULT_OK) result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() else null)
    }
    val recognizer = remember { InAppRecognizer(context) }
    val useScreen: () -> Unit = {
        if (canUseScreen) runCatching { screen.launch(recognizeIntent()) }.onFailure { holder.callback = null; state.voiceUnavailable() }
        else { holder.callback = null; state.voiceUnavailable() }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) recognizer.listen(holder::deliver, useScreen) else useScreen()
    }
    DisposableEffect(state) {
        state.micAvailability(route != VoiceRoute.None)
        state.startVoice = { onResult ->
            holder.callback = onResult
            when (route) {
                VoiceRoute.InApp -> if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                    recognizer.listen(holder::deliver, useScreen) else permission.launch(Manifest.permission.RECORD_AUDIO)
                VoiceRoute.SystemScreen -> useScreen()
                VoiceRoute.None -> holder.deliver(null)
            }
        }
        state.cancelVoice = { recognizer.cancel(); holder.callback = null }
        onDispose { state.startVoice = null; state.cancelVoice = null; recognizer.destroy() }
    }
}

fun heardNothing(error: Int): Boolean = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT

private class PendingResult {
    var callback: ((String?) -> Unit)? = null
    fun deliver(text: String?) { val cb = callback; callback = null; cb?.invoke(text) }
}

private class InAppRecognizer(private val context: Context) {
    private var recognizer: SpeechRecognizer? = null

    fun listen(onResult: (String?) -> Unit, onBroken: () -> Unit) {
        cancel()
        val r = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull() ?: return onBroken()
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) = onResult(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            override fun onError(error: Int) = if (heardNothing(error)) onResult(null) else onBroken()
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        runCatching { r.startListening(recognizeIntent()) }.onFailure { onBroken() }
    }

    fun cancel() { recognizer?.let { runCatching { it.cancel(); it.destroy() } }; recognizer = null }
    fun destroy() = cancel()
}
