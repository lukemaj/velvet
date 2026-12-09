package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class PassthroughFilteringAudioSinkTest {

    private val eac3 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC).setChannelCount(6).build()
    private val dtsHd = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_DTS_HD).setChannelCount(6).build()

    /** Records every call that reaches the wrapped sink, including Java default methods. */
    private class RecordingSink {
        val calls = mutableListOf<String>()
        val sink: AudioSink = Proxy.newProxyInstance(
            AudioSink::class.java.classLoader,
            arrayOf(AudioSink::class.java),
        ) { _, method, _ ->
            calls.add(method.name)
            defaultReturn(method)
        } as AudioSink

        private fun defaultReturn(method: Method): Any? = when (method.returnType) {
            java.lang.Boolean.TYPE -> true
            java.lang.Integer.TYPE -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            AudioOffloadSupport::class.java -> AudioOffloadSupport.DEFAULT_UNSUPPORTED
            else -> null
        }
    }

    @Test
    fun releaseReachesTheWrappedSink() {
        val recording = RecordingSink()
        val wrapper = PassthroughFilteringAudioSink(recording.sink) { true }

        wrapper.release()

        assertEquals(listOf("release"), recording.calls)
    }

    @Test
    fun everyAudioSinkDefaultMethodIsForwarded() {
        val defaults = AudioSink::class.java.methods.filter { it.isDefault }
        assertTrue("Media3 AudioSink should declare default methods", defaults.isNotEmpty())

        for (method in defaults) {
            val recording = RecordingSink()
            val wrapper = PassthroughFilteringAudioSink(recording.sink) { true }
            val args = method.parameterTypes.map { type ->
                when (type) {
                    Format::class.java -> eac3
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Boolean.TYPE -> false
                    // Non-null Kotlin parameters such as Clock or AudioOutputProvider get an inert stub.
                    else -> if (type.isInterface) Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, _, _ -> null } else null
                }
            }.toTypedArray()

            method.invoke(wrapper, *args)

            assertEquals("${method.name} must reach the wrapped sink", listOf(method.name), recording.calls)
        }
    }

    @Test
    fun rejectedFormatsAreUnsupportedWithoutAskingTheWrappedSink() {
        val recording = RecordingSink()
        val wrapper = PassthroughFilteringAudioSink(recording.sink) { it.sampleMimeType != MimeTypes.AUDIO_DTS_HD }

        assertFalse(wrapper.supportsFormat(dtsHd))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, wrapper.getFormatSupport(dtsHd))
        assertEquals(AudioOffloadSupport.DEFAULT_UNSUPPORTED, wrapper.getFormatOffloadSupport(dtsHd))
        assertTrue(recording.calls.isEmpty())

        assertTrue(wrapper.supportsFormat(eac3))
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, wrapper.getFormatSupport(eac3))
        assertEquals(listOf("supportsFormat", "getFormatSupport"), recording.calls)
    }
}
