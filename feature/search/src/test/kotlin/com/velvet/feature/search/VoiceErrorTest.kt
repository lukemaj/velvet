package com.velvet.feature.search

import android.speech.SpeechRecognizer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceErrorTest {
    @Test
    fun silenceAndNoMatchMeanTheRecogniserWorks() {
        assertTrue(heardNothing(SpeechRecognizer.ERROR_NO_MATCH))
        assertTrue(heardNothing(SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
    }

    @Test
    fun everyOtherErrorSendsVoiceSearchToAnotherRoute() {
        listOf(
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
        ).forEach { assertFalse(heardNothing(it)) }
    }
}
