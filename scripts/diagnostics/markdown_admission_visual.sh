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
status=0
timeout 90 adb shell -T am instrument -w -r -e class "$target" \
    app.daiyu.android.synthetic.test/androidx.test.runner.AndroidJUnitRunner >"$report" 2>"$transport" || status=$?
proof=0
python3 -B scripts/acceptance/instrumentation_result.py --output "$report" \
    --expected-tests 1 --expected-target "$target" || proof=$?
# A rejected runner format must not destroy an independently captured synthetic
# screenshot; keep it separate from the verified artifact and do not count it.
if adb shell test -s "$expected"; then adb pull "$expected" "$candidate"; fi
if [[ "$status" == 0 && "$proof" == 0 && ! -s "$transport" && -s "$candidate" ]]; then
    mv -- "$candidate" db-replay/markdown-admission.png
    echo 'markdown_admission_visual=passed'
    exit 0
fi
# The matrix records shape only. The isolated offline synthetic invocation
# may also identify the three observed plain-text lines, without paths,
# numbers, credentials, report frames or stack traces.
python3 -B - "$report" "$transport" "$target" "$status" "$proof" <<'PY'
import json, os, re, sys
from pathlib import Path
root, stderr, target, status, proof = sys.argv[1:]
preview = (os.environ.get('MARKDOWN_SYNTHETIC_WIRE_DIAGNOSTIC') == '1'
           and os.environ.get('GITHUB_WORKFLOW') == '流式文字界面定向复验')
expected_class = target.split('#')[0]
def bounded(path):
    with Path(path).open('rb') as stream:
        return stream.read(131072).decode('utf-8', errors='replace').replace('\r\n', '\n')
markers = ('WARNING: linker:', 'WARNING:', 'AndroidJUnitRunner', 'Time:', '.', 'OK (', expected_class + ':')
known_reason = ('guarded_leaf_has_paint_debt', 'released_leaf_owes_actual_draw')
def shape(text):
    lines = []
    fragments = []
    for i, line in enumerate(text.split('\n'), 1):
        if not line or line.startswith('INSTRUMENTATION_') or line in ('.', expected_class + ':') or re.fullmatch(r'(?:Time: [0-9]+(?:[.,][0-9]+)?|OK \([1-9][0-9]{0,8} tests?\))', line):
            continue
        prefix = next((m for m in markers if line.lstrip().startswith(m)), '')
        lines.append([i, len(line), len(line.strip()), markers.index(prefix) if prefix else -1,
                      line.count('.'), bool(re.search(r'\bTime: [0-9]', line)),
                      sum(not c.isascii() for c in line)])
        if (preview and len(fragments) < 3 and len(line) in (48, 51, 53)
                and re.fullmatch(r'[ A-Za-z0-9:_=(),!|+-]+', line)
                and not re.search(r'(?i)\b(?:password|secret|token|key|auth|email|credential)\b', line)):
            fragments.append(re.sub(r'[0-9]+', '#', line))
        if len(lines) == 8:
            break
    return lines, fragments
text = bounded(root)
transport = bounded(stderr)
print('markdown_admission_receipt_shape', json.dumps({'adb_exit': int(status), 'validator_exit': int(proof),
    'stdout': shape(text), 'stderr': shape(transport), 'stderr_present': bool(transport),
    'known_failure': next((key for key in known_reason if key in text), None)}, separators=(',', ':')))
PY
echo 'markdown_admission_visual=failed'
exit 1
