#!/usr/bin/env bash
set -euo pipefail

# Public-safe Milestone 1 TV benchmark runner.
# Supplies all private URLs/hashes exclusively via runtime environment variables (never committed).
#
# Required env:
#   TV_ADB=<host:port>
#   FIXTURE_ID=<sanitized_fixture_id>
#   SOURCE_TYPE=remote_torrent|direct_http
# Optional env:
#   PKG=<package>                  (default com.velvet.tv.debug; set com.velvet.tv for full-app M4 release gate)
#   ACTIVITY=<pkg/activity>        (optional; auto-selected from PKG)
#   SERVER_URL=<http://...>        (required for remote_torrent)
#   INFO_HASH=<hash>               (required for remote_torrent)
#   FILE_IDX=<int>                 (optional; omit for guessFileIdx)
#   SOURCES=<csv>                  (optional tracker/dht sources)
#   SEASON=<int> EPISODE=<int>     (optional seriesInfo)
#   STREAM_URL=<http://...>        (required for direct_http)
#   SUBTITLES_ENABLED=true|false   (default false)
#   SUBTITLE_LANG=<lang>           (optional)
#   WINDOW_SEC=<int>               (default 90)
#   TAIL_SEC=<int>                 (default 10)
#   SEEK_SCHEDULE_SEC=<csv>        (optional)
#   SEEK_TARGETS_SEC=<csv>         (optional)
#   WINDOW_AFTER_LAST_SEEK=true|false
#   SELF_CHECK_INJECT_GAP_MS=<int> (default 0)
#   TARGET_BUFFER_MB=<int>         (default 0 -> formula default)
#   SHOW_HUD=true|false            (default false during clean bench runs)
#   OUT_DIR=<dir>                  (optional local output dir outside git)
#   CAPTURE_POST_WINDOW_PNG=0|1    (optional post-window screencap into OUT_DIR)

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# Log lines match this fixture id as an exact field (pass_a2_r1 never matches pass_a2_r10).
seen() { [[ -n "$("$SCRIPT_DIR/fixture-lines.sh" "$TMP_LOG" "$1" "$FIXTURE_ID")" ]]; }
PKG="${PKG:-com.velvet.tv.debug}"
RAW_ACTIVITY="${ACTIVITY:-}"
case "$PKG" in
  com.velvet.tv)
    case "$RAW_ACTIVITY" in
      ""|com.velvet.tv/com.velvet.tv.app.BenchmarkActivity|com.velvet.tv/.app.BenchmarkActivity)
        ACTIVITY="com.velvet.tv/com.velvet.tv.app.BenchmarkActivity"
        ;;
      *)
        ACTIVITY="__INVALID__"
        ;;
    esac
    ;;
  com.velvet.tv.debug)
    case "$RAW_ACTIVITY" in
      ""|com.velvet.tv.debug/com.velvet.tv.MainActivity|com.velvet.tv.debug/.MainActivity)
        ACTIVITY="com.velvet.tv.debug/com.velvet.tv.MainActivity"
        ;;
      *)
        ACTIVITY="__INVALID__"
        ;;
    esac
    ;;
  *)
    ACTIVITY="__INVALID__"
    ;;
esac
PKG_REGEX="${PKG//./\\.}"

# Quote one argument safely for adb's remote /bin/sh command line (Bash 3.2+ safe; preserves ', &, ?, ;, spaces).
shq() {
  local sq="'"
  local rep="'\\''"
  printf "'%s'" "${1//$sq/$rep}"
}

dumpsys_incomplete() {
  grep -qE 'DUMP TIMEOUT|\*\*\* SERVICE .* EXPIRED \*\*\*|Can'\''t find service:' <<<"$1"
}

