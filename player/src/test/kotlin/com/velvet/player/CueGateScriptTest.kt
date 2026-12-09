package com.velvet.player

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs scripts/bench/cue-gate.sh on SUMMARY lines. */
class CueGateScriptTest {
    private val script = File(System.getProperty("user.dir")).resolve("../scripts/bench/cue-gate.sh").canonicalFile

    private fun run(summary: String, subs: String, seeks: String): Pair<Int, String> {
        val process = ProcessBuilder("bash", script.path, summary, subs, seeks).redirectErrorStream(true).start()
        process.waitFor(20, TimeUnit.SECONDS)
        return process.exitValue() to process.inputStream.bufferedReader().readText()
    }

    private fun summary(window: Int, afterSeek: Int) =
        "SUMMARY fixture=pass_a2_r1 cues=40 cuesWindow=$window cuesAfterSeek=$afterSeek ttffMs=900"

    @Test
    fun subtitlesThatVanishAfterTheFirstSeekFailASeekRow() {
        val (code, out) = run(summary(window = 25, afterSeek = 0), "true", "45,90,135")
        assertEquals(out, 1, code)
        assertTrue(out, out.contains("cuesAfterSeek=0"))
    }

    @Test
    fun cuesAfterTheSeekPassASeekRow() {
        assertEquals(0, run(summary(window = 25, afterSeek = 12), "true", "45,90,135").first)
    }

    @Test
    fun aRowWithoutSeeksNeedsCuesInsideTheWindow() {
        assertEquals(1, run(summary(window = 0, afterSeek = 0), "true", "").first)
        assertEquals(0, run(summary(window = 3, afterSeek = 0), "true", "").first)
    }

    @Test
    fun subtitlesOffIsNotJudgedAndAMissingCountFails() {
        assertEquals(0, run(summary(window = 0, afterSeek = 0), "false", "45").first)
        assertEquals(1, run("SUMMARY fixture=pass_a2_r1 cues=40", "true", "45").first)
    }
}
