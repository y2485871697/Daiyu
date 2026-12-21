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
lanes=${DB_LANES:-5}
[[ "$lanes" =~ ^(5|10|15|20)$ ]]
[[ "$lanes" == 5 || "${DB_WORKFLOW:-false}" == true ]]
if [[ "${DB_RICH:-false}" == true ]]; then
  # Read only. An absent value uses Android's default; the test checks the
  # process setting as well. Do not repair a bad environment in place.
  scale=$(adb shell settings get global animator_duration_scale | tr -d '\r')
  [[ "$scale" == null || "$scale" =~ ^1(\.0+)?$ ]] || { echo non_default_motion_environment; exit 1; }
fi
outcome=0
timeout 1000 adb shell am instrument -w -r -e dbSessions "$lanes" -e dbWorkflow "${DB_WORKFLOW:-false}" -e dbStorageOnly "${DB_STORAGE_ONLY:-false}" -e dbRich "${DB_RICH:-false}" -e dbMotion "${DB_RICH:-false}" -e class app.daiyu.android.StorageSessionPressureTest#testParallelStorageSessions \
    app.daiyu.android.synthetic.test/androidx.test.runner.AndroidJUnitRunner > "$report" || outcome=$?
adb logcat -d -v raw DaiyuDbReplay:I '*:S' | grep '^{' > db-replay/stages.jsonl || true
if [[ "${DB_RICH:-false}" == true ]]; then
  adb logcat -d -v raw DaiyuMotion:I '*:S' | grep '^{' > db-replay/motion.jsonl || true
  # Retain the watchdog's own timings even on a failed switch. Only synthetic
  # replay, fixed phases, numeric counters and flags; never copy stacks or text.
  adb logcat -d -v raw DaiyuChatSwitch:I '*:S' | python3 -c '
import json, re, sys
phases = set("""click read recent_read_begin recent_read recent_cost old_history_begin old_history_ready
thumbnails_begin thumbnails_ready tool_presentation_begin tool_presentation_ready timeline_begin
markdown_begin tool_receipts_begin model_selection_begin model_selection_ready snapshot_finalize_begin
recent_prepared revision_retry timeline_refresh_begin timeline_refresh_ready publish_begin published
history_near_attached history_index_attached history_near_prepared page_handoff list_readiness
visible_projection_ready list_draw_geometry landing_cost first_draw main_stall no_first_draw cancelled failed not_published""".split())
keys = set("""switch ms attempt rows deferred total draft conversation lookup metadata scan rebuild
mainQueueWaitMs stallSamples publishWallUs mainCpuUs posStarts posRetries posOverflows posEmpty posProjections posAborts
indexCalls indexMounts indexTurns indexMax mdBody mdFirst mdChanged mdSame
mdNativeN mdNativeUs mdNativeMaxUs mdTailN mdTailUs mdGuardN mdGuardUs stEdgeUs stEdgeMaxUs
stN stRows stCells stTail stGuard stCan stFull stWin stNoView stNoForce stNoInk stGroup stHidden
stWidthHeader stTiny stWidth stNotPlain stPartial stPast stEndPlay stEndGuard stEndLive stEndInk
stPrefix stLook stBounds stMismatch stSelect stPause stStop stMount stMeasured stAbove stNear
stGuardBelow stGuardAbove stSlot stSpent stDeferred stBelow stUnknown stEdgeN stEdgeCells
posFrameN posFrameUs posFrameMaxUs posSeekN posSeekUs posSeekMaxUs posCorrectN posCorrectUs posCorrectMaxUs
laidOut ready committed active parentReady inputOwned routeVisible
listN listUs listMaxUs placeN placeUs placeMaxUs tailN tailUs tailMaxUs priorN priorUs priorMaxUs
tailComposeN tailComposeUs tailComposeMaxUs priorComposeN priorComposeUs priorComposeMaxUs
resumed historyReady retaining positionPending scrollSettled visible projectionMissing historyGap""".split())
for line in sys.stdin:
    # Main-stall includes the sampled stage before ms; never parse a legacy stack.
    line = line.partition(" stack=")[0]
    if not re.match(r"^mount=[0-9]+ switch=[0-9]+ phase=(?:main_stall stage=[a-z_]+|[a-z_]+) ms=[0-9]+(?: |$)", line): continue
    fields = dict(pair.split("=", 1) for pair in line.split() if "=" in pair)
    if fields["phase"] not in phases: continue
    out = {"kind": "switch_stage", "phase": fields["phase"]}
    for key in ("lastStage", "stage"):
        if fields.get(key) in phases: out[key] = fields[key]
    if fields.get("stallKind") in ("monitor", "waiting", "storage", "text", "lazy", "history", "layout", "compose", "draw", "other"):
        out["stallKind"] = fields["stallKind"]
    if fields.get("position") in ("IDLE", "START", "SEEK", "FRAME", "EMPTY", "RETRY", "OVERFLOW", "PROJECTION", "ALIGNED", "ABORT"):
        out["position"] = fields["position"]
    if fields["phase"] == "main_stall":
        for key, ceiling in (("workStage", 2), ("workGroup", 8)):
            v = fields.get(key, "")
            if re.fullmatch(r"[0-9]", v) and int(v) <= ceiling: out[key] = int(v)
    for key in keys & fields.keys():
        v = fields[key]
        if re.fullmatch(r"[0-9]{1,19}", v): out[key] = int(v)
        elif v in ("true", "false"): out[key] = v == "true"
    print(json.dumps(out, separators=(",", ":")))