# Confirm the selected benchmark harness activity still owns the foreground before touching display, memory, or process state.
# Fail closed if adb fails or dumpsys reports a timeout/missing service even when partial mCurrentFocus output was printed.
bench_owns_foreground() {
  local raw focus expected_re
  if ! raw="$(adb -s "$TV_ADB" shell dumpsys window 2>&1)"; then
    return 1
  fi
  if dumpsys_incomplete "$raw"; then
    return 1
  fi
  focus="$(printf '%s\n' "$raw" | tr -d '\r' | LC_ALL=C awk '/mCurrentFocus=/ { if (!found) { print; found=1 } }')"
  if [[ "$ACTIVITY" == "com.velvet.tv/com.velvet.tv.app.BenchmarkActivity" ]]; then
    expected_re='com\.velvet\.tv/(com\.velvet\.tv)?\.app\.BenchmarkActivity([^[:alnum:]_.$]|$)'
  elif [[ "$ACTIVITY" == "com.velvet.tv.debug/com.velvet.tv.MainActivity" ]]; then
    expected_re='com\.velvet\.tv\.debug/(com\.velvet\.tv\.debug|com\.velvet\.tv)?\.MainActivity([^[:alnum:]_.$]|$)'
  else
    return 1
  fi
  echo "$focus" | grep -qE "$expected_re"
}

is_blank() {
  [[ -z "${1//[[:space:]]/}" ]]
}

# Read Android's STREAM_MUSIC "Muted: true|false" state from dumpsys audio (empty if unreadable, timed out, or adb fails).
# Capture raw dumpsys first so adb errors, timeouts, and large dumps can never trigger SIGPIPE or trust partial output.
music_muted_state() {
  local raw out
  if ! raw="$(adb -s "$TV_ADB" shell dumpsys audio 2>&1)"; then
    return 0
  fi
  if dumpsys_incomplete "$raw"; then
    return 0
  fi
  out="$(printf '%s\n' "$raw" | tr -d '\r' | LC_ALL=C awk '
    /^- STREAM_MUSIC:/ { if (!found) in_music=1; next }
    in_music && /^- / { in_music=0; next }
    in_music && /^[[:space:]]*Muted:[[:space:]]*(true|false)[[:space:]]*$/ {
      sub(/^[[:space:]]*Muted:[[:space:]]*/, "")
      sub(/[[:space:]]*$/, "")
      val=$0
      found=1
      in_music=0
    }
    END { if (found) print val }
  ')"
  printf '%s' "$out"
}

# Enforce AGENTS.md TV protocol: confirm STREAM_MUSIC is muted before playback, toggle only on confirmed false,
# and abort if mute cannot be confirmed.
ensure_tv_muted() {
  local state
  state="$(music_muted_state)"
  if [[ "$state" == "true" ]]; then
    return 0
  fi
  if [[ "$state" == "false" ]]; then
    # Re-verify TV is still idle right before sending KEYCODE_VOLUME_MUTE so a viewer is never muted.
    "$SCRIPT_DIR/check-tv-idle.sh"
    adb -s "$TV_ADB" shell input keyevent KEYCODE_VOLUME_MUTE >/dev/null 2>&1 || true
    sleep 1
    state="$(music_muted_state)"
    if [[ "$state" == "true" ]]; then
      return 0
    fi
    echo "ERROR: STREAM_MUSIC could not be confirmed muted after toggle (state=${state:-unreadable}); refusing to start playback." >&2
    return 1
  fi
  echo "ERROR: STREAM_MUSIC mute state unreadable; refusing to toggle blindly or start playback." >&2
  return 1
}

: "${FIXTURE_ID:?FIXTURE_ID is required}"

# Validate FIXTURE_ID against TelemetryRedactor.sanitizeFixtureId without printing rejected input (may be private).
if [[ ! "$FIXTURE_ID" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ ]] \
  || [[ "$FIXTURE_ID" == *".."* ]] \
  || printf '%s\n' "$FIXTURE_ID" | LC_ALL=C grep -qiE '(^|[^0-9a-f])[0-9a-f]{40}([^0-9a-f]|$)' \
  || printf '%s\n' "$FIXTURE_ID" | LC_ALL=C grep -qE '(^|[^0-9])([0-9]{1,3}\.){3}[0-9]{1,3}([^0-9]|$)' \
  || printf '%s\n' "$FIXTURE_ID" | LC_ALL=C grep -qiE '(^|[^a-z0-9-])(localhost|[a-z0-9-]+(\.[a-z0-9-]+)*\.(local|lan|home|arpa|internal|localdomain))([^a-z0-9-]|$)'; then
  echo "ERROR: invalid FIXTURE_ID (must be 1-64 chars of [A-Za-z0-9._-], starting alphanumeric, with no '..', IPv4, local hostname, or 40-hex hash)." >&2
  exit 2
