#!/usr/bin/env bash
set -uo pipefail

# Subtitle gate from the app's SUMMARY line.
# Usage: cue-gate.sh "<SUMMARY line>" <subtitles_enabled true|false> <seek_schedule_csv or empty>
# Subtitles off: nothing to judge. Subtitles on with seeks: at least one visible cue inside the
# scored window after its first seek (subtitles must survive seeking). Subtitles on without
# seeks: at least one visible cue inside the scored window.

SUMMARY="$1"; SUBS="${2:-false}"; SEEKS="${3:-}"
if [[ "$SUBS" != "true" ]]; then
  echo "CUE_GATE skipped (subtitles off)"
  exit 0
fi
if [[ -n "$SEEKS" ]]; then key=cuesAfterSeek; else key=cuesWindow; fi
value="$(echo "$SUMMARY" | sed -nE "s/.* ${key}=([^ ]+).*/\1/p")"
if [[ ! "$value" =~ ^[0-9]+$ ]]; then
  echo "CUE_GATE FAIL ${key}=${value:-missing} (unparseable)" >&2
  exit 1
fi
if (( value == 0 )); then
  echo "CUE_GATE FAIL ${key}=0: no visible subtitle cue where one is required" >&2
  exit 1
fi
echo "CUE_GATE PASS ${key}=${value}"
