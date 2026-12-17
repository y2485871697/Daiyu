#!/usr/bin/env bash
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$GITHUB_SHA" == "$SOURCE_SHA" ]]
[[ "$(adb get-serialno)" =~ ^emulator-[0-9]+$ ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]]
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 35
timeout 120 adb install "delivery/代鱼-0.3.0-${SOURCE_SHA:0:8}.apk"
timeout 120 adb install -t delivery/tests/platform-test.apk
# Do not tee, persist or forward raw runner output, including failure messages.
rounds=${MIXED_ROUNDS:-1}
[[ "$rounds" == 1 || "$rounds" == 3 ]]
for ((n=1; n<=rounds; n++)); do
  timeout 3600 adb shell am instrument -w -r -e mixed20 cloud-only -e dbround "$n" -e class "$SMOKE_TEST_CLASSES#testTwentyMixed" \
    app.daiyu.android.test/androidx.test.runner.AndroidJUnitRunner | DB_ROUND="$n" python3 -Bu scripts/diagnostics/mixed_pressure.py
  test "$n" == 1 && file=mixed20.json || file="mixed20-$n.json"
  test -s "$file"
done