fi

# Invalidate any prior attempt's artifacts for this fixture immediately after FIXTURE_ID validation
# so missing required env vars, bad parameters, idle refusals, mute errors, or ADB failures never leave stale evidence behind.
if [[ -n "${OUT_DIR:-}" ]]; then
  mkdir -p "$OUT_DIR"
  rm -f "${OUT_DIR}/${FIXTURE_ID}_telemetry.json" "${OUT_DIR}/${FIXTURE_ID}_post_window.png" "${OUT_DIR}/${FIXTURE_ID}_velvet.log"
fi

if [[ "$ACTIVITY" == "__INVALID__" ]]; then
  echo "ERROR: unsupported PKG/ACTIVITY benchmark target (allowed: com.velvet.tv/com.velvet.tv.app.BenchmarkActivity or com.velvet.tv.debug/com.velvet.tv.MainActivity)." >&2
  exit 2
fi

: "${TV_ADB:?TV_ADB is required}"
: "${SOURCE_TYPE:?SOURCE_TYPE is required}"

case "$SOURCE_TYPE" in
  direct_http)
    if is_blank "${STREAM_URL:-}"; then
      echo "ERROR: STREAM_URL is required when SOURCE_TYPE=direct_http." >&2
      exit 2
    fi
    ;;
  remote_torrent)
    if is_blank "${INFO_HASH:-}" || is_blank "${SERVER_URL:-}"; then
      echo "ERROR: INFO_HASH and SERVER_URL are required when SOURCE_TYPE=remote_torrent." >&2
      exit 2
    fi
    ;;
  *)
    echo "ERROR: invalid SOURCE_TYPE (expected direct_http or remote_torrent)." >&2
    exit 2
    ;;
esac

WINDOW_SEC="${WINDOW_SEC:-90}"
TAIL_SEC="${TAIL_SEC:-10}"
if [[ ! "$WINDOW_SEC" =~ ^(0|[1-9][0-9]*)$ || ! "$TAIL_SEC" =~ ^(0|[1-9][0-9]*)$ ]]; then
  echo "ERROR: WINDOW_SEC and TAIL_SEC must be non-negative base-10 integers." >&2
  exit 2
fi
SUBTITLES_ENABLED="${SUBTITLES_ENABLED:-false}"
WINDOW_AFTER_LAST_SEEK="${WINDOW_AFTER_LAST_SEEK:-false}"
SELF_CHECK_INJECT_GAP_MS="${SELF_CHECK_INJECT_GAP_MS:-0}"
TARGET_BUFFER_MB="${TARGET_BUFFER_MB:-0}"
SHOW_HUD="${SHOW_HUD:-false}"
TIMEOUT_SEC="$((WINDOW_SEC + TAIL_SEC + 180))"

"$SCRIPT_DIR/check-tv-idle.sh"

ensure_tv_muted

# Re-verify TV is still idle after mute check so a viewer who opened ordinary Velvet during preflight is never force-stopped.
"$SCRIPT_DIR/check-tv-idle.sh"

TMP_LOG="$(mktemp)"
TMP_INT_LOG="$(mktemp)"
TMP_PNG=""
LOG_PID=""
INT_PID=""
cleanup() {
  [[ -n "$LOG_PID" ]] && kill "$LOG_PID" 2>/dev/null || true
  [[ -n "$INT_PID" ]] && kill "$INT_PID" 2>/dev/null || true
  rm -f "$TMP_LOG" "$TMP_INT_LOG" ${TMP_PNG:+"$TMP_PNG"}
}
trap cleanup EXIT

adb -s "$TV_ADB" shell am force-stop "$PKG" || true
adb -s "$TV_ADB" logcat -c

# Stream key tags so noisy system logs cannot rotate out Velvet or HDR/Dolby events on long runs.
adb -s "$TV_ADB" logcat -v time VelvetTelemetry:I DolbyModule:D PictureManager2:D DispService:I THAL_Video:I '*:S' > "$TMP_LOG" 2>/dev/null &
LOG_PID=$!

