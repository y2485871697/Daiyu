#!/usr/bin/env bash
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$(adb get-serialno)" =~ ^emulator-[0-9]+$ ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]]
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 34
if [[ "$HISTORY_MOTION" == true ]]; then
  DB_LANES=5 DB_WORKFLOW=true DB_RICH=true DB_STORAGE_ONLY=false bash scripts/diagnostics/storage_sessions.sh
else
  timeout 120 adb install performance-delivery/app-synthetic.apk
  timeout 120 adb install -t performance-delivery/tests/platform-test.apk
fi
report=$(mktemp)
trap 'rm -f -- "$report"' EXIT
# Only a fresh emulator and a synthetic in-memory SQLite fixture. No remote model.
target=app.daiyu.android.HistoryRefreshPressureTest#testSendCopyBoundaries
timeout 240 adb shell am instrument -w -r -e class "$target" \
  app.daiyu.android.synthetic.test/androidx.test.runner.AndroidJUnitRunner | tee "$report"
grep -Fq 'OK (1 test)' "$report"
grep -Eq '^INSTRUMENTATION_CODE: -1[[:space:]]*$' "$report"
adb logcat -d -b main -v raw DaiyuHistoryCheck:I '*:S' | grep -E '^index_copy=1 bytes=[0-9]+ cursor_alloc=[0-9]+ slab_alloc=[0-9]+ cancel=1 strict_tail=1 once=1$'
adb logcat -d -b main -v raw DaiyuHistoryCheck:I '*:S' | grep -E '^mapped_row=1 cold_alloc=[0-9]+ mapped_alloc=[0-9]+ fresh=1 protocol=1 bad_tail=1 rollback=1$'
adb logcat -d -b main -v raw DaiyuHistoryCheck:I '*:S' | grep -Fx 'raw_mapped=1 strict_tail=1'
adb logcat -d -b main -v raw DaiyuHistoryCheck:I '*:S' | grep -Fx 'paged_revision=1 wire=1 fallback=1 prefix=1'
adb logcat -d -b main -v raw DaiyuHistoryCheck:I '*:S' | grep -Fx 'send_read=ok multi=ok alternate=ok trigger=ok rollback=ok'
adb logcat -d -b main -v raw DaiyuHistoryCheck:I '*:S' | grep -Fx 'history_only=4 reused=1 trigger=1 rollback=1'
adb logcat -d -b main -v raw DaiyuHistoryCheck:I '*:S' | grep -Fx 'stream_front=1 background_sync=19 direct=228 reentry=1'
adb logcat -d -b main -v raw DaiyuHistoryCheck:I '*:S' | grep -Fx 'stream_units=1 order=1 idle=1 failure=1 cancel=1 capabilities=1'
adb logcat -d -b main -v raw DaiyuHistoryCheck:I '*:S' | grep -E '^checkpoint_pressure=ok '
