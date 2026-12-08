#!/usr/bin/env bash
set -euo pipefail

# Milestone 3 scroll gate: D-pad moves across Velvet's rows, scored from
# `dumpsys gfxinfo`, with SurfaceFlinger's own frame counts beside it.
# Public-safe: prints aggregate frame numbers only.
#
# Usage: TV_ADB=<adb serial or host:port> ./scripts/bench/dpad-scroll.sh
#
# Two runs, each scored on its own:
#   stepped  18 keys with a pause after each, so every 220 ms slide finishes
#   burst    keys sent back to back along a row and back, the way a viewer skims
#
# Gate (reference TV only), per run: >= 90% of frames on vsync and <= 8% janky
# frames. A run with a measurement missing fails; it never passes by default.
# On an emulator the numbers are printed and the gate is not applied, because
# an emulated GPU says nothing about the TV.
#
# Optional env:
#   PKG=<package>          (default com.velvet.tv)
#   ACTIVITY=<component>   (default com.velvet.tv/com.velvet.tv.app.MainActivity)
#   KEY_GAP_MS=<int>       (default 400: each move finishes its 220 ms slide)
#   SETTLE_SEC=<int>       (default 4: wait after launch before measuring)
#   BURST_KEYS=<int>       (default 12: moves each way in the burst run)
#   DEMO=true|false        (default false: the signed-in account's rows; true: synthetic catalog)

: "${TV_ADB:?TV_ADB is required (adb serial or host:port)}"
PKG="${PKG:-com.velvet.tv}"
ACTIVITY="${ACTIVITY:-com.velvet.tv/com.velvet.tv.app.MainActivity}"
KEY_GAP_MS="${KEY_GAP_MS:-400}"
SETTLE_SEC="${SETTLE_SEC:-4}"
BURST_KEYS="${BURST_KEYS:-12}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

IS_EMULATOR=false
if [[ "$TV_ADB" == emulator-* ]]; then
  IS_EMULATOR=true
else
  # A physical TV: never start while someone is watching.
  TV_ADB="$TV_ADB" "$SCRIPT_DIR/check-tv-idle.sh"
fi

adb_tv() { adb -s "$TV_ADB" "$@"; }

# The 18 keys: down into the first row, along it, down two more rows and
# along each, one row further, then back up two rows.
DOWN=20; UP=19; RIGHT=22; LEFT=21
KEYS=(
  $DOWN $RIGHT $RIGHT $RIGHT $RIGHT
  $DOWN $RIGHT $RIGHT $RIGHT $RIGHT
  $DOWN $RIGHT $RIGHT $RIGHT $RIGHT
  $DOWN $UP $UP
)
if [[ "${#KEYS[@]}" -ne 18 ]]; then
  echo "ERROR: the stepped run must send exactly 18 keys." >&2
  exit 2
fi

launch() {
  adb_tv shell am force-stop "$PKG"
  if [[ "${DEMO:-false}" == "true" ]]; then
    adb_tv shell am start -W -n "$ACTIVITY" --ez velvet.demo true >/dev/null
  else
    adb_tv shell am start -W -n "$ACTIVITY" >/dev/null
  fi
  sleep "$SETTLE_SEC"
}

start_measuring() {
  adb_tv shell dumpsys gfxinfo "$PKG" reset >/dev/null
  adb_tv shell dumpsys SurfaceFlinger --timestats -clear -enable >/dev/null
}