# Stream interference and GC lines via single-process native logcat -e (matches message body only; check-interference.sh counts GC by tag).
# Pass explicit '*:V' and unset ANDROID_LOG_TAGS so a caller-exported filter cannot hide interference lines.
env -u ANDROID_LOG_TAGS adb -s "$TV_ADB" logcat -v time -e 'screencap|captureDisplay|captureLayers|no present fence|(Background|Concurrent|Alloc|Explicit).*GC' '*:V' > "$TMP_INT_LOG" 2>/dev/null &
INT_PID=$!

AM_ARGS=(am start -W -n "$ACTIVITY"
  --es fixture_id "$FIXTURE_ID"
  --es content_key "$FIXTURE_ID"
  --es source_type "$SOURCE_TYPE"
  --ez subtitles_enabled "$SUBTITLES_ENABLED"
  --ei window_sec "$WINDOW_SEC"
  --ei tail_sec "$TAIL_SEC"
  --ez window_after_last_seek "$WINDOW_AFTER_LAST_SEEK"
  --ei self_check_inject_gap_ms "$SELF_CHECK_INJECT_GAP_MS"
  --ei target_buffer_mb "$TARGET_BUFFER_MB"
  --ez show_hud "$SHOW_HUD"
  --ez resume_from_saved false
  --ez telemetry_enabled true
)
[[ "$PKG" == "com.velvet.tv" ]] && AM_ARGS+=(--ez velvet.bench true)

if [[ "$SOURCE_TYPE" == "remote_torrent" ]]; then
  AM_ARGS+=(--es server_url "$SERVER_URL" --es info_hash "$INFO_HASH")
  [[ -n "${FILE_IDX:-}" ]] && AM_ARGS+=(--ei file_idx "$FILE_IDX")
  [[ -n "${SOURCES:-}" ]] && AM_ARGS+=(--es sources "$SOURCES")
  [[ -n "${SEASON:-}" ]] && AM_ARGS+=(--ei season "$SEASON")
  [[ -n "${EPISODE:-}" ]] && AM_ARGS+=(--ei episode "$EPISODE")
else
  AM_ARGS+=(--es stream_url "$STREAM_URL")
fi
[[ -n "${SUBTITLE_LANG:-}" ]] && AM_ARGS+=(--es subtitle_lang "$SUBTITLE_LANG")
[[ -n "${PREFERRED_AUDIO_MIME:-}" ]] && AM_ARGS+=(--es preferred_audio_mime "$PREFERRED_AUDIO_MIME")
[[ -n "${SEEK_SCHEDULE_SEC:-}" ]] && AM_ARGS+=(--es seek_schedule_sec "$SEEK_SCHEDULE_SEC")
[[ -n "${SEEK_TARGETS_SEC:-}" ]] && AM_ARGS+=(--es seek_targets_sec "$SEEK_TARGETS_SEC")

REMOTE_AM_CMD=""
for arg in "${AM_ARGS[@]}"; do
  REMOTE_AM_CMD+="$(shq "$arg") "
done

echo "LAUNCHING fixture=${FIXTURE_ID} pkg=${PKG} window=${WINDOW_SEC}s tail=${TAIL_SEC}s subs=${SUBTITLES_ENABLED}"
adb -s "$TV_ADB" shell "$REMOTE_AM_CMD" >/dev/null

START_TS="$(date +%s)"
WINDOW_CLOSED_SEEN=0
BENCH_DONE_SEEN=0
SF_SUMMARY=""
AUDIO_HAL_SUMMARY=""
MEDIA_METRICS_SUMMARY=""
INTERFERENCE_REPORT=""
INTERFERENCE_CHECKED=0
CONTAMINATED=0
OWNERSHIP_LOST=0

