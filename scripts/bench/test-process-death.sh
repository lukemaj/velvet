#!/usr/bin/env bash
set -euo pipefail

# Public-safe Milestone 1 process-death (am kill) + expired-URL (404/410) resume proof.
# Required env:
#   TV_ADB=<host:port>
#   SERVER_URL=<http://...>
#   INFO_HASH=<hash>
#   FILE_IDX=<int>
# Optional env:
#   FIXTURE_ID=am_kill_resume_test
#   PLAY_BEFORE_KILL_SEC=20

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PKG="com.velvet.tv.debug"
ACTIVITY="com.velvet.tv.debug/com.velvet.tv.MainActivity"

: "${TV_ADB:?TV_ADB is required}"
: "${SERVER_URL:?SERVER_URL is required}"
: "${INFO_HASH:?INFO_HASH is required}"
: "${FILE_IDX:?FILE_IDX is required}"

FIXTURE_ID="${FIXTURE_ID:-am_kill_resume_test}"
PLAY_BEFORE_KILL_SEC="${PLAY_BEFORE_KILL_SEC:-20}"
EXPIRED_URL="${SERVER_URL%/}/expired-stream-probe"

"$SCRIPT_DIR/check-tv-idle.sh"

# Verify the simulated expired URL actually returns HTTP 404 or 410 from the server.
EXPIRED_CODE="$(curl -sS -o /dev/null -w '%{http_code}' --max-time 5 "$EXPIRED_URL" || echo "000")"
echo "EXPIRED_URL_PROBE http_status=${EXPIRED_CODE}"
if [[ "$EXPIRED_CODE" != "404" && "$EXPIRED_CODE" != "410" ]]; then
  echo "ERROR: Simulated expired URL did not return 404/410 (got ${EXPIRED_CODE})." >&2
  exit 1
fi

adb -s "$TV_ADB" shell am force-stop "$PKG" || true
adb -s "$TV_ADB" logcat -c

# 1. Start playback cleanly and let it advance so Room saves resume position.
adb -s "$TV_ADB" shell am start -W -n "$ACTIVITY" \
  --es fixture_id "$FIXTURE_ID" \
  --es content_key "$FIXTURE_ID" \
  --es source_type remote_torrent \
  --es server_url "$SERVER_URL" \
  --es info_hash "$INFO_HASH" \
  --ei file_idx "$FILE_IDX" \
  --ez subtitles_enabled false \
  --ez resume_from_saved false \
  --ez telemetry_enabled true >/dev/null

sleep "$PLAY_BEFORE_KILL_SEC"
OLD_PID="$(adb -s "$TV_ADB" shell pidof "$PKG" 2>/dev/null | tr -d '\r\n' || true)"
echo "PRE_KILL old_pid=${OLD_PID}"
[[ -n "$OLD_PID" ]] || { echo "ERROR: Velvet PID not found before kill." >&2; exit 1; }

# 2. Background the app (triggers onStop -> saves Room resume position) and kill process via am kill.
adb -s "$TV_ADB" shell input keyevent KEYCODE_HOME
sleep 3
adb -s "$TV_ADB" shell am kill "$PKG"
sleep 2

POST_KILL_PID="$(adb -s "$TV_ADB" shell pidof "$PKG" 2>/dev/null | tr -d '\r\n' || true)"
echo "POST_KILL pid=${POST_KILL_PID:-none}"
if [[ "$POST_KILL_PID" == "$OLD_PID" ]]; then
  echo "ERROR: Old PID ${OLD_PID} survived am kill." >&2
  exit 1
fi

# 3. Relaunch with expired prior URL forced; Velvet must hit 404/410, re-resolve fresh URL, and resume from Room.
SAVED_MS="$(adb -s "$TV_ADB" logcat -d -s VelvetTelemetry:I 2>/dev/null | grep -oE "RESUME_SAVED fixture=${FIXTURE_ID} positionMs=[0-9]+" | tail -n 1 | grep -oE '[0-9]+$' || true)"
echo "RESUME_SAVED positionMs=${SAVED_MS:-none}"

# Re-check that nobody started using the TV during the kill step.
"$SCRIPT_DIR/check-tv-idle.sh"

