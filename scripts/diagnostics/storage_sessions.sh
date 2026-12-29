#!/usr/bin/env bash
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$(adb get-serialno)" =~ ^emulator-[0-9]+$ ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]]
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 34
lanes=${DB_LANES:-5}
[[ "$lanes" =~ ^(5|10|15|20)$ ]]
[[ "$lanes" == 5 || "${DB_WORKFLOW:-false}" == true ]]
frame_work=${DB_FRAME_WORK:-false}
[[ "$frame_work" == true || "$frame_work" == false ]]
motion_args=()
if [[ "$frame_work" == true ]]; then
  [[ "$lanes" == 5 && "${DB_RICH:-false}" == true && "${DB_WORKFLOW:-false}" == true && "${DB_STORAGE_ONLY:-false}" == false ]]
  motion_args=(-e dbFrameWork true -e dbSeconds 120)
fi
mkdir db-replay
timeout 120 adb install performance-delivery/app-synthetic.apk
timeout 120 adb install -t performance-delivery/tests/platform-test.apk
capture=$(mktemp -d)
report=$capture/instrument
pids=()
cleanup() {
  for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; done
  rm -rf -- "$capture"
}
trap cleanup EXIT
if [[ "${DB_RICH:-false}" == true ]]; then
  # Read only. An absent value uses Android's default; the test checks the
  # process setting as well. Do not repair a bad environment in place.
  scale=$(adb shell settings get global animator_duration_scale | tr -d '\r')
  [[ "$scale" == null || "$scale" =~ ^1(\.0+)?$ ]] || { echo non_default_motion_environment; exit 1; }
fi
# A late logcat -d dump loses the beginning of long 20-lane runs. Subscribe
# before instrumentation on this disposable emulator. Transport fences have a
# separate tag, are never JSON and cannot contribute a draw or a heap sample.
tags=(DaiyuDbReplay)
if [[ "${DB_RICH:-false}" == true ]]; then tags+=(DaiyuMotion DaiyuChatSwitch); fi
for tag in "${tags[@]}"; do
  adb logcat -b main -v raw "$tag:I" DaiyuReplayFence:I '*:S' > "$capture/$tag" &
  pids+=("$!")
done
fence() {
  adb shell log -p i -t DaiyuReplayFence "replay_${1}_$$" || return 1
  local tag pass
  for tag in "${tags[@]}"; do
    for pass in {1..100}; do
      grep -Fxq "replay_${1}_$$" "$capture/$tag" && break
      sleep .05
    done
    grep -Fxq "replay_${1}_$$" "$capture/$tag" || return 1
  done
}
fence begin
outcome=0
target=app.daiyu.android.StorageSessionPressureTest#testParallelStorageSessions
timeout 1000 adb shell am instrument -w -r -e dbSessions "$lanes" -e dbWorkflow "${DB_WORKFLOW:-false}" -e dbStorageOnly "${DB_STORAGE_ONLY:-false}" -e dbRich "${DB_RICH:-false}" -e dbMotion "${DB_RICH:-false}" "${motion_args[@]}" -e class "$target" \
    app.daiyu.android.synthetic.test/androidx.test.runner.AndroidJUnitRunner > "$report" 2>&1 || outcome=$?
fence end || outcome=1
# Still export partial evidence on failure. Never append a second logcat dump:
# repeated timings, lanes and counts must come from the app, not the reader.
stream() {
  awk -v begin="replay_begin_$$" -v end="replay_end_$$" '
    $0 == begin { active=1; next }
    $0 == end { exit }
    active { print }
  ' "$capture/$1"
}
stream DaiyuDbReplay | grep '^{' > db-replay/stages.jsonl || true
if [[ "${DB_RICH:-false}" == true ]]; then
  stream DaiyuMotion | grep '^{' > db-replay/motion.jsonl || true
  # Retain the watchdog's own timings even on a failed switch. Only synthetic
  # replay, fixed phases, numeric counters and flags; never copy stacks or text.
  stream DaiyuChatSwitch | python3 -c '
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
# Instrumentation output may contain arbitrary exception messages. Emit only
# fixed verdicts and known synthetic failure labels; never a stack or message.
# Do not infer a pass from the absence of a recognized failure string. Check
# both status frames, their exact target, count and the terminal result against
# the unfiltered report. A failed verdict must not prevent the raw frame pull.
if ! python3 -B scripts/acceptance/instrumentation_result.py --output "$report" \
    --expected-tests 1 --expected-target "$target"; then
  echo replay_failure=instrumentation_rejected
  outcome=1
fi
tr -d '\r' < "$report" | sed -nE 's/^.*(workflow_(live_draw_missing_[0-9]+|rounds_missing|motion_missing|step_draw_missing|preparing_not_visible)|switch_draw_missing|lost_session|selection_missing|live_heap_over_budget|frame_collection_incomplete|motion_no_frames_[0-9]+|replay_animators_disabled|stop_drain|mixed_duration_short|resend_window_not_drawn|resend_history_not_proven|send_proof_missing|resend_ink_not_drawn|resend_heap_over_budget|thought_ink_missing_[0-9]+|expanded_terminal_missing_[0-9]+|expanded_detail_missing_[0-9]+)$/replay_failure=\1/p'
if [[ "${DB_WORKFLOW:-false}" == true ]]; then
  grep '"stage":"workflow_paint"' db-replay/stages.jsonl || true
fi
if [[ "${DB_RICH:-false}" == true ]]; then
  # The immutable frame header is written before the UI scorecard. Preserve it
  # for failed runs too, but never substitute it for a missing trace or verdict.
  adb pull /sdcard/Android/data/app.daiyu.android.synthetic/files/db-replay/. db-replay/
  python3 scripts/diagnostics/replay_coverage.py db-replay "$lanes" "${DB_WORKFLOW:-false}" "$frame_work"
fi
test "$outcome" = 0
tr -d '\r' < "$report" | grep -Fx 'OK (1 test)'
grep -q '"stage":"persisted","count":'"$lanes"',' db-replay/stages.jsonl
if [[ "${DB_STORAGE_ONLY:-false}" == true ]]; then
  grep -q '"stage":"storage_setup"' db-replay/stages.jsonl
  grep -q '"stage":"read"' db-replay/stages.jsonl
  exit 0
fi
grep -q '"stage":"switch"' db-replay/stages.jsonl
if [[ "${DB_RICH:-false}" != true ]]; then
  adb pull /sdcard/Android/data/app.daiyu.android.synthetic/files/db-replay/. db-replay/
fi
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
