package com.velvet.player

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for review round 4 (PR #14). */
class Round4FixesTest {
    private val ms = 1_000_000L

    private class RecordingEffects : StartupCoordinator.Effects {
        val events = mutableListOf<String>()
        var visibleNs: Long? = null
        override fun setCovered(covered: Boolean) { events += "covered=$covered" }
        override fun scheduleRevealTimeout(delayMs: Long) { events += "timeout" }
        override fun cancelRevealTimeout() = Unit
        override fun revealed(revealNs: Long, reason: StartupVideoGate.Reason, coveredAfterFirstFrameMs: Double) { events += "revealed" }
        override fun videoVisible(visibleNs: Long) {
            events += "visible"
            this.visibleNs = visibleNs
        }
    }

    @Test
    fun theScoredWindowStartsAtTheFirstVisibleFrameWhenAudioStartsFirst() {
        val effects = RecordingEffects()
        val startup = StartupCoordinator(effects)
        startup.reset()
        startup.onAudioPlayoutStarted(1_700 * ms) // audio-driven reveal, nothing rendered yet
        assertNull("no video on screen yet", effects.visibleNs)
        startup.onFrameRendered(1_950 * ms, 2_060 * ms)
        startup.onFrameRendered(1_992 * ms, 2_100 * ms)
        assertEquals(1_950 * ms, effects.visibleNs)
        assertEquals(1, effects.events.count { it == "visible" })
    }

    @Test
    fun aFrameRenderedWhileCoveredIsVisibleAtTheReveal() {
        val effects = RecordingEffects()
        val startup = StartupCoordinator(effects)
        startup.reset()
        startup.onFrameRendered(1_550 * ms, 1_660 * ms)
        startup.onAudioPlayoutStarted(1_700 * ms)
        assertEquals(1_700 * ms, effects.visibleNs)
    }

    @Test
    fun ninetyEightPointEightSecondsVisibleFailsANinetySecondWindow() {
        assertFalse(ScoredWindowCoverage.isComplete(coveredMs = 89_800L, windowSec = 90))
        assertTrue(ScoredWindowCoverage.isComplete(coveredMs = 90_000L, windowSec = 90))
    }

    @Test
    fun pcmRetryCoversTheVideoAgainUntilAudioRestarts() {
        val effects = RecordingEffects()
        val startup = StartupCoordinator(effects)
        startup.reset()
        startup.onFrameRendered(1_000 * ms, 1_110 * ms)
        startup.onAudioPlayoutStarted(1_200 * ms)
        val tracker = EligibleIntervalMetricsTracker()
        tracker.onFrameRendered(1_000 * ms, 1_000L, 1, 0)
        val rebuilds = mutableListOf<Long>()
        val retry = OneShotPcmRetry({}, { tracker }, { startup.reset() }, { rebuilds += it })
        effects.events.clear()

        assertTrue(retry.onAudioSinkFailure(42_000L, 2_000 * ms, 2_000L, 1L to 0L))
        assertEquals("covered=true", effects.events.first())
        assertFalse(startup.revealed)
        assertTrue(tracker.isExcluded())
        assertEquals(listOf(42_000L), rebuilds)
        assertFalse("only one retry", retry.onAudioSinkFailure(50_000L, 3_000 * ms, 3_000L, 2L to 0L))
    }

    @Test
    fun subtitlesOnSelectTheirTrackImmediatelyPreferredLanguageFirst() {
        val options = listOf(
            TextTrackOption(2, 0, "en", supported = true),
            TextTrackOption(3, 0, "pl", supported = true),
        )
        val applied = mutableListOf<Pair<Boolean, TextTrackOption?>>()
        val toggle = SubtitleToggle({ options }, { enabled, choice -> applied += enabled to choice })

        toggle.set(true, "pol")
        toggle.set(true, null)
        toggle.set(false, "pol")

        assertEquals(listOf(true to options[1], true to options[0], false to null), applied)
    }

    @Test
    fun subtitlesOnSkipUnsupportedTracks() {
        val options = listOf(
            TextTrackOption(2, 0, "en", supported = false),
            TextTrackOption(3, 0, "de", supported = true),
        )
        assertEquals(options[1], SubtitleToggle.choose(options, "eng"))
        assertNull(SubtitleToggle.choose(listOf(options[0]), null))
    }

    @Test
    fun languageCodesMatchAcrossIsoForms() {
        assertEquals("pl", SubtitleToggle.primaryLanguage("pol"))
        assertEquals("de", SubtitleToggle.primaryLanguage("ger"))
        assertEquals("de", SubtitleToggle.primaryLanguage("deu"))
        assertEquals("en", SubtitleToggle.primaryLanguage("en-US"))
        assertEquals("zh", SubtitleToggle.primaryLanguage("zh-Hant"))
        assertEquals("zh", SubtitleToggle.primaryLanguage("zh-TW"))
    }

    @Test
    fun subtitlesOnMatchesScriptTaggedTrackAgainstBareLanguagePreference() {
        val options = listOf(
            TextTrackOption(2, 0, "en", supported = true),
            TextTrackOption(3, 0, "zh-Hant", supported = true),
        )
        assertEquals(options[1], SubtitleToggle.choose(options, "zh"))
    }

    @Test
    fun recoveryOnAReplacedPlayerIsNotApplied() {
        val original = Any()
        val replacement = Any()
        val prepared = mutableListOf<Any>()
        assertFalse(RecoveryTarget.applyIfSame(current = replacement, recovering = original) { prepared += it })
        assertFalse(RecoveryTarget.applyIfSame(current = null, recovering = original) { prepared += it })
        assertTrue(RecoveryTarget.applyIfSame(current = original, recovering = original) { prepared += it })
        assertEquals(listOf(original), prepared)
    }

    @Test
    fun telemetryNumbersIgnoreAPolishDeviceLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale("pl", "PL"))
            assertEquals("12.5", TelemetryNumbers.fixed(12.5, 1))
            assertEquals("41980.123", TelemetryNumbers.fixed(41_980.123, 3))
        } finally {
            Locale.setDefault(previous)
        }
    }
}
