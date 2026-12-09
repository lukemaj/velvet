package com.velvet.player

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs scripts/bench/resume-proof-eval.sh on captured relaunch logs (logcat -v monotonic). */
class ResumeProofEvalScriptTest {
    private val script = File(System.getProperty("user.dir")).resolve("../scripts/bench/resume-proof-eval.sh").canonicalFile

    private fun run(log: String, saved: String, oldPid: String = "4100", newPid: String = "5200"): Pair<Int, String> {
        val file = File.createTempFile("relaunch", ".log").apply { writeText(log); deleteOnExit() }
        val process = ProcessBuilder("bash", script.path, file.path, "fx", saved, oldPid, newPid).redirectErrorStream(true).start()
        process.waitFor(20, TimeUnit.SECONDS)
        return process.exitValue() to process.inputStream.bufferedReader().readText()
    }

    private fun log(visible: String, position: Int = 20_313) = """
         100.000  1  1 I VelvetBench: RELAUNCH_START fixture=fx
         102.200 10 10 I VelvetTelemetry: PREPARE fixture=fx_relaunch subs=false forcePcm=false startPosMs=20196 modes=1
         102.400 10 10 I VelvetTelemetry: EXPIRED_URL_HTTP_404 fixture=fx_relaunch recovering=true
         102.900 10 10 I VelvetTelemetry: VIDEO_REVEALED fixture=fx_relaunch reason=AUDIO_PLAYOUT_STARTED coveredAfterFirstFrameMs=-1.0 positionMs=20200
         103.700 10 10 I VelvetTelemetry: VIDEO_VISIBLE fixture=fx_relaunch visibleMonoS=$visible positionMs=$position
    """.trimIndent()

    @Test
    fun theClockStopsAtTheFirstVisibleFrameNotAtAnAudioDrivenReveal() {
        // Audio started (reveal at 102.9 s) long before the first frame was on screen (110.6 s).
        val (code, out) = run(log("110.600"), "20196")
        assertTrue(out, out.contains("RESUME_TIME relaunch_to_visible_video_ms=10600 gate_ms=10000"))
        assertEquals("10.6 s to visible video fails the 10 s gate (2.9 s at the reveal would pass)", 1, code)
    }

    @Test
    fun theMeasuredResumeOf8Point45SecondsPassesThe10SecondGate() {
        val (code, out) = run(log("108.450"), "20196")
        assertTrue(out, out.contains("RESUME_TIME relaunch_to_visible_video_ms=8450 gate_ms=10000"))
        assertEquals(out, 0, code)
    }

    @Test
    fun aFastResumeAtTheSavedPositionPasses() {
        val (code, out) = run(log("102.950"), "20196")
        assertTrue(out, out.contains("relaunch_to_visible_video_ms=2950"))
        assertEquals(out, 0, code)
    }

    @Test
    fun aPolishLocaleDecimalCommaIsRejectedNotMisread() {
        val (code, out) = run(log("102,950"), "20196")
        assertTrue(out, out.contains("unparseable"))
        assertEquals(1, code)
    }

    @Test
    fun aResumeFarFromTheSavedPositionFails() {
        val (code, out) = run(log("102.950", position = 2_000), "20196")
        assertTrue(out, out.contains("more than 3 s"))
        assertEquals(1, code)
    }

    @Test
    fun aMissingExpiredUrlRejectionFails() {
        val (code, out) = run(log("102.950").lines().filterNot { "EXPIRED_URL" in it }.joinToString("\n"), "20196")
        assertTrue(out, out.contains("404/410"))
        assertEquals(1, code)
    }

    @Test
    fun anEmptyNewPidFails() {
        val (code, out) = run(log("102.950"), "20196", newPid = "")
        assertTrue(out, out.contains("PID missing"))
        assertEquals(1, code)
    }

    @Test
    fun twoProcessesOrTheKilledPidFail() {
        assertEquals(1, run(log("102.950"), "20196", newPid = "5200 5300").first)
        assertEquals(1, run(log("102.950"), "20196", oldPid = "4100", newPid = "4100").first)
        assertEquals(1, run(log("102.950"), "20196", oldPid = "").first)
    }

    @Test
    fun aRetryFixturesRejectionDoesNotCountForThisFixture() {
        // Only "fx_relaunch-retry" saw the 404; this fixture's own relaunch never reported one.
        val log = log("102.950").lines().joinToString("\n") {
            if ("EXPIRED_URL" in it) it.replace("fixture=fx_relaunch", "fixture=fx_relaunch-retry") else it
        }
        val (code, out) = run(log, "20196")
        assertEquals(out, 1, code)
        assertTrue(out, out.contains("404/410"))
    }
}
