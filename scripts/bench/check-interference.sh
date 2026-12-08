#!/usr/bin/env bash
set -euo pipefail

# Checks logcat for external screencap or excessive polling interference during a benchmark run.
# Usage: TV_ADB=<host:port> ./scripts/bench/check-interference.sh [since_timestamp]

if [[ -z "${TV_ADB:-}" ]]; then
  echo "ERROR: TV_ADB environment variable is required." >&2
  exit 2
fi

LOG_DUMP="$(adb -s "$TV_ADB" logcat -d -v time 2>/dev/null || true)"

SCREENCAP_HITS="$(echo "$LOG_DUMP" | grep -iE 'screencap|captureDisplay|SurfaceFlinger.*captureLayers|no present fence' | wc -l | tr -d ' ')"
SYSTEM_GC_HITS="$(echo "$LOG_DUMP" | grep -E 'system_server.*(Background concurrent|Explicit concurrent|Alloc concurrent).*GC' | wc -l | tr -d ' ')"
APP_BG_GC_HITS="$(echo "$LOG_DUMP" | grep -E 'com\.velvet\.tv.*(Background|Concurrent|Alloc|Explicit).*GC' | wc -l | tr -d ' ')"

echo "INTERFERENCE screencap_hits=${SCREENCAP_HITS} system_server_gc=${SYSTEM_GC_HITS} velvet_gc=${APP_BG_GC_HITS}"

if [[ "$SCREENCAP_HITS" -gt 0 ]]; then
  echo "CONTAMINATED: External screencap or capture interference detected (${SCREENCAP_HITS} hits)." >&2
  exit 1
fi
exit 0
