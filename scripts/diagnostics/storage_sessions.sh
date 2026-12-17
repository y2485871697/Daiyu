#!/usr/bin/env bash
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$(adb get-serialno)" =~ ^emulator-[0-9]+$ ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]]
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 34
mkdir db-replay
timeout 120 adb install performance-delivery/app-synthetic.apk
timeout 120 adb install -t performance-delivery/tests/platform-test.apk
report=$(mktemp)
trap 'rm -f "$report"' EXIT
outcome=0
timeout 1000 adb shell am instrument -w -r -e dbSessions 5 -e dbStorageOnly "${DB_STORAGE_ONLY:-false}" -e class app.daiyu.android.StorageSessionPressureTest#testParallelStorageSessions \
    app.daiyu.android.synthetic.test/androidx.test.runner.AndroidJUnitRunner > "$report" || outcome=$?
adb logcat -d -v raw DaiyuDbReplay:I '*:S' | grep '^{' > db-replay/stages.jsonl || true
grep -E '^(OK \(|INSTRUMENTATION_CODE:|INSTRUMENTATION_STATUS_CODE:|[[:space:]]*at app\.daiyu\.android\.[A-Za-z]+\.|[a-zA-Z0-9.]+(Error|Exception):)' "$report" | cut -c1-180 || true
test "$outcome" = 0
grep -q '^OK (1 test)' "$report"
grep -q '"stage":"persisted","count":5,' db-replay/stages.jsonl
if [[ "${DB_STORAGE_ONLY:-false}" == true ]]; then
  grep -q '"stage":"storage_setup"' db-replay/stages.jsonl
  grep -q '"stage":"read"' db-replay/stages.jsonl
  exit 0
fi
grep -q '"stage":"switch"' db-replay/stages.jsonl
adb pull /sdcard/Android/data/app.daiyu.android.synthetic/files/db-replay/. db-replay/
