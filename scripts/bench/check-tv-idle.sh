#!/usr/bin/env bash
set -euo pipefail

# Public-safe idle check for a physical Google TV over ADB.
# Usage: TV_ADB=<host:port> ./scripts/bench/check-tv-idle.sh
# Exits 0 only if nobody appears to be actively using the TV.

if [[ -z "${TV_ADB:-}" ]]; then
  echo "ERROR: TV_ADB environment variable is required (e.g. TV_ADB=<host:port>)." >&2
  exit 2
fi

adb connect "$TV_ADB" >/dev/null 2>&1 || true

read_dumpsys() {
  local svc="$1" out
  if ! out="$(adb -s "$TV_ADB" shell dumpsys "$svc" 2>&1)"; then
    echo "BUSY: Failed to read ${svc} state from TV." >&2
    return 1
  fi
  if grep -qE 'DUMP TIMEOUT|\*\*\* SERVICE .* EXPIRED \*\*\*|Can'\''t find service:' <<<"$out"; then
    echo "BUSY: Incomplete ${svc} dumpsys (timeout or missing service) from TV." >&2
    return 1
  fi
  printf '%s' "$out"
}

RAW_WINDOW="$(read_dumpsys window)" || exit 1
RAW_POWER="$(read_dumpsys power)" || exit 1
RAW_HDMI="$(read_dumpsys hdmi_control)" || exit 1
RAW_MEDIA="$(read_dumpsys media_session)" || exit 1

FOCUS_OUT="$(printf '%s\n' "$RAW_WINDOW" | tr -d '\r' | grep -E 'mCurrentFocus|mFocusedApp' || true)"
POWER_OUT="$(printf '%s\n' "$RAW_POWER" | tr -d '\r' | grep -E 'mWakefulness=' || true)"
HDMI_OUT="$(printf '%s\n' "$RAW_HDMI" | tr -d '\r' | grep -E 'mActiveSource:' || true)"
MEDIA_OUT="$(printf '%s\n' "$RAW_MEDIA" | tr -d '\r' | grep -E 'package=|state=PlaybackState' || true)"

WAKEFULNESS="$(echo "$POWER_OUT" | grep -oE 'mWakefulness=[A-Za-z]+' | head -n 1 || echo "mWakefulness=Unknown")"
CURRENT_FOCUS="$(echo "$FOCUS_OUT" | grep 'mCurrentFocus=' | head -n 1 || true)"
FOCUSED_APP="$(echo "$FOCUS_OUT" | grep 'mFocusedApp=' | head -n 1 || true)"

echo "TV_IDLE_CHECK wakefulness=${WAKEFULNESS}"

# Check for any actively PLAYING media session outside Velvet debug harness.
# Ordinary com.velvet.tv viewing must be treated as BUSY so benchmarks never interrupt a viewer.
ACTIVE_PLAYING="$(echo "$MEDIA_OUT" | awk '
  /package=/ { pkg=$0 }
  /state=PlaybackState \{state=(PLAYING|3([^0-9]|$))/ {
    if (pkg !~ /com\.velvet\.tv\.debug/) { print pkg " -> PLAYING" }
  }
')"
if [[ -n "$ACTIVE_PLAYING" ]]; then
  echo "BUSY: Active external media playback detected." >&2
  exit 1
fi

# An HDMI device that is the CEC active source means someone is watching an input.
ACTIVE_SOURCE="$(echo "$HDMI_OUT" | grep -oE 'mActiveSource: \(0x[0-9a-fA-F]+, 0x[0-9a-fA-F]+\)' | head -n 1 || true)"
if [[ -n "$ACTIVE_SOURCE" ]]; then
  ACTIVE_LOGICAL="$(echo "$ACTIVE_SOURCE" | sed -E 's/.*\((0x[0-9a-fA-F]+), (0x[0-9a-fA-F]+)\)/\1/')"
  ACTIVE_PHYSICAL="$(echo "$ACTIVE_SOURCE" | sed -E 's/.*\((0x[0-9a-fA-F]+), (0x[0-9a-fA-F]+)\)/\2/')"
  if [[ "$ACTIVE_LOGICAL" != "0x00" && "$ACTIVE_LOGICAL" != "0x0f" && "$ACTIVE_LOGICAL" != "0xff" \
        && "$ACTIVE_PHYSICAL" != "0x0000" && "$ACTIVE_PHYSICAL" != "0xffff" ]]; then
    echo "BUSY: HDMI-CEC active source is an external device (${ACTIVE_SOURCE})." >&2
    exit 1
  fi
fi

# Asleep, dozing or on the screensaver (Dreaming), with nothing playing and no HDMI active source (both checked above): idle.
if [[ "$WAKEFULNESS" == "mWakefulness=Asleep" || "$WAKEFULNESS" == "mWakefulness=Dozing" || "$WAKEFULNESS" == "mWakefulness=Dreaming" ]]; then
  echo "IDLE: TV is asleep, dozing or on the screensaver with no active media playback."
  exit 0
fi

# TV is Awake: check if an HDMI input or non-launcher user app is focused.
if echo "$CURRENT_FOCUS" | grep -qE 'com\.tcl\.tv/com\.tcl\.tv\.TVActivity'; then
  echo "BUSY: TV is awake on live TV / HDMI input." >&2
  exit 1
fi

if [[ -z "$CURRENT_FOCUS" ]]; then
  echo "BUSY: TV is awake but the focused window could not be read; refusing without evidence." >&2
  exit 1
fi

IDLE_APPS_RE='com\.velvet\.tv\.debug|com\.velvet\.tv/(com\.velvet\.tv)?\.app\.BenchmarkActivity([^[:alnum:]_.$]|$)|com\.spocky\.projengmenu|com\.google\.android\.apps\.tv\.launcherx|FallbackHome'

if echo "$CURRENT_FOCUS" | grep -qE "$IDLE_APPS_RE"; then
  if [[ -n "$FOCUSED_APP" ]] && ! echo "$FOCUSED_APP" | grep -qE "$IDLE_APPS_RE"; then
    echo "BUSY: TV is awake with a non-idle focused app." >&2
    exit 1
  fi
  echo "IDLE: TV is awake on launcher or Velvet benchmark harness with no external media playing."
  exit 0
fi

if echo "$CURRENT_FOCUS" | grep -qE 'StatusBar|NotificationShade'; then
  if [[ -n "$FOCUSED_APP" ]] && echo "$FOCUSED_APP" | grep -qE "$IDLE_APPS_RE"; then
    echo "IDLE: TV is awake on system overlay over launcher or Velvet benchmark harness with no external media playing."
    exit 0
  fi
  echo "BUSY: TV is awake with system overlay over an active or unknown app." >&2
  exit 1
fi

echo "BUSY: TV is awake in another foreground app." >&2
exit 1
