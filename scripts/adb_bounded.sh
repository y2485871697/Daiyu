#!/usr/bin/env bash
# Bound emulator-runner's ADB calls too: its boot loop awaits each call indefinitely.
set -uo pipefail
real="$(dirname "$0")/adb.real"
limit=${ADB_COMMAND_TIMEOUT:-10}
# The emulator runner sends this immediately after sys.boot_completed. Input can
# still be initializing; keep a separate bound for exactly this early command.
if [[ -z ${ADB_COMMAND_TIMEOUT:-} && $# == 6 && ${1:-} == -s && ${2:-} =~ ^emulator-[0-9]+$ &&
      ${3:-} == shell && ${4:-} == input && ${5:-} == keyevent && ${6:-} == 82 ]]; then
  limit=45
fi
grace=5
boot_probe=0
# The pinned action counts retries, not elapsed seconds. Keep the first-boot
# probe short so its 120s nominal limit cannot turn into a ~20min loop.
if [[ -z ${ADB_COMMAND_TIMEOUT:-} && $# == 5 && ${1:-} == -s && ${2:-} =~ ^emulator-[0-9]+$ &&
      ${3:-} == shell && ${4:-} == getprop && ${5:-} == sys.boot_completed ]]; then
  limit=2
  grace=1
  boot_probe=1
fi
[[ "$limit" =~ ^[1-9][0-9]*$ ]] || exit 2
log=${ADB_COMMAND_LOG:-smoke/adb-commands.txt}
mkdir -p "$(dirname "$log")"
# A caller with its own process-group timeout must not start a second group.
if [[ ${ADB_OUTER_TIMEOUT:-} == 1 ]]; then
  printf '%s begin timeout=external command=%q\n' "$(date -u +%FT%TZ)" "$*" >> "$log"
  exec "$real" "$@"
fi
printf '%s begin timeout=%s command=%q\n' "$(date -u +%FT%TZ)" "$limit" "$*" >> "$log"
timeout "--kill-after=$grace" "$limit" "$real" "$@"
code=$?
printf '%s end exit=%s\n' "$(date -u +%FT%TZ)" "$code" >> "$log"
if test "$code" -eq 124 || test "$code" -eq 137; then
  printf 'ADB command timed out (%ss): %s\n' "$limit" "$*" >&2
fi
if test "$boot_probe" = 1; then
  state="$(dirname "$log")/adb-first-boot-${2}.timeouts"
  recovery="${state%.timeouts}.reconnect.txt"
  consecutive=0
  if test -f "$state"; then read -r consecutive < "$state"; fi
  if test "$code" -eq 124 || test "$code" -eq 137; then
    consecutive=$((consecutive + 1))
    if test "$consecutive" -eq 3 && ! test -e "$recovery"; then
      printf '%s first-boot reconnect serial=%s budget=5s\n' "$(date -u +%FT%TZ)" "$2" >> "$log"
      timeout --kill-after=1 5 "$real" -s "$2" reconnect > "$recovery" 2>&1
      recovery_code=$?
      printf '%s first-boot reconnect exit=%s\n' "$(date -u +%FT%TZ)" "$recovery_code" >> "$log"
    fi
  else
    consecutive=0
  fi
  printf '%s\n' "$consecutive" > "$state"
fi
exit "$code"