while true; do
  NOW_TS="$(date +%s)"
  ELAPSED="$((NOW_TS - START_TS))"
  if [[ "$ELAPSED" -ge "$TIMEOUT_SEC" ]]; then
    echo "TIMEOUT waiting for fixture=${FIXTURE_ID} after ${ELAPSED}s" >&2
    break
  fi

  if [[ "$WINDOW_CLOSED_SEEN" -eq 0 ]] && seen WINDOW_CLOSED; then
    WINDOW_CLOSED_SEEN=1
    echo "WINDOW_CLOSED observed at +${ELAPSED}s; checking interference and running post-window tail checks."

    # Stop interference stream BEFORE our own post-window dumps/captures so we never self-contaminate.
    # Require the recorder to still be alive at WINDOW_CLOSED so an early logcat exit cannot pass as zero interference.
    if [[ -n "$INT_PID" ]] && kill -0 "$INT_PID" 2>/dev/null; then
      kill "$INT_PID" 2>/dev/null || true
      wait "$INT_PID" 2>/dev/null || true
      INT_PID=""
      CONTAMINATED=0
      INTERFERENCE_REPORT="$("$SCRIPT_DIR/check-interference.sh" "$TMP_INT_LOG" 2>&1)" || CONTAMINATED=1
      INTERFERENCE_CHECKED=1
    else
      [[ -n "$INT_PID" ]] && wait "$INT_PID" 2>/dev/null || true
      INT_PID=""
      INTERFERENCE_CHECKED=0
      echo "INTERFERENCE_UNCHECKED fixture=${FIXTURE_ID}: interference logcat stream exited before WINDOW_CLOSED." >&2
    fi

    if ! bench_owns_foreground; then
      OWNERSHIP_LOST=1
      echo "OWNERSHIP_LOST fixture=${FIXTURE_ID}: BenchmarkActivity lost focus before tail capture; aborting collection." >&2
      break
    fi

    SF_SUMMARY="$(adb -s "$TV_ADB" shell 'dumpsys SurfaceFlinger' 2>/dev/null | LC_ALL=C awk -v pkg="$PKG" 'index($0, "SurfaceView[" pkg "/") > 0 && index($0, "(BLAST)") > 0 {p=25} p>0{print;p--}' | LC_ALL=C grep -E 'SurfaceView|dataspace|hdr|composition|geomBufferSize' | head -n 12 || true)"
    # Secondary drop cross-check required by the spec; post-window only, never inside the scored window.
    MEDIA_METRICS_SUMMARY="$(adb -s "$TV_ADB" shell 'dumpsys media.metrics' 2>/dev/null | LC_ALL=C grep -E 'android.media.mediacodec\.(frames-rendered|frames-dropped|codec|mime)' | tail -n 8 || true)"
    AUDIO_HAL_SUMMARY="$(adb -s "$TV_ADB" shell 'dumpsys media.audio_flinger' 2>/dev/null | LC_ALL=C awk '/^Output thread/{p=25} p>0{print;p--}' | LC_ALL=C grep -iE 'Output thread|HAL format|Processing format|Standby:|underrun|xrun|Frames written' | head -n 25 || true)"

    if [[ -n "${OUT_DIR:-}" && "${CAPTURE_POST_WINDOW_PNG:-0}" == "1" ]]; then
      if bench_owns_foreground; then
        TMP_PNG="$(mktemp)"
        if ! adb -s "$TV_ADB" exec-out screencap -p > "$TMP_PNG"; then
          rm -f "$TMP_PNG"
          TMP_PNG=""
        elif ! bench_owns_foreground; then
          rm -f "$TMP_PNG"
          TMP_PNG=""
          OWNERSHIP_LOST=1
          echo "OWNERSHIP_LOST fixture=${FIXTURE_ID}: BenchmarkActivity lost focus during screencap; discarding capture." >&2
          break
        fi
      else
        OWNERSHIP_LOST=1
        echo "OWNERSHIP_LOST fixture=${FIXTURE_ID}: BenchmarkActivity lost focus before screencap; skipping capture." >&2
        break
      fi
    fi
  fi

  if seen BENCH_COMPLETE; then
    if [[ "$WINDOW_CLOSED_SEEN" -eq 0 ]] && seen WINDOW_CLOSED; then
      continue
    fi
    BENCH_DONE_SEEN=1
    break
  fi
  if seen BENCH_INCOMPLETE; then
    echo "BENCH_INCOMPLETE: scored window ended before its configured duration (fixture=${FIXTURE_ID})." >&2
    break
  fi
  if seen PLAYER_ERROR; then
    echo "PLAYER_ERROR observed for fixture=${FIXTURE_ID}" >&2
    break
  fi
  sleep 2
done

MEMINFO_LINE=""
CPU_LINE=""
TELEMETRY_FETCH_OK=0
TELEMETRY_JSON=""
if [[ "$OWNERSHIP_LOST" -eq 0 ]] && ! bench_owns_foreground; then
  OWNERSHIP_LOST=1
  echo "OWNERSHIP_LOST fixture=${FIXTURE_ID}: BenchmarkActivity is no longer focused; skipping meminfo, telemetry dump, and force-stop." >&2
fi

if [[ "$OWNERSHIP_LOST" -eq 0 ]]; then
  # Single end-of-run dumpsys meminfo call only (never mid-run, and never if a viewer took over).
  MEMINFO_LINE="$(adb -s "$TV_ADB" shell "dumpsys meminfo $(shq "$PKG")" 2>/dev/null | grep -E 'TOTAL PSS:|TOTAL:' | head -n 1 || true)"
  CPU_LINE="$(adb -s "$TV_ADB" shell "top -n 1 -b" 2>/dev/null | grep -E "(^|[[:space:]])${PKG_REGEX}(\$|[[:space:]])" | head -n 1 || true)"
  TELEMETRY_FETCH_OK=1
  if [[ "$PKG" == "com.velvet.tv" ]]; then
    if DUMP_RAW="$(adb -s "$TV_ADB" shell "dumpsys activity $(shq "$ACTIVITY") --velvet-telemetry" 2>/dev/null)"; then
      if ! TELEMETRY_JSON="$(printf '%s\n' "$DUMP_RAW" | tr -d '\r' | LC_ALL=C awk '
        /^[[:space:]]*VELVET_TELEMETRY_JSON_BEGIN$/ { seen_begin=1; p=1; next }
        /^[[:space:]]*VELVET_TELEMETRY_JSON_END$/ { if (p) { seen_end=1; p=0 } next }
        p { print }
        END { exit !(seen_begin && seen_end) }
      ')"; then
        TELEMETRY_JSON=""
        TELEMETRY_FETCH_OK=0
      fi
    else
      TELEMETRY_FETCH_OK=0
    fi
  else
    if ! TELEMETRY_JSON="$(adb -s "$TV_ADB" exec-out run-as "$PKG" cat "files/telemetry/${FIXTURE_ID}.json" 2>/dev/null)"; then
      TELEMETRY_JSON=""
      TELEMETRY_FETCH_OK=0
    fi
  fi
  if ! bench_owns_foreground; then
    OWNERSHIP_LOST=1
    echo "OWNERSHIP_LOST fixture=${FIXTURE_ID}: BenchmarkActivity lost focus during end-of-run collection; discarding provisional evidence." >&2
  fi
fi
TELEMETRY_SUMMARY_LINE="$("$SCRIPT_DIR/fixture-lines.sh" "$TMP_LOG" SUMMARY "$FIXTURE_ID" | tail -n 1 || true)"
HDR_SYS_SUMMARY="$(grep -E 'initCommonSignalInfo|currentHdrMode|videoType|commitInfoChange.*oriInFmt|eHdrType|add dolby' "$TMP_LOG" 2>/dev/null | head -n 12 || true)"

TELEMETRY_OK=0
if [[ "$OWNERSHIP_LOST" -eq 0 && "$BENCH_DONE_SEEN" -eq 1 ]]; then
  TELEMETRY_OK=1
  if [[ -z "$TELEMETRY_SUMMARY_LINE" ]]; then
    echo "TELEMETRY_MISSING fixture=${FIXTURE_ID}: SUMMARY log line missing" >&2
    TELEMETRY_OK=0
  fi
  if [[ "$TELEMETRY_FETCH_OK" -ne 1 || -z "$TELEMETRY_JSON" ]] || ! printf '%s\n' "$TELEMETRY_JSON" | python3 -c 'import json, sys; d = json.load(sys.stdin); sys.exit(0 if isinstance(d, dict) and d.get("fixtureId") == sys.argv[1] else 1)' "$FIXTURE_ID" 2>/dev/null; then
    echo "TELEMETRY_MISSING fixture=${FIXTURE_ID}: redacted telemetry JSON missing, truncated, invalid, or fixtureId mismatch" >&2
    TELEMETRY_OK=0
  fi
fi

echo "=== LOCAL RESULT (not sanitized; aggregate before publishing): ${FIXTURE_ID} ==="
echo "MEMINFO: ${MEMINFO_LINE}"
echo "CPU_TAIL: ${CPU_LINE}"
echo "${INTERFERENCE_REPORT}"
echo "SUMMARY_LINE: ${TELEMETRY_SUMMARY_LINE}"
CUE_OK=1
"$SCRIPT_DIR/cue-gate.sh" "$TMP_LOG" "$FIXTURE_ID" "$SUBTITLES_ENABLED" "${SEEK_SCHEDULE_SEC:-}" "$WINDOW_AFTER_LAST_SEEK" || CUE_OK=0
echo "TELEMETRY_JSON:"
echo "$TELEMETRY_JSON"
echo "HDR_SYSTEMUI_SUMMARY:"
echo "$HDR_SYS_SUMMARY"
echo "AUDIO_HAL_TAIL:"
echo "$AUDIO_HAL_SUMMARY"
echo "SURFACEFLINGER_TAIL:"
echo "$SF_SUMMARY"
echo "MEDIA_METRICS_TAIL:"
echo "${MEDIA_METRICS_SUMMARY:-}"

if [[ "$OWNERSHIP_LOST" -eq 0 ]] && bench_owns_foreground; then
  adb -s "$TV_ADB" shell am force-stop "$PKG" || true
else
  OWNERSHIP_LOST=1
  echo "SKIP_FORCE_STOP pkg=${PKG}: benchmark harness is no longer focused; preserving viewer session." >&2
fi

if [[ -n "${OUT_DIR:-}" ]]; then
  mkdir -p "$OUT_DIR"
  # Clear any prior attempt's artifacts for this fixture id so a failed retry never leaves mixed evidence.
  rm -f "${OUT_DIR}/${FIXTURE_ID}_telemetry.json" "${OUT_DIR}/${FIXTURE_ID}_post_window.png"
  if [[ "$OWNERSHIP_LOST" -eq 0 && "$CONTAMINATED" -eq 0 && "$WINDOW_CLOSED_SEEN" -eq 1 && "$INTERFERENCE_CHECKED" -eq 1 && "$BENCH_DONE_SEEN" -eq 1 && "$TELEMETRY_OK" -eq 1 && -n "$TELEMETRY_JSON" ]]; then
    printf '%s\n' "$TELEMETRY_JSON" > "${OUT_DIR}/${FIXTURE_ID}_telemetry.json"
  fi
  if [[ "$OWNERSHIP_LOST" -eq 0 && "$CONTAMINATED" -eq 0 && "$WINDOW_CLOSED_SEEN" -eq 1 && "$INTERFERENCE_CHECKED" -eq 1 && -n "$TMP_PNG" && -f "$TMP_PNG" ]]; then
    mv "$TMP_PNG" "${OUT_DIR}/${FIXTURE_ID}_post_window.png"
    TMP_PNG=""
  fi
  # Local-only diagnostic copy of the app's own (redacted) telemetry lines.
  grep "VelvetTelemetry" "$TMP_LOG" > "${OUT_DIR}/${FIXTURE_ID}_velvet.log" 2>/dev/null || true
fi

if [[ "$OWNERSHIP_LOST" -eq 1 ]]; then
  echo "RUN_INTERRUPTED fixture=${FIXTURE_ID}: viewer took over or focus lost; evidence skipped." >&2
  exit 4
fi
if [[ "$CONTAMINATED" -eq 1 ]]; then
  echo "RUN_CONTAMINATED fixture=${FIXTURE_ID}: record and repeat this run." >&2
  exit 3
fi
if [[ "$WINDOW_CLOSED_SEEN" -ne 1 || "$INTERFERENCE_CHECKED" -ne 1 ]]; then
  echo "INTERFERENCE_UNCHECKED fixture=${FIXTURE_ID}: scored window interference check did not complete (windowClosed=${WINDOW_CLOSED_SEEN} checked=${INTERFERENCE_CHECKED})." >&2
  exit 1
fi
[[ "$BENCH_DONE_SEEN" -eq 1 && "$CUE_OK" -eq 1 && "$TELEMETRY_OK" -eq 1 ]]
