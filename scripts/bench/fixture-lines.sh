#!/usr/bin/env bash
set -uo pipefail

# Prints the log lines where <EVENT> is followed by the field fixture=<fixture_id>, compared as
# whole fields with plain string equality (no regex, no prefixes: pass_a2_r1 never matches
# pass_a2_r10, pass_a2_r1-retry or pass.a2_r1). Trailing CR (adb logcat) is ignored.
# Usage: fixture-lines.sh <log_file> <EVENT> <fixture_id>

EV="$2" ID="$3" awk '
  BEGIN { ev = ENVIRON["EV"]; want = "fixture=" ENVIRON["ID"] }
  { sub(/\r$/, ""); for (i = 2; i <= NF; i++) if ($(i - 1) == ev && $i == want) { print; next } }
' "$1" 2>/dev/null