' >> db-replay/motion.jsonl
fi
grep -E '^(OK \(|INSTRUMENTATION_CODE:|INSTRUMENTATION_STATUS_CODE:|[[:space:]]*at app\.daiyu\.android\.[A-Za-z]+\.|[a-zA-Z0-9.]+(Error|Exception):)' "$report" | cut -c1-180 || true
if [[ "${DB_WORKFLOW:-false}" == true ]]; then
  grep '"stage":"workflow_paint"' db-replay/stages.jsonl || true
fi
test "$outcome" = 0
grep -q '^OK (1 test)' "$report"
grep -q '"stage":"persisted","count":'"$lanes"',' db-replay/stages.jsonl
if [[ "${DB_STORAGE_ONLY:-false}" == true ]]; then
  grep -q '"stage":"storage_setup"' db-replay/stages.jsonl
  grep -q '"stage":"read"' db-replay/stages.jsonl
  exit 0
fi
grep -q '"stage":"switch"' db-replay/stages.jsonl
adb pull /sdcard/Android/data/app.daiyu.android.synthetic/files/db-replay/. db-replay/
if [[ "${DB_RICH:-false}" == true ]]; then
  python3 - <<'PYTHON'
import json, pathlib
root = pathlib.Path('db-replay')
report, = [p for p in root.glob('*.jsonl') if p.name not in ('stages.jsonl', 'motion.jsonl')]
with report.open() as f:
    meta = json.loads(next(f))
    frames = [json.loads(line)['metrics'] for line in f]
assert meta['synthetic_data'] and not meta['production_delivery'] and meta['collector_overflow_count'] == 0
assert len(frames) == meta['frame_count'] and meta['environment']['rich'] is True
rows = meta['environment']['motion']
idx = meta['metric_names'].index('intended_vsync_timestamp_ns')
for row in rows:
    if row['kind'] in ('long_older', 'long_newer'):
        assert row['lane_downs'] == row['strokes'] and 0 <= row['shifted_downs'] <= row['strokes']
    assert any(row['start_ns'] <= frame[idx] < row['end_ns'] for frame in frames)
print('numeric_motion_samples', len(rows), len(frames), meta['framework_dropped_reports'])
PYTHON
fi
