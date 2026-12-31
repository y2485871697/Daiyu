#!/usr/bin/env bash
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$(adb get-serialno)" =~ ^emulator-[0-9]+$ ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]]
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 34
temp=$(mktemp -d)
trap 'rm -rf -- "$temp"' EXIT
target=app.daiyu.android.PrivateFrameOutputTest#testNumericTransport
timeout 90 adb shell -T am instrument -w -r -e class "$target" -e frameWireFixture v1 \
  app.daiyu.android.synthetic.test/androidx.test.runner.AndroidJUnitRunner |
  LC_ALL=C awk -v target="$target" -v receipt="$temp/receipt" -v stats="$temp/stats" -f scripts/private-frame/status.awk >"$temp/wire"
cmp "$temp/stats" <(
  echo runner=1
  for i in {1..11}; do
    echo "iso_cost=$i iso_samples_action=2"
    echo "iso_step=$i iso_us=123 iso_front=-1"
  done
  printf '%s\n' runner=0 test_ok=1 runner=-1
)
echo live_action_fixture=22
python3 -B scripts/acceptance/instrumentation_result.py --output "$temp/receipt" --expected-tests 1 --expected-target "$target"
PYTHONPATH=scripts/private-frame python3 -B - "$temp/wire" <<'PY'
from pathlib import Path
import sys
import ledger
rows = ledger.transport(Path(sys.argv[1]).read_bytes())
if len(rows) != 8192:
    raise ValueError('fixture count')
for i, row in enumerate(rows):
    if row != dict(fixture_i=i, **{f'k{j}': 12345678 for j in range(240 if i % 32 == 0 else 30)}):
        raise ValueError('fixture fields')
print('numeric_transport_fixture=8192')
PY
