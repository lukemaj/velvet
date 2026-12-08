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

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PKG="com.velvet.tv.debug"
ACTIVITY="com.velvet.tv.debug/com.velvet.tv.MainActivity"

: "${TV_ADB:?TV_ADB is required}"
: "${FIXTURE_ID:?FIXTURE_ID is required}"
: "${SOURCE_TYPE:?SOURCE_TYPE is required}"

WINDOW_SEC="${WINDOW_SEC:-90}"
TAIL_SEC="${TAIL_SEC:-10}"
SUBTITLES_ENABLED="${SUBTITLES_ENABLED:-false}"
WINDOW_AFTER_LAST_SEEK="${WINDOW_AFTER_LAST_SEEK:-false}"
SELF_CHECK_INJECT_GAP_MS="${SELF_CHECK_INJECT_GAP_MS:-0}"
TARGET_BUFFER_MB="${TARGET_BUFFER_MB:-0}"
SHOW_HUD="${SHOW_HUD:-false}"
TIMEOUT_SEC="$((WINDOW_SEC + TAIL_SEC + 90))"

"$SCRIPT_DIR/check-tv-idle.sh"

adb -s "$TV_ADB" shell am force-stop "$PKG" || true
adb -s "$TV_ADB" logcat -c

CMD=(adb -s "$TV_ADB" shell am start -W -n "$ACTIVITY"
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

[[ -n "${SERVER_URL:-}" ]] && CMD+=(--es server_url "$SERVER_URL")
[[ -n "${INFO_HASH:-}" ]] && CMD+=(--es info_hash "$INFO_HASH")
[[ -n "${FILE_IDX:-}" ]] && CMD+=(--ei file_idx "$FILE_IDX")
[[ -n "${SOURCES:-}" ]] && CMD+=(--es sources "$SOURCES")
[[ -n "${SEASON:-}" ]] && CMD+=(--ei season "$SEASON")
[[ -n "${EPISODE:-}" ]] && CMD+=(--ei episode "$EPISODE")
[[ -n "${STREAM_URL:-}" ]] && CMD+=(--es stream_url "$STREAM_URL")
[[ -n "${SUBTITLE_LANG:-}" ]] && CMD+=(--es subtitle_lang "$SUBTITLE_LANG")
[[ -n "${PREFERRED_AUDIO_MIME:-}" ]] && CMD+=(--es preferred_audio_mime "$PREFERRED_AUDIO_MIME")
[[ -n "${SEEK_SCHEDULE_SEC:-}" ]] && CMD+=(--es seek_schedule_sec "$SEEK_SCHEDULE_SEC")
[[ -n "${SEEK_TARGETS_SEC:-}" ]] && CMD+=(--es seek_targets_sec "$SEEK_TARGETS_SEC")

echo "LAUNCHING fixture=${FIXTURE_ID} window=${WINDOW_SEC}s tail=${TAIL_SEC}s subs=${SUBTITLES_ENABLED}"
"${CMD[@]}" >/dev/null

START_TS="$(date +%s)"
WINDOW_CLOSED_SEEN=0
BENCH_DONE_SEEN=0
SF_SUMMARY=""
AUDIO_HAL_SUMMARY=""

# Poll logcat lightly (no dumpsys during scored window!).
while true; do
  NOW_TS="$(date +%s)"
  ELAPSED="$((NOW_TS - START_TS))"
  if [[ "$ELAPSED" -ge "$TIMEOUT_SEC" ]]; then
    echo "TIMEOUT waiting for fixture=${FIXTURE_ID} after ${ELAPSED}s" >&2
    break
  fi

  LOGS="$(adb -s "$TV_ADB" logcat -d -s VelvetTelemetry:I 2>/dev/null || true)"
  if [[ "$WINDOW_CLOSED_SEEN" -eq 0 ]] && echo "$LOGS" | grep -q "WINDOW_CLOSED fixture=${FIXTURE_ID}"; then
    WINDOW_CLOSED_SEEN=1
    echo "WINDOW_CLOSED observed at +${ELAPSED}s; running post-window tail checks."

    # Check interference BEFORE our own post-window dumps/captures.
    "$SCRIPT_DIR/check-interference.sh" || echo "WARNING: Run contaminated by external interference; must repeat."

    # Post-window tail checks (safe after scored window closes).
    SF_SUMMARY="$(adb -s "$TV_ADB" shell 'dumpsys SurfaceFlinger' 2>/dev/null | grep -iE 'dataspace|hdr|dolby|MTK_DTV|SurfaceView' | head -n 30 || true)"
    AUDIO_HAL_SUMMARY="$(adb -s "$TV_ADB" shell 'dumpsys media.audio_flinger' 2>/dev/null | grep -iE 'AUDIO_FORMAT_|underrun|xrun|Output thread|HAL format' | head -n 25 || true)"

    if [[ -n "${OUT_DIR:-}" && "${CAPTURE_POST_WINDOW_PNG:-0}" == "1" ]]; then
      mkdir -p "$OUT_DIR"
      adb -s "$TV_ADB" exec-out screencap -p > "${OUT_DIR}/${FIXTURE_ID}_post_window.png" || true
    fi
  fi

  if echo "$LOGS" | grep -q "BENCH_COMPLETE fixture=${FIXTURE_ID}"; then
    BENCH_DONE_SEEN=1
    break
  fi
  if echo "$LOGS" | grep -q "PLAYER_ERROR fixture=${FIXTURE_ID}"; then
    echo "PLAYER_ERROR observed for fixture=${FIXTURE_ID}" >&2
    break
  fi
  sleep 2
done

# Single end-of-run dumpsys meminfo call only (never mid-run).
MEMINFO_LINE="$(adb -s "$TV_ADB" shell "dumpsys meminfo ${PKG}" 2>/dev/null | grep -E 'TOTAL PSS:|TOTAL:' | head -n 1 || true)"
MEDIA_METRICS="$(adb -s "$TV_ADB" shell 'dumpsys media.metrics' 2>/dev/null | grep -E 'codec|frames-dropped|freeze-count' | tail -n 10 || true)"
TELEMETRY_JSON="$(adb -s "$TV_ADB" exec-out run-as "$PKG" cat "files/telemetry/${FIXTURE_ID}.json" 2>/dev/null || true)"

echo "=== SANITIZED RESULT: ${FIXTURE_ID} ==="
echo "MEMINFO: ${MEMINFO_LINE}"
echo "TELEMETRY_JSON:"
echo "$TELEMETRY_JSON"
echo "AUDIO_HAL_TAIL:"
echo "$AUDIO_HAL_SUMMARY"
echo "SURFACEFLINGER_TAIL:"
echo "$SF_SUMMARY"
echo "MEDIA_METRICS_SECONDARY:"
echo "$MEDIA_METRICS"

if [[ -n "${OUT_DIR:-}" ]]; then
  mkdir -p "$OUT_DIR"
  printf '%s\n' "$TELEMETRY_JSON" > "${OUT_DIR}/${FIXTURE_ID}_telemetry.json"
fi

adb -s "$TV_ADB" shell am force-stop "$PKG" || true
[[ "$BENCH_DONE_SEEN" -eq 1 ]]
