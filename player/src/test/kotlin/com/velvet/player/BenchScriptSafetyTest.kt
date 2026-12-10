package com.velvet.player

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises scripts/bench/check-tv-idle.sh and run-bench.sh with a fake adb stub on PATH. */
class BenchScriptSafetyTest {
    private val benchDir = File(System.getProperty("user.dir")!!).resolve("../scripts/bench").canonicalFile
    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanupTempDirs() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun runWithFakeAdb(
        scriptName: String,
        fakeAdbScript: String,
        env: Map<String, String> = emptyMap(),
    ): Triple<Int, String, File> {
        val tmpDir = Files.createTempDirectory("velvet-bench-test").toFile().also(tempDirs::add)
        val binDir = File(tmpDir, "bin").apply { mkdirs() }
        val adbFile = File(binDir, "adb").apply {
            writeText("#!/usr/bin/env bash\n$fakeAdbScript\n")
            setExecutable(true)
        }
        assertTrue(adbFile.canExecute())

        val pb = ProcessBuilder("/bin/bash", File(benchDir, scriptName).path)
            .redirectErrorStream(true)
        val mergedEnv = pb.environment()
        // Isolate tests from any operator-exported benchmark variables (such as OUT_DIR or SOURCE_TYPE).
        mergedEnv.clear()
        listOf("HOME", "TMPDIR", "LANG", "LC_ALL", "LC_CTYPE", "USER").forEach { key ->
            System.getenv(key)?.let { mergedEnv[key] = it }
        }
        mergedEnv["PATH"] = "${binDir.path}:${System.getenv("PATH")}"
        mergedEnv["TV_ADB"] = "stub:5555"
        mergedEnv["TEST_TMP"] = tmpDir.path
        mergedEnv.putAll(env)

        val process = pb.start()
        assertTrue("script timed out", process.waitFor(20, TimeUnit.SECONDS))
        return Triple(process.exitValue(), process.inputStream.bufferedReader().readText(), tmpDir)
    }

    @Test
    fun idleCheckTreatsOrdinaryVelvetViewingAsBusyAndBenchmarkOrLauncherAsIdle() {
        val viewerPlaying = """
            case "$*" in
              *"dumpsys window"*) echo "  mCurrentFocus=Window{1 u0 com.velvet.tv/com.velvet.tv.app.MainActivity}" ;;
              *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*)
                echo "  package=com.velvet.tv"
                echo "  state=PlaybackState {state=PLAYING(3)}"
                ;;
            esac
        """.trimIndent()
        val (busyPlayCode, busyPlayOut, _) = runWithFakeAdb("check-tv-idle.sh", viewerPlaying)
        assertEquals(busyPlayOut, 1, busyPlayCode)

        val viewerBrowsing = """
            case "$*" in
              *"dumpsys window"*) echo "  mCurrentFocus=Window{1 u0 com.velvet.tv/com.velvet.tv.app.MainActivity}" ;;
              *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*) echo "" ;;
            esac
        """.trimIndent()
        val (busyBrowseCode, busyBrowseOut, _) = runWithFakeAdb("check-tv-idle.sh", viewerBrowsing)
        assertEquals(busyBrowseOut, 1, busyBrowseCode)

        val launcherIdle = """
            case "$*" in
              *"dumpsys window"*) echo "  mCurrentFocus=Window{1 u0 com.spocky.projengmenu/com.spocky.projengmenu.ui.home.MainActivity}" ;;
              *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*) echo "" ;;
            esac
        """.trimIndent()
        val (idleLauncherCode, idleLauncherOut, _) = runWithFakeAdb("check-tv-idle.sh", launcherIdle)
        assertEquals(idleLauncherOut, 0, idleLauncherCode)

        val benchIdle = """
            case "$*" in
              *"dumpsys window"*)
                echo "  mCurrentFocus=Window{1 u0 com.velvet.tv/com.velvet.tv.app.BenchmarkActivity}"
                echo "  mFocusedApp=ActivityRecord{2 u0 com.velvet.tv/.app.BenchmarkActivity t7}"
                ;;
              *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*) echo "" ;;
            esac
        """.trimIndent()
        val (idleBenchCode, idleBenchOut, _) = runWithFakeAdb("check-tv-idle.sh", benchIdle)
        assertEquals(idleBenchOut, 0, idleBenchCode)

        val shadeOverBench = """
            case "$*" in
              *"dumpsys window"*)
                echo "  mCurrentFocus=Window{1 u0 NotificationShade}"
                echo "  mFocusedApp=ActivityRecord{2 u0 com.velvet.tv/.app.BenchmarkActivity t7}"
                ;;
              *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*) echo "" ;;
            esac
        """.trimIndent()
        val (shadeBenchCode, shadeBenchOut, _) = runWithFakeAdb("check-tv-idle.sh", shadeOverBench)
        assertEquals(shadeBenchOut, 0, shadeBenchCode)

        val shadeOverViewer = """
            if [[ "${'$'}1" == "-s" ]]; then shift 2; fi
            case "${'$'}1" in
              connect) exit 0 ;;
              shell)
                shift
                case "$*" in
                  *"dumpsys window"*)
                    echo "  mCurrentFocus=Window{1 u0 NotificationShade}"
                    echo "  mFocusedApp=ActivityRecord{2 u0 com.velvet.tv/.app.MainActivity t9}"
                    ;;
                  *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
                  *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
                  *"dumpsys media_session"*) echo "" ;;
                  *"am force-stop"*|*"am start"*)
                    echo "$*" >> "${'$'}TEST_TMP/mutations.txt"
                    ;;
                esac
                ;;
            esac
        """.trimIndent()
        val (shadeBusyCode, shadeBusyOut, shadeBusyTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = shadeOverViewer,
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to "https://example.invalid/sample.mp4",
            ),
        )
        assertEquals(shadeBusyOut, 1, shadeBusyCode)
        assertFalse("shade over ordinary Velvet must not force-stop or launch", File(shadeBusyTmp, "mutations.txt").exists())

        val shadeOverLauncher = """
            case "$*" in
              *"dumpsys window"*)
                echo "  mCurrentFocus=Window{1 u0 NotificationShade}"
                echo "  mFocusedApp=ActivityRecord{2 u0 com.spocky.projengmenu/.ui.home.MainActivity t1}"
                ;;
              *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*) echo "" ;;
            esac
        """.trimIndent()
        val (shadeIdleCode, shadeIdleOut, _) = runWithFakeAdb("check-tv-idle.sh", shadeOverLauncher)
        assertEquals(shadeIdleOut, 0, shadeIdleCode)

