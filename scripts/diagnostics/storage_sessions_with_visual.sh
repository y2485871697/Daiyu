#!/usr/bin/env bash
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$(adb get-serialno)" =~ ^emulator-[0-9]+$ ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]]
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 34
result=0
bash scripts/diagnostics/storage_sessions.sh || result=$?
# A separate instrumentation process *after* replay ensures that no screenshot or
# fixture change can add a heap sample or shorten any part of the measured load.
if [[ "${DB_WORKFLOW:-false}" == true && "${DB_LANES:-5}" == 5 ]]; then
  bash scripts/diagnostics/markdown_admission_visual.sh || result=1
fi
exit "$result"
