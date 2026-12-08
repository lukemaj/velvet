#!/usr/bin/env bash
set -euo pipefail

# Milestone 3 scroll gate: 18 D-pad keys across Velvet's Home rows, scored from
# `dumpsys gfxinfo`. Public-safe: prints aggregate frame numbers only.
#
# Usage: TV_ADB=<adb serial or host:port> ./scripts/bench/dpad-scroll.sh
#
# Gate (reference TV only): >= 90% of frames on vsync and <= 8% janky frames.
# On an emulator the numbers are printed and the gate is not applied, because
# an emulated GPU says nothing about the TV.
#
# Optional env:
#   PKG=<package>          (default com.velvet.tv)
#   ACTIVITY=<component>   (default com.velvet.tv/.app.MainActivity)
#   KEY_GAP_MS=<int>       (default 400: each move finishes its 220 ms slide)
#   SETTLE_SEC=<int>       (default 4: wait after launch before measuring)
#   DEMO=true|false        (default false: the signed-in account's rows; true: synthetic catalog)

: "${TV_ADB:?TV_ADB is required (adb serial or host:port)}"
PKG="${PKG:-com.velvet.tv}"
ACTIVITY="${ACTIVITY:-com.velvet.tv/.app.MainActivity}"
KEY_GAP_MS="${KEY_GAP_MS:-400}"
SETTLE_SEC="${SETTLE_SEC:-4}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

IS_EMULATOR=false
if [[ "$TV_ADB" == emulator-* ]]; then
  IS_EMULATOR=true
else
  # A physical TV: never start while someone is watching.
  TV_ADB="$TV_ADB" "$SCRIPT_DIR/check-tv-idle.sh"
fi

adb_tv() { adb -s "$TV_ADB" "$@"; }

# The 18 keys: down into Continue Watching, along it, down two more rows and
# along each, one row further, then back up two rows.
DOWN=20; UP=19; RIGHT=22
KEYS=(
  $DOWN $RIGHT $RIGHT $RIGHT $RIGHT
  $DOWN $RIGHT $RIGHT $RIGHT $RIGHT
  $DOWN $RIGHT $RIGHT $RIGHT $RIGHT
  $DOWN $UP $UP
)
if [[ "${#KEYS[@]}" -ne 18 ]]; then
  echo "ERROR: the scroll script must send exactly 18 keys." >&2
  exit 2
fi

adb_tv shell am force-stop "$PKG"
if [[ "${DEMO:-false}" == "true" ]]; then
  adb_tv shell am start -W -n "$ACTIVITY" --ez velvet.demo true >/dev/null
else
  adb_tv shell am start -W -n "$ACTIVITY" >/dev/null
fi
sleep "$SETTLE_SEC"
adb_tv shell dumpsys gfxinfo "$PKG" reset >/dev/null

GAP_SEC="$(awk -v ms="$KEY_GAP_MS" 'BEGIN { printf "%.3f", ms / 1000 }')"
# One shell on the device sends every key, so ADB round trips do not set the pace.
adb_tv shell "for k in ${KEYS[*]}; do input keyevent \$k; sleep $GAP_SEC; done"
sleep 1

GFX="$(adb_tv shell dumpsys gfxinfo "$PKG")"

echo "$GFX" | awk -v emulator="$IS_EMULATOR" -v keys="${#KEYS[@]}" -v gap="$KEY_GAP_MS" '
  /Total frames rendered:/ { total = $4 }
  /Janky frames:/ && !/legacy/ { janky = $3; gsub(/[()%]/, "", $4); jank_pct = $4 }
  /50th percentile:/ { p50 = $3 }
  /90th percentile:/ { p90 = $3 }
  /95th percentile:/ { p95 = $3 }
  /99th percentile:/ { p99 = $3 }
  /^HISTOGRAM:/ {
    # Buckets are "<ms>ms=<count>". A frame is on vsync when it took at most
    # one 60 Hz refresh (16 ms bucket or lower).
    for (i = 2; i <= NF; i++) {
      split($i, kv, "ms=")
      frames += kv[2]
      if (kv[1] + 0 <= 16) on_time += kv[2]
    }
  }
  END {
    if (total + 0 == 0 || frames + 0 == 0) {
      print "DPAD_SCROLL ERROR: no frames recorded; is the app in the foreground?"
      exit 2
    }
    on_vsync = 100 * on_time / frames
    printf "DPAD_SCROLL keys=%d key_gap_ms=%d frames=%d janky=%d jank_pct=%.2f on_vsync_pct=%.2f p50=%s p90=%s p95=%s p99=%s\n", keys, gap, total, janky, jank_pct, on_vsync, p50, p90, p95, p99
    if (emulator == "true") {
      print "DPAD_SCROLL RECORD_ONLY: emulator run; the gate applies on the reference TV."
      exit 0
    }
    if (on_vsync >= 90 && jank_pct + 0 <= 8) {
      print "DPAD_SCROLL PASS: >= 90% on vsync and <= 8% janky."
      exit 0
    }
    print "DPAD_SCROLL FAIL: gate is >= 90% on vsync and <= 8% janky."
    exit 1
  }
'
