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
adb -s "$TV_ADB" logcat -c
RELAUNCH_START_MS="$(python3 -c 'import time; print(int(time.time()*1000))')"
adb -s "$TV_ADB" shell am start -W --activity-clear-task -n "$ACTIVITY" \
  --es fixture_id "${FIXTURE_ID}_relaunch" \
  --es simulate_expired_url "$EXPIRED_URL" \
  --ez telemetry_enabled true >/dev/null

RESUMED=0
for _ in $(seq 1 20); do
  LOGS="$(adb -s "$TV_ADB" logcat -d -s VelvetTelemetry:I 2>/dev/null || true)"
  if echo "$LOGS" | grep -q "FIRST_FRAME fixture=${FIXTURE_ID}_relaunch"; then
    RELAUNCH_END_MS="$(python3 -c 'import time; print(int(time.time()*1000))')"
    RESUME_WALL_MS="$((RELAUNCH_END_MS - RELAUNCH_START_MS))"
    echo "RELAUNCH_RESUMED wall_ms=${RESUME_WALL_MS}"
    echo "$LOGS" | grep -E "PREPARE|EXPIRED_URL|FIRST_FRAME|SUMMARY" || true
    RESUMED=1
    break
  fi
  sleep 0.5
done

NEW_PID="$(adb -s "$TV_ADB" shell pidof "$PKG" 2>/dev/null | tr -d '\r\n' || true)"
echo "RELAUNCH_PID new_pid=${NEW_PID} (old_pid=${OLD_PID})"
adb -s "$TV_ADB" shell am force-stop "$PKG" || true

[[ "$RESUMED" -eq 1 && "$NEW_PID" != "$OLD_PID" ]]