# Prints one result line for a run and returns 0 pass, 1 gate failed, 2 unmeasurable.
score() {
  local run="$1" detail="$2"
  local gfx sf
  gfx="$(adb_tv shell dumpsys gfxinfo "$PKG")"
  sf="$(adb_tv shell dumpsys SurfaceFlinger --timestats -dump -maxlayers 12 2>/dev/null || true)"
  adb_tv shell dumpsys SurfaceFlinger --timestats -disable >/dev/null 2>&1 || true

  # SurfaceFlinger's view of the same window: frames it composited and frames it missed.
  local sf_line
  sf_line="$(echo "$sf" | awk '
    /^totalFrames = /  && !seen_total  { total = $3; seen_total = 1 }
    /^missedFrames = / && !seen_missed { missed = $3; seen_missed = 1 }
    END {
      # Both must be whole numbers. "unknown" or an empty field is no measurement,
      # and must not turn into a zero.
      if (seen_total && seen_missed && total ~ /^[0-9]+$/ && missed ~ /^[0-9]+$/) printf "sf_total_frames=%d sf_missed_frames=%d", total, missed
    }')"
  if [[ -z "$sf_line" ]]; then
    # The second witness is part of the measurement. Without it the run is not scored.
    echo "DPAD_SCROLL $run ERROR: SurfaceFlinger frame counters unavailable (dumpsys SurfaceFlinger --timestats)."
    return 2
  fi

  echo "$gfx" | awk -v emulator="$IS_EMULATOR" -v run="$run" -v detail="$detail" -v sf="$sf_line" '
    /Total frames rendered:/ { total = $4; have_total = 1 }
    /Janky frames:/ && !/legacy/ { janky = $3; pct = $4; gsub(/[()%]/, "", pct); jank_pct = pct; have_jank = 1 }
    /50th percentile:/ && !/gpu/ { p50 = $3 }
    /90th percentile:/ && !/gpu/ { p90 = $3 }
    /95th percentile:/ && !/gpu/ { p95 = $3 }
    /99th percentile:/ && !/gpu/ { p99 = $3 }
    /^HISTOGRAM:/ {
      # Buckets are "<ms>ms=<count>". A frame is on vsync when it took at most
      # one 60 Hz refresh (16 ms bucket or lower).
      have_hist = 1
      for (i = 2; i <= NF; i++) {
        split($i, kv, "ms=")
        if (kv[1] !~ /^[0-9]+$/ || kv[2] !~ /^[0-9]+$/) bad_bucket = 1
        frames += kv[2]
        if (kv[1] + 0 <= 16) on_time += kv[2]
      }
    }
    END {
      # Every input must be present and non-empty. A missing line is a failed
      # measurement, never a zero that passes.
      # Every number scored below must be a number: text such as "unknown" reads as zero in awk.
      numeric = (total ~ /^[0-9]+$/ && janky ~ /^[0-9]+$/ && jank_pct ~ /^[0-9]+(\.[0-9]+)?$/ && !bad_bucket)
      if (!have_total || !have_jank || !have_hist || !numeric || total + 0 == 0 || frames + 0 == 0) {
        printf "DPAD_SCROLL %s ERROR: measurement missing (total=%s jank=%s histogram=%s); is the app in the foreground?\n", run, (have_total ? total : "absent"), (have_jank ? jank_pct : "absent"), (have_hist ? frames : "absent")
        exit 2
      }
      on_vsync = 100 * on_time / frames
      printf "DPAD_SCROLL %s %s frames=%d janky=%d jank_pct=%.2f on_vsync_pct=%.2f p50=%s p90=%s p95=%s p99=%s %s\n", run, detail, total, janky, jank_pct, on_vsync, p50, p90, p95, p99, sf
      if (emulator == "true") exit 0
      if (on_vsync >= 90 && jank_pct + 0 <= 8) exit 0
      exit 1
    }'
}

GAP_SEC="$(awk -v ms="$KEY_GAP_MS" 'BEGIN { printf "%.3f", ms / 1000 }')"

# ---- stepped run ----
launch
start_measuring
# One shell on the device sends every key, so ADB round trips do not set the pace.
adb_tv shell "for k in ${KEYS[*]}; do input keyevent \$k; sleep $GAP_SEC; done"
sleep 1
STEPPED=0
score stepped "keys=${#KEYS[@]} key_gap_ms=$KEY_GAP_MS" || STEPPED=$?

# ---- burst run ----
launch
adb_tv shell input keyevent $DOWN
sleep 1
start_measuring
# ADB cannot hold a key down without root, so one `input` process sends the
# keys back to back: along the row and back again with no pause between moves.
# That is at least as fast as a held key, whose repeats the app paces itself.
RIGHTS="$(printf "$RIGHT %.0s" $(seq 1 "$BURST_KEYS"))"
LEFTS="$(printf "$LEFT %.0s" $(seq 1 "$BURST_KEYS"))"
adb_tv shell "input keyevent $RIGHTS $LEFTS"
sleep 1
HELD=0
score burst "burst_keys=$(( BURST_KEYS * 2 ))" || HELD=$?

if [[ "$STEPPED" -eq 2 || "$HELD" -eq 2 ]]; then
  echo "DPAD_SCROLL ERROR: at least one run could not be measured."
  exit 2
fi
if [[ "$IS_EMULATOR" == "true" ]]; then
  echo "DPAD_SCROLL RECORD_ONLY: emulator run; the gate applies on the reference TV."
  exit 0
fi
if [[ "$STEPPED" -eq 0 && "$HELD" -eq 0 ]]; then
  echo "DPAD_SCROLL PASS: both runs >= 90% on vsync and <= 8% janky."
  exit 0
fi
echo "DPAD_SCROLL FAIL: gate is >= 90% on vsync and <= 8% janky, for both runs."
exit 1
