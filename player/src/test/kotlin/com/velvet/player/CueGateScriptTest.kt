package com.velvet.player

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs scripts/bench/cue-gate.sh on captured logs with SUMMARY lines. */
class CueGateScriptTest {
    private val script = File(System.getProperty("user.dir")).resolve("../scripts/bench/cue-gate.sh").canonicalFile

    private fun run(log: String, subs: String = "true", seeks: String = "45,90,135", afterLastSeek: String = "false", fixture: String = "pass_a2_r1"): Pair<Int, String> {
        val file = File.createTempFile("bench", ".log").apply { writeText(log); deleteOnExit() }
        val process = ProcessBuilder("bash", script.path, file.path, fixture, subs, seeks, afterLastSeek).redirectErrorStream(true).start()
        process.waitFor(20, TimeUnit.SECONDS)
        return process.exitValue() to process.inputStream.bufferedReader().readText()
    }

    private fun summary(fixture: String, window: Int, afterSeek: Int) =
        " 12.000 1 1 I VelvetTelemetry: SUMMARY fixture=$fixture cues=40 cuesWindow=$window cuesAfterSeek=$afterSeek ttffMs=900"

    @Test
    fun aSeekRowNeedsCuesOnBothSidesOfTheFirstSeek() {
        val (vanished, out) = run(summary("pass_a2_r1", window = 25, afterSeek = 0))
        assertEquals(out, 1, vanished)
        val (onlyAfter, out2) = run(summary("pass_a2_r1", window = 12, afterSeek = 12))
        assertEquals("no cue before the first seek", 1, onlyAfter)
        assertTrue(out2, out2.contains("before the first seek=0"))
        assertEquals(0, run(summary("pass_a2_r1", window = 25, afterSeek = 12)).first)
    }

    @Test
    fun aWindowAfterTheLastSeekIsJudgedByItsOwnCues() {
        // Every cue of such a window comes after a seek, so before-seek cues are not required.
        assertEquals(0, run(summary("cold", window = 5, afterSeek = 0), seeks = "15,35", afterLastSeek = "true", fixture = "cold").first)
        assertEquals(1, run(summary("cold", window = 0, afterSeek = 0), seeks = "15,35", afterLastSeek = "true", fixture = "cold").first)
    }

    @Test
    fun aRowWithoutSeeksNeedsCuesInsideTheWindow() {
        assertEquals(1, run(summary("pass_a2_r1", window = 0, afterSeek = 0), seeks = "").first)
        assertEquals(0, run(summary("pass_a2_r1", window = 3, afterSeek = 0), seeks = "").first)
    }

    @Test
    fun theFixtureIdMatchesExactlyNotByPrefix() {
        // r10's good SUMMARY must not stand in for r1, whose own SUMMARY is missing.
        val (code, out) = run(summary("pass_a2_r10", window = 25, afterSeek = 12))
        assertEquals(out, 1, code)
        assertTrue(out, out.contains("no parseable cue counts"))
        val both = summary("pass_a2_r1", window = 25, afterSeek = 0) + "\n" + summary("pass_a2_r10", window = 25, afterSeek = 12)
        assertEquals("r1's own counts decide", 1, run(both).first)
    }

    @Test
    fun subtitlesOffIsNotJudged() {
        assertEquals(0, run("", subs = "false").first)
    }

    @Test
    fun theLastSummaryForTheIdDecides() {
        val bad = summary("pass_a2_r1", window = 25, afterSeek = 0)
        val good = summary("pass_a2_r1", window = 25, afterSeek = 12)
        assertEquals(0, run(bad + "\n" + good).first)
        assertEquals(1, run(good + "\n" + bad).first)
    }

    @Test
    fun aRetryOrDottedIdIsNotThisRow() {
        assertEquals(1, run(summary("pass_a2_r1-retry", window = 25, afterSeek = 12)).first)
        assertEquals(1, run(summary("pass_a2_r1", window = 25, afterSeek = 12), fixture = "pass.a2_r1").first)
    }
}
