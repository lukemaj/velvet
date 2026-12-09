package com.velvet.player

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs scripts/bench/fixture-lines.sh, the exact fixture-id matcher run-bench.sh and cue-gate.sh use. */
class FixtureLinesScriptTest {
    private val benchDir = File(System.getProperty("user.dir")).resolve("../scripts/bench").canonicalFile

    private fun lines(log: String, event: String, fixture: String): List<String> {
        val file = File.createTempFile("bench", ".log").apply { writeText(log); deleteOnExit() }
        val process = ProcessBuilder("bash", benchDir.resolve("fixture-lines.sh").path, file.path, event, fixture).start()
        process.waitFor(20, TimeUnit.SECONDS)
        return process.inputStream.bufferedReader().readLines()
    }

    @Test
    fun onlyTheExactIdMatches() {
        val log = listOf(
            "1.0 I VelvetTelemetry: BENCH_COMPLETE fixture=pass_a2_r10 windowCoveredMs=180000",
            "2.0 I VelvetTelemetry: BENCH_COMPLETE fixture=pass_a2_r1-retry windowCoveredMs=180000",
            "3.0 I VelvetTelemetry: BENCH_COMPLETE fixture=passXa2_r1 windowCoveredMs=180000",
            "4.0 I VelvetTelemetry: WINDOW_CLOSED fixture=pass_a2_r1",
        ).joinToString("\n")
        assertEquals(emptyList<String>(), lines(log, "BENCH_COMPLETE", "pass_a2_r1"))
        // A dot in the id is a plain character, not a regex wildcard.
        assertEquals(emptyList<String>(), lines(log, "BENCH_COMPLETE", "pass.a2_r1"))
        assertEquals(1, lines(log, "WINDOW_CLOSED", "pass_a2_r1").size)
    }

    @Test
    fun aTrailingCarriageReturnStillMatches() {
        assertEquals(1, lines("1.0 I VelvetTelemetry: WINDOW_CLOSED fixture=pass_a2_r1\r\n", "WINDOW_CLOSED", "pass_a2_r1").size)
    }

    @Test
    fun theRunnerMatchesEveryFixtureEventThroughTheExactMatcher() {
        val runner = benchDir.resolve("run-bench.sh").readText()
        assertFalse("no regex/prefix grep on fixture ids", Regex("""grep[^\n]*fixture=\$\{FIXTURE_ID\}""").containsMatchIn(runner))
        for (event in listOf("WINDOW_CLOSED", "BENCH_COMPLETE", "BENCH_INCOMPLETE", "PLAYER_ERROR")) {
            assertTrue(event, runner.contains("seen $event"))
        }
        assertTrue(runner.contains("""fixture-lines.sh" "${'$'}TMP_LOG" SUMMARY "${'$'}FIXTURE_ID" | tail -n 1"""))
        assertTrue(runner.contains("""seen() { [[ -n "${'$'}("${'$'}SCRIPT_DIR/fixture-lines.sh" "${'$'}TMP_LOG" "${'$'}1" "${'$'}FIXTURE_ID")" ]]; }"""))
    }
}