adb -s "$TV_ADB" logcat -c
# Stream the app's lines to a file: during 4K playback the TV's main log buffer wraps within
# seconds, so a later `logcat -d` can no longer see the relaunch, PREPARE or 404 lines.
RELAUNCH_LOG="$(mktemp)"
adb -s "$TV_ADB" logcat -v monotonic -s VelvetTelemetry:I VelvetBench:I > "$RELAUNCH_LOG" 2>/dev/null &
RELAUNCH_LOG_PID=$!
trap 'kill "$RELAUNCH_LOG_PID" 2>/dev/null || true; rm -f "$RELAUNCH_LOG"' EXIT
sleep 1
# Mark the relaunch on the TV's own log clock so the resume time needs no host/TV clock sync.
adb -s "$TV_ADB" shell log -t VelvetBench "RELAUNCH_START fixture=${FIXTURE_ID}"
adb -s "$TV_ADB" shell am start -W --activity-clear-task -n "$ACTIVITY" \
  --es fixture_id "${FIXTURE_ID}_relaunch" \
  --es simulate_expired_url "$EXPIRED_URL" \
  --ez telemetry_enabled true >/dev/null

RESUMED=0
for _ in $(seq 1 40); do
  LOGS="$(cat "$RELAUNCH_LOG" 2>/dev/null || true)"
  if echo "$LOGS" | grep -q "VIDEO_VISIBLE fixture=${FIXTURE_ID}_relaunch"; then
    RESUMED=1
    break
  fi
  sleep 0.5
done

NEW_PID="$(adb -s "$TV_ADB" shell pidof "$PKG" 2>/dev/null | tr -d '\r\n' || true)"
echo "RELAUNCH_PID new_pid=${NEW_PID} (old_pid=${OLD_PID})"
adb -s "$TV_ADB" shell am force-stop "$PKG" || true

FAIL=0
if [[ "$RESUMED" -ne 1 ]]; then
  echo "FAIL: no video was visible within 20 s after relaunch." >&2
  exit 1
fi
echo "$LOGS" | grep -E "RELAUNCH_START|PREPARE|EXPIRED_URL|FIRST_FRAME|VIDEO_REVEALED|VIDEO_VISIBLE|STARTUP_PHASES" || true

# The app itself must have observed the expired URL (HTTP 404/410) and recovered from it.
if ! echo "$LOGS" | grep -qE "EXPIRED_URL_HTTP_(404|410) fixture=${FIXTURE_ID}_relaunch"; then
  echo "FAIL: app did not report an HTTP 404/410 on the expired URL." >&2
  FAIL=1
fi

# The playback position observed when video became visible must match the saved Room position (+-3 s).
RESUME_POS_MS="$(echo "$LOGS" | grep -E "VIDEO_VISIBLE fixture=${FIXTURE_ID}_relaunch" | tail -n 1 | grep -oE 'positionMs=-?[0-9]+' | grep -oE -- '-?[0-9]+$' || echo -1)"
echo "RESUME_POSITION saved_ms=${SAVED_MS:-none} observed_ms=${RESUME_POS_MS}"
if [[ -z "${SAVED_MS:-}" || "$RESUME_POS_MS" -le 0 ]]; then
  echo "FAIL: no saved or observed resume position." >&2
  FAIL=1
elif (( RESUME_POS_MS - SAVED_MS > 3000 || SAVED_MS - RESUME_POS_MS > 3000 )); then
  echo "FAIL: observed position differs from the saved position by more than 3 s." >&2
  FAIL=1
fi

# Time to resumed, visible playback: relaunch marker to the first video frame on screen after the
# reveal (VIDEO_VISIBLE carries that moment on the same monotonic clock as logcat -v monotonic).
T_START="$(echo "$LOGS" | grep "RELAUNCH_START fixture=${FIXTURE_ID}" | tail -n 1 | awk '{print $1}' || true)"
T_REVEAL="$(echo "$LOGS" | grep "VIDEO_VISIBLE fixture=${FIXTURE_ID}_relaunch" | tail -n 1 | grep -oE 'visibleMonoS=[0-9.]+' | cut -d= -f2 || true)"
RESUME_MS="$(python3 -c "print(int(round((float('${T_REVEAL}') - float('${T_START}')) * 1000)))" 2>/dev/null || echo -1)"
echo "RESUME_TIME relaunch_to_visible_video_ms=${RESUME_MS} gate_ms=3000"
if [[ "$RESUME_MS" -lt 0 || "$RESUME_MS" -gt 3000 ]]; then
  echo "FAIL: resume took longer than 3 s (or could not be measured)." >&2
  FAIL=1
fi

[[ "$FAIL" -eq 0 && "$NEW_PID" != "$OLD_PID" ]]
