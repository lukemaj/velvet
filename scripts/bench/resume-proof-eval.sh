#!/usr/bin/env bash
set -uo pipefail

# Evaluates a process-death relaunch from the app's own log lines (logcat -v monotonic).
# Usage: resume-proof-eval.sh <relaunch_log_file> <fixture_id> <saved_position_ms> <old_pid> <new_pid>
# Gates: the relaunched app runs as one new process (new PID non-empty, numeric, different from the
# killed one); the app observed HTTP 404/410 on the expired URL; the position shown when video first
# became visible is within +-3 s of the saved Room position; relaunch -> first visible video <= 10 s
# (gate set to 10 s on Issue #2, 2026-12-09; it was 3 s).
# Numbers must use '.' as the decimal separator (telemetry is formatted with Locale.ROOT).

LOG="$1"; FIXTURE_ID="$2"; SAVED_MS="${3:-}"; OLD_PID="${4:-}"; NEW_PID="${5:-}"
FAIL=0
RESUME_GATE_MS=10000
fail() { echo "FAIL: $*" >&2; FAIL=1; }
is_uint() { [[ "$1" =~ ^[0-9]+$ ]]; }
is_decimal() { [[ "$1" =~ ^[0-9]+\.[0-9]+$ ]]; }
# Exact fixture-id field matching (a "-retry" or prefixed fixture never satisfies this one).
lines() { "$(dirname "$0")/fixture-lines.sh" "$LOG" "$1" "$2"; }

echo "RELAUNCH_PID old_pid=${OLD_PID:-none} new_pid=${NEW_PID:-none}"
if ! is_uint "$OLD_PID" || ! is_uint "$NEW_PID"; then
  fail "old or new PID missing or not a single number (no relaunched process to judge)."
elif [[ "$NEW_PID" == "$OLD_PID" ]]; then
  fail "the relaunched process has the killed PID."
fi

if [[ -z "$(lines EXPIRED_URL_HTTP_404 "${FIXTURE_ID}_relaunch")$(lines EXPIRED_URL_HTTP_410 "${FIXTURE_ID}_relaunch")" ]]; then
  fail "app did not report an HTTP 404/410 on the expired URL."
fi

VISIBLE_LINE="$(lines VIDEO_VISIBLE "${FIXTURE_ID}_relaunch" | tail -n 1 || true)"
if [[ -z "$VISIBLE_LINE" ]]; then
  fail "no VIDEO_VISIBLE line for the relaunch."
fi
RESUME_POS_MS="$(echo "$VISIBLE_LINE" | sed -nE 's/.* positionMs=([^ ]+).*/\1/p')"
T_VISIBLE="$(echo "$VISIBLE_LINE" | sed -nE 's/.* visibleMonoS=([^ ]+).*/\1/p')"
T_START="$(lines RELAUNCH_START "$FIXTURE_ID" | tail -n 1 | awk '{print $1}' || true)"

echo "RESUME_POSITION saved_ms=${SAVED_MS:-none} observed_ms=${RESUME_POS_MS:-none}"
if ! is_uint "${SAVED_MS:-}" || ! is_uint "${RESUME_POS_MS:-}" || (( RESUME_POS_MS <= 0 )); then
  fail "missing or unparseable saved/observed position."
elif (( RESUME_POS_MS - SAVED_MS > 3000 || SAVED_MS - RESUME_POS_MS > 3000 )); then
  fail "observed position differs from the saved position by more than 3 s."
fi

if ! is_decimal "${T_START:-}" || ! is_decimal "${T_VISIBLE:-}"; then
  echo "RESUME_TIME relaunch_to_visible_video_ms=unparseable start=${T_START:-none} visible=${T_VISIBLE:-none}"
  fail "unparseable relaunch or visible timestamp (expected digits.digits)."
else
  RESUME_MS="$(LC_ALL=C awk -v s="$T_START" -v v="$T_VISIBLE" 'BEGIN { printf "%d", (v - s) * 1000 + 0.5 }')"
  echo "RESUME_TIME relaunch_to_visible_video_ms=${RESUME_MS} gate_ms=${RESUME_GATE_MS}"
  if (( RESUME_MS < 0 || RESUME_MS > RESUME_GATE_MS )); then
    fail "resume took longer than $(( RESUME_GATE_MS / 1000 )) s."
  fi
fi

exit "$FAIL"
