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
  directory=$(mktemp -d)
  trap 'rm -rf -- "$directory"' EXIT
  report=$directory/instrument
  target=app.daiyu.android.MarkdownAdmissionVisualTest#testReleaseWithoutResizingPaintsFullText
  if timeout 90 adb shell am instrument -w -r -e class "$target" \
      app.daiyu.android.synthetic.test/androidx.test.runner.AndroidJUnitRunner >"$report" 2>&1 &&
    python3 -B scripts/acceptance/instrumentation_result.py --output "$report" \
      --expected-tests 1 --expected-target "$target" &&
    adb pull /sdcard/Android/data/app.daiyu.android.synthetic/files/db-replay/markdown-admission.png \
      db-replay/markdown-admission.png && test -s db-replay/markdown-admission.png; then
    echo 'markdown_admission_visual=passed'
  else
    echo 'markdown_admission_visual=failed'
    result=1
  fi
fi
exit "$result"