        val bgMediaPlayingNamed = """
            case "$*" in
              *"dumpsys window"*)
                echo "  mCurrentFocus=Window{1 u0 com.spocky.projengmenu/com.spocky.projengmenu.ui.home.MainActivity}"
                echo "  mFocusedApp=ActivityRecord{2 u0 com.spocky.projengmenu/.ui.home.MainActivity t1}"
                ;;
              *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*)
                echo "  package=com.spotify.tv.android"
                echo "  state=PlaybackState {state=PLAYING(3), position=12000}"
                ;;
            esac
        """.trimIndent()
        val (bgNamedCode, bgNamedOut, _) = runWithFakeAdb("check-tv-idle.sh", bgMediaPlayingNamed)
        assertEquals(bgNamedOut, 1, bgNamedCode)

        val bgMediaPlayingNumeric = """
            case "$*" in
              *"dumpsys window"*)
                echo "  mCurrentFocus=Window{1 u0 com.spocky.projengmenu/com.spocky.projengmenu.ui.home.MainActivity}"
                echo "  mFocusedApp=ActivityRecord{2 u0 com.spocky.projengmenu/.ui.home.MainActivity t1}"
                ;;
              *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*)
                echo "  package=com.spotify.tv.android"
                echo "  state=PlaybackState {state=3, position=12000}"
                ;;
            esac
        """.trimIndent()
        val (bgNumCode, bgNumOut, _) = runWithFakeAdb("check-tv-idle.sh", bgMediaPlayingNumeric)
        assertEquals(bgNumOut, 1, bgNumCode)

        val mediaSessionReadFails = """
            case "$*" in
              *"dumpsys window"*)
                echo "  mCurrentFocus=Window{1 u0 com.spocky.projengmenu/com.spocky.projengmenu.ui.home.MainActivity}"
                echo "  mFocusedApp=ActivityRecord{2 u0 com.spocky.projengmenu/.ui.home.MainActivity t1}"
                ;;
              *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*) exit 1 ;;
            esac
        """.trimIndent()
        val (mediaErrCode, mediaErrOut, _) = runWithFakeAdb("check-tv-idle.sh", mediaSessionReadFails)
        assertEquals(mediaErrOut, 1, mediaErrCode)
        assertTrue(mediaErrOut, mediaErrOut.contains("Failed to read media_session"))

        val mediaSessionTimeout = """
            case "$*" in
              *"dumpsys window"*)
                echo "  mCurrentFocus=Window{1 u0 com.spocky.projengmenu/com.spocky.projengmenu.ui.home.MainActivity}"
                echo "  mFocusedApp=ActivityRecord{2 u0 com.spocky.projengmenu/.ui.home.MainActivity t1}"
                ;;
              *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*)
                echo "*** SERVICE 'media_session' DUMP TIMEOUT (10000ms) EXPIRED ***"
                exit 0
                ;;
            esac
        """.trimIndent()
        val (mediaTimeoutCode, mediaTimeoutOut, _) = runWithFakeAdb("check-tv-idle.sh", mediaSessionTimeout)
        assertEquals(mediaTimeoutOut, 1, mediaTimeoutCode)
        assertTrue(mediaTimeoutOut, mediaTimeoutOut.contains("Incomplete media_session dumpsys"))

