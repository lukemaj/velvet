#!/usr/bin/env bash
set -euo pipefail

# Checks logcat (or a captured log file) for external screencap or excessive polling interference.
# Usage: TV_ADB=<host:port> ./scripts/bench/check-interference.sh [captured_log_file]

LOG_FILE="${1:-}"
if [[ -n "$LOG_FILE" && -f "$LOG_FILE" ]]; then
  LOG_DUMP="$(cat "$LOG_FILE")"
else
  if [[ -z "${TV_ADB:-}" ]]; then
    echo "ERROR: TV_ADB environment variable is required when no log file is given." >&2
    exit 2
  fi
  LOG_DUMP="$(env -u ANDROID_LOG_TAGS adb -s "$TV_ADB" logcat -d -v time '*:V' 2>/dev/null || true)"
fi

SCREENCAP_MATCHES="$(printf '%s\n' "$LOG_DUMP" | grep -iE 'screencap|captureDisplay|SurfaceFlinger.*captureLayers' || true)"
SCREENCAP_HITS="$(printf '%s\n' "$SCREENCAP_MATCHES" | sed '/^$/d' | wc -l | tr -d ' ')"
FENCE_MATCHES="$(printf '%s\n' "$LOG_DUMP" | grep -iE 'no present fence' || true)"
FENCE_HITS="$(printf '%s\n' "$FENCE_MATCHES" | sed '/^$/d' | wc -l | tr -d ' ')"
SYSTEM_GC_HITS="$( (printf '%s\n' "$LOG_DUMP" | grep -E 'system_server.*(Background|Explicit|Alloc).*GC' || true) | sed '/^$/d' | wc -l | tr -d ' ')"
APP_BG_GC_HITS="$( (printf '%s\n' "$LOG_DUMP" | grep -E 'velvet\.tv(\.debug)?.*(Background|Concurrent|Alloc|Explicit).*GC' || true) | sed '/^$/d' | wc -l | tr -d ' ')"

echo "INTERFERENCE screencap_hits=${SCREENCAP_HITS} fence_warn=${FENCE_HITS} system_server_gc=${SYSTEM_GC_HITS} velvet_gc=${APP_BG_GC_HITS}"

if [[ "$SCREENCAP_HITS" -gt 0 || "$FENCE_HITS" -ge 3 ]]; then
  echo "CONTAMINATED: External screencap or capture interference detected (screencap=${SCREENCAP_HITS} fence_burst=${FENCE_HITS})." >&2
  # Print only the time and tag of matching lines; message bodies may carry private data.
  printf '%s\n' "$SCREENCAP_MATCHES" "$FENCE_MATCHES" | sed '/^$/d' | sed -E 's/^([0-9-]+ [0-9:.]+ [A-Z]\/[^(:]*).*/\1/' | head -n 5 >&2
  exit 1
fi
exit 0
