#!/usr/bin/env bash
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$(adb get-serialno)" =~ ^emulator-[0-9]+$ ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]]
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 34
mkdir -p db-replay
directory=$(mktemp -d)
trap 'rm -rf -- "$directory"' EXIT
report=$directory/instrument
transport=$directory/transport
target=app.daiyu.android.MarkdownAdmissionVisualTest#testReleaseWithoutResizingPaintsFullText
candidate=db-replay/markdown-admission-candidate.png
expected=/sdcard/Android/data/app.daiyu.android.synthetic/files/db-replay/markdown-admission.png
# The API 34 emulator is disposable. Refuse to certify an existing capture.
adb shell test ! -e "$expected"
for i in 0 1 2; do adb shell test ! -e "${expected%/*}/rejected-wide-$i.png"; done
status=0
timeout 90 adb shell -T am instrument -w -r -e class "$target" \
    app.daiyu.android.synthetic.test/androidx.test.runner.AndroidJUnitRunner >"$report" 2>"$transport" || status=$?
proof=0
python3 -B scripts/acceptance/instrumentation_result.py --output "$report" \
    --expected-tests 1 --expected-target "$target" --markdown-emulator-stderr "$transport" || proof=$?
# A rejected runner format must not destroy an independently captured synthetic
# screenshot; keep it separate from the verified artifact and do not count it.
if adb shell test -s "$expected"; then adb pull "$expected" "$candidate"; fi
# A full runner receipt can coexist with an obscured screenshot. Inspect the
# actual synthetic PNG; don't publish OCR text or treat it as a test receipt.
if [[ "$status" == 0 && "$proof" == 0 && -s "$candidate" ]] &&
    timeout 20 tesseract "$candidate" stdout -l eng --psm 11 >"$directory/readback" 2>"$directory/ocr"; then
    if python3 -B - "$directory/readback" <<'PY_OCR'
from pathlib import Path
import sys
with Path(sys.argv[1]).open(encoding='utf-8') as stream:
    lines = [s.strip() for s in stream.read(4096).splitlines() if s.strip()]
expected = ['Markdown text', 'Line stays visible', 'Final line is painted']
if sum(lines[i:i + len(expected)] == expected for i in range(len(lines))) != 1:
    sys.exit(1)
PY_OCR
    then
        # Older frozen sources only have the two-column capture. Never mix a
        # partial new sequence into an older, single-screenshot result.
        wide=${expected%/*}/wide
        if adb shell test -s "$wide-0.png"; then
            for i in 0 1 2; do
                adb pull "$wide-$i.png" "db-replay/wide-$i.png"
                test -s "db-replay/wide-$i.png"
            done
        fi
        mv -- "$candidate" db-replay/markdown-admission.png
        echo 'markdown_admission_visible_lines=3'
        echo 'markdown_admission_visual=passed'
        exit 0
    fi
fi
# Failed wide comparisons can supply two or three of the original crops.
# Never pull them into the success artifact, or rerun the fixture.
for i in 0 1 2; do
    rejected="${expected%/*}/rejected-wide-$i.png"
    if adb shell test -s "$rejected"; then adb pull "$rejected" "db-replay/rejected-wide-$i.png"; fi
done
# Keep a rejected candidate distinct. Only log bounded wire-format shape.
python3 -B - "$report" "$transport" "$target" "$status" "$proof" <<'PY'
import json, re, sys
from pathlib import Path
root, stderr, target, status, proof = sys.argv[1:]
expected_class = target.split('#')[0]
def bounded(path):
    with Path(path).open('rb') as stream:
        return stream.read(131072).decode('utf-8', errors='replace').replace('\r\n', '\n')
markers = ('WARNING: linker:', 'WARNING:', 'AndroidJUnitRunner', 'Time:', '.', 'OK (', expected_class + ':')
known_reason = ('original_controller_not_ready', 'visual_controller_not_ready',
                'guarded_leaf_has_paint_debt', 'released_leaf_owes_actual_draw',
                'visual_activity_not_destroyed', 'table_full', 'table_short', 'table_partial', 'table_return',
                'detached_prefix_deferred', 'detached_early_mount', 'detached_early_receipt',
                'detached_prefix_drawn', 'detached_prefix_parked_again', 'foreground_restores_offscreen_rows',
                'foreground_native_draw', 'detached_pause_native', 'detached_resume_deferred', 'detached_resume_drawn',
                'sealed_prefix_blocked', 'sealed_early_draw', 'sealed_prefix_returned',
                'returned_frame_not_submitted', 'returned_grid_bounds', 'returned_grid_bottom') + tuple(
                    f'returned_grid_cell_{row}_{col}' for row in range(4) for col in range(2))
policies = ('row', 'band', 'default')
known_reason += tuple(f'wide_{error}_{p}' for error in ('not_moved', 'return_pixels', 'unmounted') for p in policies)
known_reason += tuple(f'wide_{error}_{p}_{i}' for error in ('not_submitted', 'no_transaction', 'not_drawn', 'solid')
                      for p in policies for i in range(3))
known_reason += tuple(f'wide_{case}_pixels_{i}' for case in ('policy', 'default') for i in range(3))
def shape(text):
    lines = []
    for i, line in enumerate(text.split('\n'), 1):
        if not line or line.startswith('INSTRUMENTATION_') or line in ('.', expected_class + ':') or re.fullmatch(r'(?:Time: [0-9]+(?:[.,][0-9]+)?|OK \([1-9][0-9]{0,8} tests?\))', line):
            continue
        prefix = next((m for m in markers if line.lstrip().startswith(m)), '')
        lines.append([i, len(line), len(line.strip()), markers.index(prefix) if prefix else -1,
                      line.count('.'), bool(re.search(r'\bTime: [0-9]', line)),
                      sum(not c.isascii() for c in line)])
        if len(lines) == 8:
            break
    return lines
sys.path.insert(0, 'scripts/diagnostics')
from markdown_failure import failure_site

text = bounded(root)
transport = bounded(stderr)
print('markdown_admission_receipt_shape', json.dumps({'adb_exit': int(status), 'validator_exit': int(proof),
    'stdout': shape(text), 'stderr': shape(transport), 'stderr_present': bool(transport),
    'diagnostic': failure_site(text),
    'known_failure': next((key for key in known_reason if key in text), None)}, separators=(',', ':')))
PY
echo 'markdown_admission_visual=failed'
exit 1