        val mediaServiceMissingStderr = """
            case "$*" in
              *"dumpsys window"*)
                echo "  mCurrentFocus=Window{1 u0 com.spocky.projengmenu/com.spocky.projengmenu.ui.home.MainActivity}"
                echo "  mFocusedApp=ActivityRecord{2 u0 com.spocky.projengmenu/.ui.home.MainActivity t1}"
                ;;
              *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*)
                echo "Can't find service: media_session" >&2
                exit 0
                ;;
            esac
        """.trimIndent()
        val (mediaMissingCode, mediaMissingOut, _) = runWithFakeAdb("check-tv-idle.sh", mediaServiceMissingStderr)
        assertEquals(mediaMissingOut, 1, mediaMissingCode)
        assertTrue(mediaMissingOut, mediaMissingOut.contains("Incomplete media_session dumpsys"))
    }

    private fun runBenchStubAdb(
        dumpBehavior: String,
        telemetryLog: String = """
              echo "12-10 12:00:01.000 I/VelvetTelemetry( 1): WINDOW_CLOSED fixture=sample_f"
              echo "12-10 12:00:02.000 I/VelvetTelemetry( 1): SUMMARY fixture=sample_f cues=0 cuesWindow=0 cuesAfterSeek=0"
              echo "12-10 12:00:03.000 I/VelvetTelemetry( 1): BENCH_COMPLETE fixture=sample_f"
        """.trimIndent(),
        postLaunchFocus: String = "com.velvet.tv/com.velvet.tv.app.BenchmarkActivity",
        takeoverOn: String = "",
        interferenceLogcatExitsEarly: Boolean = false,
        amStartFails: Boolean = false,
        audioMuteBehavior: String = "muted",
        postLaunchFocusFailsAfterMatch: Boolean = false,
        postLaunchFocusTimeoutAfterMatch: Boolean = false,
        interferenceLogLines: String = "",
    ): String = """
        # Strip leading -s <serial>
        if [[ "${'$'}1" == "-s" ]]; then shift 2; fi
        case "${'$'}1" in
          connect) exit 0 ;;
          logcat)
            if [[ "${'$'}2" == "-c" ]]; then exit 0; fi
            if [[ "$*" == *"VelvetTelemetry:I"* ]]; then
              if [[ -n "$interferenceLogLines" ]]; then
                for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
                  [[ -f "${'$'}TEST_TMP/interference_emitted" ]] && break
                  sleep 0.05
                done
              fi
              $telemetryLog
            elif [[ "$interferenceLogcatExitsEarly" == "true" ]]; then
              exit 1
            elif [[ -n "$interferenceLogLines" ]]; then
              # Emulate Android logcat -e (message body only) and ANDROID_LOG_TAGS fallback when no CLI filter spec is given.
              expr=""
              has_filter_spec=0
              shift
              while [[ "${'$'}#" -gt 0 ]]; do
                case "${'$'}1" in
                  -e) expr="${'$'}2"; shift 2 ;;
                  -v) shift 2 ;;
                  *:*) has_filter_spec=1; shift ;;
                  *) shift ;;
                esac
              done
              if [[ "${'$'}has_filter_spec" -eq 0 && "${'$'}{ANDROID_LOG_TAGS:-}" == *"*:S"* ]]; then
                :
              else
                printf '%s\n' "$interferenceLogLines" | while IFS= read -r line; do
                  body="${'$'}{line#*: }"
                  if [[ -z "${'$'}expr" ]] || grep -qE "${'$'}expr" <<<"${'$'}body"; then
                    printf '%s\n' "${'$'}line"
                  fi
                done
              fi
              touch "${'$'}TEST_TMP/interference_emitted"
            fi
            sleep 30
            ;;
          exec-out)
            shift
            if [[ "${'$'}1" == "screencap" ]]; then
              if [[ "$takeoverOn" == "screencap" ]]; then
                touch "${'$'}TEST_TMP/viewer_took_over"
                echo "VIEWER_FRAME"
              else
                echo "PNG_STUB"
              fi
              touch "${'$'}TEST_TMP/screencap_called.txt"
            elif [[ "${'$'}1" == "run-as" ]]; then
              echo '{"fixtureId": "sample_f", "freezeCount": 0}'
            fi
            ;;
          shell)
            shift
            REMOTE_CMD="${'$'}*"
            case "${'$'}REMOTE_CMD" in
              *"dumpsys window"*)
                if [[ -f "${'$'}TEST_TMP/viewer_took_over" ]]; then
                  echo "  mCurrentFocus=Window{3 u0 com.velvet.tv/com.velvet.tv.app.MainActivity}"
                elif [[ -f "${'$'}TEST_TMP/launched" ]]; then
                  echo "  mCurrentFocus=Window{2 u0 $postLaunchFocus}"
                  if [[ "$postLaunchFocusTimeoutAfterMatch" == "true" ]]; then
                    echo "*** SERVICE 'window' DUMP TIMEOUT (10000ms) EXPIRED ***"
                  fi
                  if [[ "$postLaunchFocusFailsAfterMatch" == "true" ]]; then
                    exit 1
                  fi
                else
                  echo "  mCurrentFocus=Window{1 u0 com.spocky.projengmenu/.MainActivity}"
                fi
                ;;
              *"dumpsys power"*) echo "  mWakefulness=Asleep" ;;
              *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
              *"dumpsys media_session"*) echo "" ;;
              *"dumpsys audio"*)
                case "$audioMuteBehavior" in
                  muted)
                    echo "- STREAM_MUSIC:"
                    echo "   Muted: true"
                    ;;
                  muted_large_dump)
                    echo "- STREAM_MUSIC:"
                    echo "   Muted: true"
                    echo "- STREAM_RING:"
                    # Emit >256 KiB of trailing dumpsys audio output to catch early-exit SIGPIPE under pipefail.
                    python3 -c 'print(("   padding_line_0123456789abcdef0123456789abcdef0123456789abcdef\n") * 4500, end="")'
                    ;;
                  adb_error)
                    exit 1
                    ;;
                  partial_true_then_error)
                    echo "- STREAM_MUSIC:"
                    echo "   Muted: true"
                    exit 1
                    ;;
                  partial_false_then_error)
                    echo "- STREAM_MUSIC:"
                    echo "   Muted: false"
                    exit 1
                    ;;
                  partial_true_then_timeout)
                    echo "- STREAM_MUSIC:"
                    echo "   Muted: true"
                    echo "*** SERVICE 'audio' DUMP TIMEOUT (10000ms) EXPIRED ***"
                    exit 0
                    ;;
                  unmuted_then_muted)
                    echo "- STREAM_MUSIC:"
                    if [[ -f "${'$'}TEST_TMP/mute_toggled" ]]; then
                      echo "   Muted: true"
                    else
                      echo "   Muted: false"
                    fi
                    ;;
                  stuck_unmuted)
                    echo "- STREAM_MUSIC:"
                    echo "   Muted: false"
                    ;;
                  unreadable)
                    echo "AudioService unavailable"
                    ;;
                esac
                ;;
              *"input keyevent KEYCODE_VOLUME_MUTE"*)
                touch "${'$'}TEST_TMP/mute_toggled"
                ;;
              *"'am' 'start'"*|*"am start"*)
                if [[ "$amStartFails" == "true" ]]; then
                  echo "Error: am start failed" >&2
                  exit 1
                fi
                touch "${'$'}TEST_TMP/launched"
                # Execute through POSIX sh like adbd does, capturing the stream_url value verbatim.
                sh -c '
                  am() {
                    while [ "${'$'}#" -gt 0 ]; do
                      if [ "${'$'}1" = "--es" ] && [ "${'$'}2" = "stream_url" ]; then
                        printf "%s" "${'$'}3" > "${'$'}TEST_TMP/captured_url.txt"
                      fi
                      shift
                    done
                  }
                  eval "${'$'}1"
                ' _ "${'$'}REMOTE_CMD"
                ;;
              *"am force-stop"*)
                if [[ -f "${'$'}TEST_TMP/launched" ]]; then
                  echo "${'$'}REMOTE_CMD" >> "${'$'}TEST_TMP/post_launch_force_stops.txt"
                fi
                ;;
              *"dumpsys activity"*"--velvet-telemetry"*)
                $dumpBehavior
                ;;
              *"dumpsys meminfo"*)
                if [[ "$takeoverOn" == "meminfo" ]]; then
                  touch "${'$'}TEST_TMP/viewer_took_over"
                fi
                touch "${'$'}TEST_TMP/meminfo_called.txt"
                echo "        TOTAL PSS:   150000"
                ;;
              *) exit 0 ;;
            esac
            ;;
        esac
    """.trimIndent()

    @Test
    fun runBenchQuotesApostrophesAndAmpersandsAndValidatesCompleteFramedTelemetry() {
        val trickyUrl = "https://example.invalid/O'Brien.mp4?a=1&b=2;c=3"
        val validDump = """
            echo "VELVET_TELEMETRY_JSON_BEGIN"
            echo '{"fixtureId": "sample_f", "freezeCount": 0}'
            echo "VELVET_TELEMETRY_JSON_END"
        """.trimIndent()
        val outDirGood = Files.createTempDirectory("velvet-out-good").toFile().also(tempDirs::add)
        val (goodCode, goodOut, goodTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirGood.path,
                "CAPTURE_POST_WINDOW_PNG" to "1",
            ),
        )
        assertEquals(goodOut, 0, goodCode)
        assertEquals(trickyUrl, File(goodTmp, "captured_url.txt").readText())
        val savedJson = File(outDirGood, "sample_f_telemetry.json")
        assertTrue("validated JSON should be saved", savedJson.isFile)
        assertTrue(savedJson.readText().contains(""""fixtureId": "sample_f""""))
        assertTrue("BenchmarkActivity focus should capture post-window png", File(outDirGood, "sample_f_post_window.png").isFile)
        assertTrue("BenchmarkActivity focus should sample meminfo", File(goodTmp, "meminfo_called.txt").isFile)
        assertTrue("BenchmarkActivity focus should allow cleanup force-stop", File(goodTmp, "post_launch_force_stops.txt").isFile)

        val truncatedDump = """
            echo "VELVET_TELEMETRY_JSON_BEGIN"
            echo '{"fixtureId": "sample_f",'
            exit 1
        """.trimIndent()
        val outDirBad = Files.createTempDirectory("velvet-out-bad").toFile().also(tempDirs::add)
        val (badCode, badOut, _) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(truncatedDump),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirBad.path,
            ),
        )
        assertNotEquals("truncated dump must fail", 0, badCode)
        assertTrue(badOut, badOut.contains("TELEMETRY_MISSING"))
        assertFalse("invalid JSON must not be saved", File(outDirBad, "sample_f_telemetry.json").exists())

        // PYTHONOPTIMIZE=1 must still reject mismatched fixtureId (no reliance on Python assert).
        val wrongFixtureDump = """
            echo "VELVET_TELEMETRY_JSON_BEGIN"
            echo '{"fixtureId": "other_fixture", "freezeCount": 0}'
            echo "VELVET_TELEMETRY_JSON_END"
        """.trimIndent()
        val outDirOpt = Files.createTempDirectory("velvet-out-opt").toFile().also(tempDirs::add)
        val (optCode, optOut, _) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(wrongFixtureDump),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirOpt.path,
                "PYTHONOPTIMIZE" to "1",
            ),
        )
        assertNotEquals("mismatched fixture under PYTHONOPTIMIZE=1 must fail", 0, optCode)
        assertTrue(optOut, optOut.contains("TELEMETRY_MISSING"))
        assertFalse("mismatched JSON must not be saved", File(outDirOpt, "sample_f_telemetry.json").exists())

        // Viewer takeover after WINDOW_CLOSED must skip screencap, meminfo, telemetry JSON write, and force-stop.
        val takeoverLog = """
            echo "12-10 12:00:01.000 I/VelvetTelemetry( 1): WINDOW_CLOSED fixture=sample_f"
            echo "12-10 12:00:02.000 I/VelvetTelemetry( 1): PLAYER_ERROR fixture=sample_f"
        """.trimIndent()
        val outDirErr = Files.createTempDirectory("velvet-out-err").toFile().also(tempDirs::add)
        val (errCode, errOut, errTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, telemetryLog = takeoverLog, postLaunchFocus = "com.velvet.tv/com.velvet.tv.app.MainActivity"),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirErr.path,
                "CAPTURE_POST_WINDOW_PNG" to "1",
            ),
        )
        assertNotEquals("viewer takeover must fail", 0, errCode)
        assertFalse("viewer takeover must not save telemetry JSON", File(outDirErr, "sample_f_telemetry.json").exists())
        assertFalse("viewer takeover must not capture viewer screen", File(outDirErr, "sample_f_post_window.png").exists())
        assertFalse("viewer takeover must not invoke screencap", File(errTmp, "screencap_called.txt").exists())
        assertFalse("viewer takeover must not sample meminfo", File(errTmp, "meminfo_called.txt").exists())
        assertTrue(errOut, errOut.contains("OWNERSHIP_LOST"))
        assertTrue(errOut, errOut.contains("SKIP_FORCE_STOP"))
        assertFalse("viewer MainActivity takeover must not be force-stopped", File(errTmp, "post_launch_force_stops.txt").exists())

        // Viewer takes over during screencap: provisional viewer frame must be discarded, exit 4, no JSON, no force-stop.
        val outDirCapRace = Files.createTempDirectory("velvet-out-cap-race").toFile().also(tempDirs::add)
        val (capRaceCode, capRaceOut, capRaceTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, takeoverOn = "screencap"),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirCapRace.path,
                "CAPTURE_POST_WINDOW_PNG" to "1",
            ),
        )
        assertEquals(capRaceOut, 4, capRaceCode)
        assertFalse("viewer frame during screencap must be discarded", File(outDirCapRace, "sample_f_post_window.png").exists())
        assertFalse("screencap takeover must not write telemetry JSON", File(outDirCapRace, "sample_f_telemetry.json").exists())
        assertFalse("screencap takeover must not sample meminfo", File(capRaceTmp, "meminfo_called.txt").exists())
        assertFalse("screencap takeover must not force-stop viewer", File(capRaceTmp, "post_launch_force_stops.txt").exists())

        // Viewer takes over during end-of-run meminfo: interrupted run must exit 4, discard PNG & JSON, and preserve viewer.
        val outDirMemRace = Files.createTempDirectory("velvet-out-mem-race").toFile().also(tempDirs::add)
        val (memRaceCode, memRaceOut, memRaceTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, takeoverOn = "meminfo"),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirMemRace.path,
                "CAPTURE_POST_WINDOW_PNG" to "1",
            ),
        )
        assertEquals(memRaceOut, 4, memRaceCode)
        assertFalse("meminfo takeover must discard provisional PNG", File(outDirMemRace, "sample_f_post_window.png").exists())
        assertFalse("meminfo takeover must not write telemetry JSON", File(outDirMemRace, "sample_f_telemetry.json").exists())
        assertFalse("meminfo takeover must not force-stop viewer", File(memRaceTmp, "post_launch_force_stops.txt").exists())

        // Missing WINDOW_CLOSED skips interference checking and must fail even when SUMMARY + BENCH_COMPLETE + valid JSON appear.
        val missingWindowClosedLog = """
            echo "12-10 12:00:02.000 I/VelvetTelemetry( 1): SUMMARY fixture=sample_f cues=0 cuesWindow=0 cuesAfterSeek=0"
            echo "12-10 12:00:03.000 I/VelvetTelemetry( 1): BENCH_COMPLETE fixture=sample_f"
        """.trimIndent()
        val outDirNoWindowClose = Files.createTempDirectory("velvet-out-no-wc").toFile().also(tempDirs::add)
        val (noWcCode, noWcOut, _) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, telemetryLog = missingWindowClosedLog),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirNoWindowClose.path,
            ),
        )
        assertNotEquals("missing WINDOW_CLOSED must fail because interference check never ran", 0, noWcCode)
        assertTrue(noWcOut, noWcOut.contains("INTERFERENCE_UNCHECKED"))
        assertFalse("missing WINDOW_CLOSED must not save telemetry JSON", File(outDirNoWindowClose, "sample_f_telemetry.json").exists())

        // Early exit of the interference logcat recorder must fail instead of passing an empty capture as zero interference.
        val outDirEarlyIntExit = Files.createTempDirectory("velvet-out-early-int").toFile().also(tempDirs::add)
        val (earlyIntCode, earlyIntOut, _) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, interferenceLogcatExitsEarly = true),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirEarlyIntExit.path,
            ),
        )
        assertNotEquals("early interference recorder exit must fail", 0, earlyIntCode)
        assertTrue(earlyIntOut, earlyIntOut.contains("INTERFERENCE_UNCHECKED"))
        assertFalse("early interference recorder exit must not save telemetry JSON", File(outDirEarlyIntExit, "sample_f_telemetry.json").exists())

        // Reusing OUT_DIR + FIXTURE_ID for a failed retry after a prior pass must clear stale JSON/PNG so artifacts never mix.
        val (retryFailCode, retryFailOut, _) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, interferenceLogcatExitsEarly = true),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirGood.path,
                "CAPTURE_POST_WINDOW_PNG" to "1",
            ),
        )
        assertNotEquals("failed retry in reused OUT_DIR must fail", 0, retryFailCode)
        assertTrue(retryFailOut, retryFailOut.contains("INTERFERENCE_UNCHECKED"))
        assertFalse("failed retry must remove stale telemetry JSON from prior run", File(outDirGood, "sample_f_telemetry.json").exists())
        assertFalse("failed retry must remove stale post-window PNG from prior run", File(outDirGood, "sample_f_post_window.png").exists())

        // Reusing OUT_DIR + FIXTURE_ID when ADB am start fails under set -e must still clear stale artifacts from a prior pass.
        val outDirLaunchFail = Files.createTempDirectory("velvet-out-launch-fail").toFile().also(tempDirs::add)
        val (passBeforeFailCode, passBeforeFailOut, _) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirLaunchFail.path,
                "CAPTURE_POST_WINDOW_PNG" to "1",
            ),
        )
        assertEquals(passBeforeFailOut, 0, passBeforeFailCode)
        assertTrue(File(outDirLaunchFail, "sample_f_telemetry.json").isFile)
        assertTrue(File(outDirLaunchFail, "sample_f_post_window.png").isFile)
        assertTrue(File(outDirLaunchFail, "sample_f_velvet.log").isFile)

        val (launchFailCode, _, _) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, amStartFails = true),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirLaunchFail.path,
                "CAPTURE_POST_WINDOW_PNG" to "1",
            ),
        )
        assertNotEquals("am start failure must exit non-zero", 0, launchFailCode)
        assertFalse("am start failure must clear stale telemetry JSON", File(outDirLaunchFail, "sample_f_telemetry.json").exists())
        assertFalse("am start failure must clear stale post-window PNG", File(outDirLaunchFail, "sample_f_post_window.png").exists())
        assertFalse("am start failure must clear stale velvet log", File(outDirLaunchFail, "sample_f_velvet.log").exists())

        // FIXTURE_ID with path traversal must be rejected before any cleanup or ADB call.
        val parentDir = Files.createTempDirectory("velvet-traversal-parent").toFile().also(tempDirs::add)
        val sentinel = File(parentDir, "escape_telemetry.json").apply { writeText("keep") }
        val nestedOut = File(parentDir, "child").apply { mkdirs() }
        val recordAdb = """
            echo "$*" >> "${'$'}TEST_TMP/adb_called.txt"
            exit 0
        """.trimIndent()
        val (travCode, travOut, travTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = recordAdb,
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "../escape",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "OUT_DIR" to nestedOut.path,
            ),
        )
        assertEquals(travOut, 2, travCode)
        assertTrue("sentinel outside OUT_DIR must survive rejected FIXTURE_ID", sentinel.isFile)
        assertFalse("rejected FIXTURE_ID must not invoke adb", File(travTmp, "adb_called.txt").exists())

        // Private URL, 65-char ID, 40-hex hash, and IPv4 must be rejected without echoing input or invoking ADB.
        val privateInputs = listOf(
            "https://secret.example.invalid/private-title",
            "a".repeat(65),
            "0123456789abcdef0123456789abcdef01234567",
            "prefix_0123456789abcdef0123456789abcdef01234567",
            "192.0.2.1",
            "example.local",
            "nas.home",
            "localhost",
        )
        for (badId in privateInputs) {
            val (badIdCode, badIdOut, badIdTmp) = runWithFakeAdb(
                scriptName = "run-bench.sh",
                fakeAdbScript = recordAdb,
                env = mapOf(
                    "PKG" to "com.velvet.tv",
                    "FIXTURE_ID" to badId,
                    "SOURCE_TYPE" to "direct_http",
                    "STREAM_URL" to trickyUrl,
                ),
            )
            assertEquals("invalid FIXTURE_ID must exit 2: $badIdOut", 2, badIdCode)
            assertFalse("rejected FIXTURE_ID must never be echoed to stderr", badIdOut.contains(badId))
            assertFalse("rejected FIXTURE_ID must not invoke adb", File(badIdTmp, "adb_called.txt").exists())
        }

        // Unmuted TV: toggles KEYCODE_VOLUME_MUTE once, re-verifies Muted: true, and runs normally.
        val outDirMuteToggle = Files.createTempDirectory("velvet-out-mute-ok").toFile().also(tempDirs::add)
        val (muteOkCode, muteOkOut, muteOkTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, audioMuteBehavior = "unmuted_then_muted"),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirMuteToggle.path,
            ),
        )
        assertEquals(muteOkOut, 0, muteOkCode)
        assertTrue("confirmed unmuted TV must toggle mute before launch", File(muteOkTmp, "mute_toggled").isFile)
        assertTrue("confirmed muted TV should launch playback", File(muteOkTmp, "launched").isFile)

        // Stuck unmuted TV: toggles once, sees Muted: false again, and aborts before launching playback.
        val (muteFailCode, muteFailOut, muteFailTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, audioMuteBehavior = "stuck_unmuted"),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
            ),
        )
        assertNotEquals("stuck unmuted TV must refuse playback", 0, muteFailCode)
        assertTrue(muteFailOut, muteFailOut.contains("could not be confirmed muted"))
        assertTrue("confirmed false should attempt mute once", File(muteFailTmp, "mute_toggled").isFile)
        assertFalse("unconfirmed mute must not launch playback", File(muteFailTmp, "launched").exists())

        // Unreadable mute state: never toggles mute blindly and refuses to launch playback.
        val (muteUnreadableCode, muteUnreadableOut, muteUnreadableTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, audioMuteBehavior = "unreadable"),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
            ),
        )
        assertNotEquals("unreadable mute state must refuse playback", 0, muteUnreadableCode)
        assertTrue(muteUnreadableOut, muteUnreadableOut.contains("mute state unreadable"))
        assertFalse("unreadable mute state must not toggle KEYCODE_VOLUME_MUTE", File(muteUnreadableTmp, "mute_toggled").exists())
        assertFalse("unreadable mute state must not launch playback", File(muteUnreadableTmp, "launched").exists())

        // Large (>256 KiB) dumpsys audio output after STREAM_MUSIC must not fail with SIGPIPE (141) under pipefail.
        val outDirLargeAudio = Files.createTempDirectory("velvet-out-large-audio").toFile().also(tempDirs::add)
        val (largeAudioCode, largeAudioOut, largeAudioTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, audioMuteBehavior = "muted_large_dump"),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirLargeAudio.path,
            ),
        )
        assertEquals(largeAudioOut, 0, largeAudioCode)
        assertTrue("large dumpsys audio with Muted: true must launch playback", File(largeAudioTmp, "launched").isFile)
        assertFalse("already-muted TV must not toggle mute", File(largeAudioTmp, "mute_toggled").exists())

        // Failing adb during dumpsys audio must reach the explicit unreadable error without launching or toggling mute,
        // even when adb printed partial Muted: true or Muted: false before exiting non-zero, and must clear prior OUT_DIR artifacts.
        for (partialBehavior in listOf("adb_error", "partial_true_then_error", "partial_false_then_error", "partial_true_then_timeout")) {
            val outDirPreflightFail = Files.createTempDirectory("velvet-out-preflight-$partialBehavior").toFile().also(tempDirs::add)
            File(outDirPreflightFail, "sample_f_telemetry.json").writeText("""{"fixtureId":"sample_f"}""")
            File(outDirPreflightFail, "sample_f_post_window.png").writeText("OLD_PNG")
            File(outDirPreflightFail, "sample_f_velvet.log").writeText("OLD_LOG")

            val (adbAudioErrCode, adbAudioErrOut, adbAudioErrTmp) = runWithFakeAdb(
                scriptName = "run-bench.sh",
                fakeAdbScript = runBenchStubAdb(validDump, audioMuteBehavior = partialBehavior),
                env = mapOf(
                    "PKG" to "com.velvet.tv",
                    "FIXTURE_ID" to "sample_f",
                    "SOURCE_TYPE" to "direct_http",
                    "STREAM_URL" to trickyUrl,
                    "OUT_DIR" to outDirPreflightFail.path,
                ),
            )
            assertNotEquals("failed adb dumpsys audio ($partialBehavior) must refuse playback", 0, adbAudioErrCode)
            assertTrue(adbAudioErrOut, adbAudioErrOut.contains("mute state unreadable"))
            assertFalse("failed adb ($partialBehavior) must not toggle mute", File(adbAudioErrTmp, "mute_toggled").exists())
            assertFalse("failed adb ($partialBehavior) must not launch playback", File(adbAudioErrTmp, "launched").exists())
            assertFalse("preflight failure ($partialBehavior) must clear stale JSON", File(outDirPreflightFail, "sample_f_telemetry.json").exists())
            assertFalse("preflight failure ($partialBehavior) must clear stale PNG", File(outDirPreflightFail, "sample_f_post_window.png").exists())
            assertFalse("preflight failure ($partialBehavior) must clear stale log", File(outDirPreflightFail, "sample_f_velvet.log").exists())
        }

        // Failed dumpsys window after printing matching BenchmarkActivity focus must fail closed in bench_owns_foreground
        // (no screencap, no meminfo, no telemetry JSON, no force-stop, exit 4).
        val outDirFocusFail = Files.createTempDirectory("velvet-out-focus-fail").toFile().also(tempDirs::add)
        val (focusFailCode, focusFailOut, focusFailTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, postLaunchFocusFailsAfterMatch = true),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirFocusFail.path,
                "CAPTURE_POST_WINDOW_PNG" to "1",
            ),
        )
        assertEquals(focusFailOut, 4, focusFailCode)
        assertFalse("partial focus read error must not invoke screencap", File(focusFailTmp, "screencap_called.txt").exists())
        assertFalse("partial focus read error must not sample meminfo", File(focusFailTmp, "meminfo_called.txt").exists())
        assertFalse("partial focus read error must not write telemetry JSON", File(outDirFocusFail, "sample_f_telemetry.json").exists())
        assertFalse("partial focus read error must not force-stop", File(focusFailTmp, "post_launch_force_stops.txt").exists())

        // Android 14 dumpsys window timeout (exit 0 + DUMP TIMEOUT marker after matching focus) must also fail closed.
        val outDirFocusTimeout = Files.createTempDirectory("velvet-out-focus-timeout").toFile().also(tempDirs::add)
        val (focusTimeoutCode, focusTimeoutOut, focusTimeoutTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, postLaunchFocusTimeoutAfterMatch = true),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirFocusTimeout.path,
                "CAPTURE_POST_WINDOW_PNG" to "1",
            ),
        )
        assertEquals(focusTimeoutOut, 4, focusTimeoutCode)
        assertFalse("timed-out focus dump must not invoke screencap", File(focusTimeoutTmp, "screencap_called.txt").exists())
        assertFalse("timed-out focus dump must not sample meminfo", File(focusTimeoutTmp, "meminfo_called.txt").exists())
        assertFalse("timed-out focus dump must not write telemetry JSON", File(outDirFocusTimeout, "sample_f_telemetry.json").exists())
        assertFalse("timed-out focus dump must not force-stop", File(focusTimeoutTmp, "post_launch_force_stops.txt").exists())

        // Unset SOURCE_TYPE with valid FIXTURE_ID must clear prior OUT_DIR artifacts before failing.
        val outDirNoSource = Files.createTempDirectory("velvet-out-no-source").toFile().also(tempDirs::add)
        File(outDirNoSource, "sample_f_telemetry.json").writeText("""{"fixtureId":"sample_f"}""")
        File(outDirNoSource, "sample_f_post_window.png").writeText("OLD_PNG")
        File(outDirNoSource, "sample_f_velvet.log").writeText("OLD_LOG")
        val (noSrcCode, _, noSrcTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = recordAdb,
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "OUT_DIR" to outDirNoSource.path,
            ),
        )
        assertNotEquals("missing SOURCE_TYPE must exit non-zero", 0, noSrcCode)
        assertFalse("missing SOURCE_TYPE must clear stale JSON", File(outDirNoSource, "sample_f_telemetry.json").exists())
        assertFalse("missing SOURCE_TYPE must clear stale PNG", File(outDirNoSource, "sample_f_post_window.png").exists())
        assertFalse("missing SOURCE_TYPE must clear stale log", File(outDirNoSource, "sample_f_velvet.log").exists())
        assertFalse("missing SOURCE_TYPE must not invoke adb", File(noSrcTmp, "adb_called.txt").exists())

        // Invalid WINDOW_SEC must clear prior OUT_DIR artifacts for a valid FIXTURE_ID before exiting non-zero.
        val outDirBadWin = Files.createTempDirectory("velvet-out-bad-win").toFile().also(tempDirs::add)
        File(outDirBadWin, "sample_f_telemetry.json").writeText("""{"fixtureId":"sample_f"}""")
        File(outDirBadWin, "sample_f_post_window.png").writeText("OLD_PNG")
        File(outDirBadWin, "sample_f_velvet.log").writeText("OLD_LOG")
        val (badWinCode, _, badWinTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = recordAdb,
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "bad_window",
                "OUT_DIR" to outDirBadWin.path,
            ),
        )
        assertNotEquals("invalid WINDOW_SEC must exit non-zero", 0, badWinCode)
        assertFalse("invalid WINDOW_SEC must clear stale JSON", File(outDirBadWin, "sample_f_telemetry.json").exists())
        assertFalse("invalid WINDOW_SEC must clear stale PNG", File(outDirBadWin, "sample_f_post_window.png").exists())
        assertFalse("invalid WINDOW_SEC must clear stale log", File(outDirBadWin, "sample_f_velvet.log").exists())
        assertFalse("invalid WINDOW_SEC must not invoke adb", File(badWinTmp, "adb_called.txt").exists())

        // Viewer opens ordinary Velvet during mute verification (both Muted: true and Muted: false):
        // the rechecks must refuse before sending KEYCODE_VOLUME_MUTE, am force-stop, or 'am' 'start'.
        for (reportedMute in listOf("true", "false")) {
            val viewerDuringMute = """
                if [[ "${'$'}1" == "-s" ]]; then shift 2; fi
                case "${'$'}1" in
                  connect) exit 0 ;;
                  shell)
                    shift
                    REMOTE_CMD="${'$'}*"
                    case "${'$'}REMOTE_CMD" in
                      *"dumpsys window"*)
                        if [[ -f "${'$'}TEST_TMP/viewer_opened_during_mute" ]]; then
                          echo "  mCurrentFocus=Window{2 u0 com.velvet.tv/com.velvet.tv.app.MainActivity}"
                          echo "  mFocusedApp=ActivityRecord{2 u0 com.velvet.tv/.app.MainActivity t9}"
                        else
                          echo "  mCurrentFocus=Window{1 u0 com.spocky.projengmenu/com.spocky.projengmenu.ui.home.MainActivity}"
                          echo "  mFocusedApp=ActivityRecord{1 u0 com.spocky.projengmenu/.ui.home.MainActivity t1}"
                        fi
                        ;;
                      *"dumpsys power"*) echo "  mWakefulness=Awake" ;;
                      *"dumpsys hdmi_control"*) echo "  mActiveSource: (0x00, 0x0000)" ;;
                      *"dumpsys media_session"*) echo "" ;;
                      *"dumpsys audio"*)
                        touch "${'$'}TEST_TMP/viewer_opened_during_mute"
                        echo "- STREAM_MUSIC:"
                        echo "   Muted: $reportedMute"
                        ;;
                      *"KEYCODE_VOLUME_MUTE"*|*"am force-stop"*|*"'am' 'start'"*|*"am start"*)
                        echo "${'$'}REMOTE_CMD" >> "${'$'}TEST_TMP/mutations.txt"
                        ;;
                    esac
                    ;;
                esac
            """.trimIndent()
            val (preflightTakeoverCode, preflightTakeoverOut, preflightTakeoverTmp) = runWithFakeAdb(
                scriptName = "run-bench.sh",
                fakeAdbScript = viewerDuringMute,
                env = mapOf(
                    "PKG" to "com.velvet.tv",
                    "FIXTURE_ID" to "sample_f",
                    "SOURCE_TYPE" to "direct_http",
                    "STREAM_URL" to trickyUrl,
                ),
            )
            assertEquals("Muted:$reportedMute -> $preflightTakeoverOut", 1, preflightTakeoverCode)
            assertFalse(
                "viewer opened during mute check (Muted:$reportedMute) must not be muted, force-stopped, or replaced",
                File(preflightTakeoverTmp, "mutations.txt").exists(),
            )
        }

        // SOURCE_TYPE=direct_http without STREAM_URL must fail with exit 2 even if stale INFO_HASH/SERVER_URL are exported.
        val (mismatchSrcCode, mismatchSrcOut, mismatchSrcTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = recordAdb,
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "SERVER_URL" to "http://192.0.2.10:11470",
                "INFO_HASH" to "0123456789abcdef0123456789abcdef01234567",
            ),
        )
        assertEquals(mismatchSrcOut, 2, mismatchSrcCode)
        assertFalse("mismatched SOURCE_TYPE inputs must not invoke adb", File(mismatchSrcTmp, "adb_called.txt").exists())

        // Whitespace-only required source values must be rejected before ADB for both direct_http and remote_torrent.
        val blankSourceCases = listOf(
            mapOf("SOURCE_TYPE" to "direct_http", "STREAM_URL" to "   \t  "),
            mapOf("SOURCE_TYPE" to "remote_torrent", "INFO_HASH" to "   ", "SERVER_URL" to "http://192.0.2.10:11470"),
            mapOf("SOURCE_TYPE" to "remote_torrent", "INFO_HASH" to "0123456789abcdef0123456789abcdef01234567", "SERVER_URL" to "   "),
        )
        for (caseEnv in blankSourceCases) {
            val (blankCode, blankOut, blankTmp) = runWithFakeAdb(
                scriptName = "run-bench.sh",
                fakeAdbScript = recordAdb,
                env = mapOf("PKG" to "com.velvet.tv", "FIXTURE_ID" to "sample_f") + caseEnv,
            )
            assertEquals("blank source value must exit 2: $blankOut", 2, blankCode)
            assertFalse("blank source value must not invoke adb", File(blankTmp, "adb_called.txt").exists())
        }

        // Default com.velvet.tv.debug target must also enforce foreground ownership before screencap or force-stop.
        val outDirDebugTakeover = Files.createTempDirectory("velvet-out-debug-takeover").toFile().also(tempDirs::add)
        val (debugTakeoverCode, debugTakeoverOut, debugTakeoverTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, postLaunchFocus = "com.velvet.tv/com.velvet.tv.app.MainActivity"),
            env = mapOf(
                "PKG" to "com.velvet.tv.debug",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirDebugTakeover.path,
                "CAPTURE_POST_WINDOW_PNG" to "1",
            ),
        )
        assertEquals(debugTakeoverOut, 4, debugTakeoverCode)
        assertFalse("debug takeover must not invoke screencap", File(debugTakeoverTmp, "screencap_called.txt").exists())
        assertFalse("debug takeover must not save PNG", File(outDirDebugTakeover, "sample_f_post_window.png").exists())
        assertFalse("debug takeover must not save telemetry JSON", File(outDirDebugTakeover, "sample_f_telemetry.json").exists())
        assertFalse("debug takeover must not force-stop", File(debugTakeoverTmp, "post_launch_force_stops.txt").exists())

        // PKG=com.velvet.tv with viewer MainActivity override must be rejected before ADB (cannot spoof ownership).
        val (badActCode, badActOut, badActTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = recordAdb,
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "ACTIVITY" to "com.velvet.tv/com.velvet.tv.app.MainActivity",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
            ),
        )
        assertEquals(badActOut, 2, badActCode)
        assertFalse("disallowed ACTIVITY override must not invoke adb", File(badActTmp, "adb_called.txt").exists())

        // Valid shorthand ACTIVITY=com.velvet.tv/.app.BenchmarkActivity normalizes and succeeds when Android prints full focus.
        val outDirShorthand = Files.createTempDirectory("velvet-out-shorthand").toFile().also(tempDirs::add)
        val (shortCode, shortOut, _) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, postLaunchFocus = "com.velvet.tv/com.velvet.tv.app.BenchmarkActivity"),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "ACTIVITY" to "com.velvet.tv/.app.BenchmarkActivity",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirShorthand.path,
            ),
        )
        assertEquals(shortOut, 0, shortCode)
        assertTrue("shorthand BenchmarkActivity should save telemetry JSON", File(outDirShorthand, "sample_f_telemetry.json").isFile)

        // Successful com.velvet.tv.debug run keeps focus on com.velvet.tv.debug/com.velvet.tv.MainActivity and saves JSON.
        val outDirDebugGood = Files.createTempDirectory("velvet-out-debug-good").toFile().also(tempDirs::add)
        val (debugGoodCode, debugGoodOut, debugGoodTmp) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, postLaunchFocus = "com.velvet.tv.debug/com.velvet.tv.MainActivity"),
            env = mapOf(
                "PKG" to "com.velvet.tv.debug",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirDebugGood.path,
            ),
        )
        assertEquals(debugGoodOut, 0, debugGoodCode)
        assertTrue("debug harness pass should save telemetry JSON", File(outDirDebugGood, "sample_f_telemetry.json").isFile)
        assertTrue("debug harness pass should allow cleanup force-stop", File(debugGoodTmp, "post_launch_force_stops.txt").isFile)

        // Android logcat -e matches message bodies only (not tags): ART GC lines tagged com.velvet.tv must still be captured and counted.
        val outDirGc = Files.createTempDirectory("velvet-out-gc").toFile().also(tempDirs::add)
        val gcLine = "12-10 12:00:01.500 I/com.velvet.tv( 1234): Background concurrent copying GC freed 512KB AllocSpace bytes"
        val (gcCode, gcOut, _) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, interferenceLogLines = gcLine),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirGc.path,
            ),
        )
        assertEquals(gcOut, 0, gcCode)
        assertTrue(gcOut, gcOut.contains("velvet_gc=1"))

        // Caller-exported ANDROID_LOG_TAGS='VelvetTelemetry:I *:S' must not suppress SurfaceFlinger interference capture.
        val outDirLogTags = Files.createTempDirectory("velvet-out-logtags").toFile().also(tempDirs::add)
        val screencapLine = "12-10 12:00:01.500 I/SurfaceFlinger(  500): captureDisplay requested"
        val (logTagsCode, logTagsOut, _) = runWithFakeAdb(
            scriptName = "run-bench.sh",
            fakeAdbScript = runBenchStubAdb(validDump, interferenceLogLines = screencapLine),
            env = mapOf(
                "PKG" to "com.velvet.tv",
                "FIXTURE_ID" to "sample_f",
                "SOURCE_TYPE" to "direct_http",
                "STREAM_URL" to trickyUrl,
                "WINDOW_SEC" to "5",
                "TAIL_SEC" to "1",
                "OUT_DIR" to outDirLogTags.path,
                "ANDROID_LOG_TAGS" to "VelvetTelemetry:I *:S",
            ),
        )
        assertEquals(logTagsOut, 3, logTagsCode)
        assertTrue(logTagsOut, logTagsOut.contains("RUN_CONTAMINATED"))
        assertFalse("contaminated run must not save telemetry JSON", File(outDirLogTags, "sample_f_telemetry.json").exists())
    }
}
