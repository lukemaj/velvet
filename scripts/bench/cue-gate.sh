#!/usr/bin/env bash
set -uo pipefail

# Subtitle gate from the app's last SUMMARY line for exactly this fixture id (fixture-lines.sh).
# Usage: cue-gate.sh <log_file> <fixture_id> <subtitles_enabled true|false> <seek_schedule_csv or empty> <window_after_last_seek true|false>
# Subtitles off: nothing to judge. Window after the last seek (or no seeks): at least one visible
# cue inside the scored window. Seeks inside the window: at least one cue before the first seek
# (cuesWindow - cuesAfterSeek >= 1) and at least one after it (cuesAfterSeek >= 1).

LOG="$1"; FIXTURE_ID="$2"; SUBS="${3:-false}"; SEEKS="${4:-}"; AFTER_LAST_SEEK="${5:-false}"
if [[ "$SUBS" != "true" ]]; then
  echo "CUE_GATE skipped (subtitles off)"
  exit 0
fi
# The last SUMMARY for exactly this fixture id (written again after the tail).
SUMMARY="$("$(dirname "$0")/fixture-lines.sh" "$LOG" SUMMARY "$FIXTURE_ID" | tail -n 1 || true)"
field() { echo "$SUMMARY" | sed -nE "s/.* $1=([^ ]+).*/\1/p"; }
WINDOW="$(field cuesWindow)"; AFTER="$(field cuesAfterSeek)"
if [[ ! "$WINDOW" =~ ^[0-9]+$ || ! "$AFTER" =~ ^[0-9]+$ ]]; then
  echo "CUE_GATE FAIL fixture=${FIXTURE_ID}: no parseable cue counts (cuesWindow=${WINDOW:-missing} cuesAfterSeek=${AFTER:-missing})" >&2
  exit 1
fi
if [[ -z "$SEEKS" || "$AFTER_LAST_SEEK" == "true" ]]; then
  if (( WINDOW < 1 )); then
    echo "CUE_GATE FAIL fixture=${FIXTURE_ID}: no visible cue inside the scored window" >&2
    exit 1
  fi
  echo "CUE_GATE PASS fixture=${FIXTURE_ID} cuesWindow=${WINDOW}"
  exit 0
fi
BEFORE=$(( WINDOW - AFTER ))
if (( BEFORE < 1 || AFTER < 1 )); then
  echo "CUE_GATE FAIL fixture=${FIXTURE_ID}: cues before the first seek=${BEFORE}, after it=${AFTER} (each must be >= 1)" >&2
  exit 1
fi
echo "CUE_GATE PASS fixture=${FIXTURE_ID} beforeSeek=${BEFORE} afterSeek=${AFTER}"
