# Private single-lane diagnostics (pf_version 3)

Physical synthetic pair only. Keep the database, trace, process metadata and the
anchor on the isolated handset. Start `one.pbtxt` before the replay. Pass the
handset's whole boot seconds as instrumentation argument `privateClockSeconds`
for `privateIsolation=one_v1`. Stop only the session you started. No atrace app
filter (the compiler tracer would otherwise publish symbols). Check runner,
import, motion, drain, losses, scope coverage and clock receipts before joining.

Use `trace_processor_shell` locally on that handset. Populate the temporary `pf`
table as documented in `join.sql` from **this run only**. Reject duplicate indices,
negative/overlapping component lengths and `pf_synced != 1`; do not suppress
unmatched frames in the denominator. Check clock drift and per-slice coverage,
trace bounds, data-loss counters, uniqueness of app and main/render threads and
candidate multiplicity. FrameTimeline requires unique expected start within
100 us and a unique actual surface frame of the same process and token. Do not
impute missing samples. Expose only aggregate numeric output, not the raw trace.

- `pf_i` FrameMetrics; `u`, `b` exclusive UI and pre-input slices; `n50..58`
  legacy events, new events `n(111+ordinal)`. `pf_at` and `pr_at` share the visit
  origin in us; `pr_id` is the whole call (not restricted to a frame window).
- `pm_i` includes whole calls starting in the slice (`f` sum, `h` maximum, in us;
  nested and **not additive**). `m` counts, `t` us for text measure key
  `1+12*row+4*(path+1)+(change+1)`; absent path/change encoded as ordinal -1.
  In builds with `zc`, `pm_ui=0` also gives the **subset** overlapping the
  previous UI interval: `vc` total, `vx` unattributed, `vK` exclusive kind K,
  all in ns. Require `vx + sum(vK) == vc`; absent when no predecessor is known.
  With `pc_path=1`, verify this partition even at sub-microsecond precision and
  independently intersect adjacent frames on the same clock. `previous_overlap`
  returns None for an unknown or non-adjacent predecessor, not an inferred zero.
  Never add this subset to the previous frame or to the delay. For each slice,
  `zc` counts existing sampler midpoints in [start,end); `ziN` is a visit-local
  sample ordinal (deduplicate across slices), `zoN` the relative offset in us,
  `zwN/zdN/zsN` coarse work, operation and site, `zkN` the overlapping sweep
  kind (-1 gap). These are not CPU costs. Zero samples do not disprove work.
- `pc_i` spans intended vsync to UI end, so a busy predecessor may overlap.
  `c` + source ordinal: reads, +64 global writes, +96 applies, +128 invalidations.
  `c32` enters. Enters and reads are batched at composition end. `ce` first
  invalidations re-entered, `cb` before input, `cr` with direct compiler start,
  `cp` prior matching read observed, `cw` write witnessed, `ca` apply witnessed,
  `cm` additional invalidations; `g` groups by source*100+compiler area (99 unknown).
  `cf/cg/cx` earliest witnessed chain; `fr/fw/fa/fi/fe/fb/fz` read/write/apply/
  invalidate/enter/compiler start/scope end relative to vsync in us. Missing
  observations are unknown. Cold untagged values, off-thread callbacks, indirect
  dependencies, layout/draw-only reads and work outside app UI windows are not
  assigned an invented cause. A change preceding work does not prove cost saved.

- With `pc_path=1`, `jn` counts invalidated scopes entering in the UI slice with a
  nonempty direct compiler body. `jt` is the interval union from body to scope exit,
  clipped at UI end, `jN` splits that union by earliest covering source, `jx` counts
  overlaps. `jm` and `jo` are first and additional source bitsets. The longest
  body (`jl`) and longest explicitly tagged one (`jk`, when present) carry s/g/h/m
  (source/group/site at invalidation/additional sources) and i/e/b/z plus optional
  r/w/a (invalidate/enter/body/clipped exit/read/write/apply, ns relative to input).
  These spans overlap the original site sweep; neither a write nor savings is implied.
  In `pm_ui=1`, `yK` is the first work start relative to input in ns. `qr` equals
  `un137`, actual row executions, not calls to subcompose. `q0..3` are rows inside
  unchanged/edited/added/unknown band calls starting in this slice, `qo` outside.
  Keep the five disjoint; count neither the previous frame nor another row by inference.

Before the frame stream, single-lane instrumentation sends two numeric
`dy_action` records per action over status 2: `iso_cost`, then `iso_step`,
in order from 1 through 11. These replace only the live action logcat calls.
`status.awk` writes them to `stats` between the start and finish receipts.
Require every field of all 22 records to match the independent post-drain
`echo_` lines from logcat. Use `ledger.verify_actions(stats, echoes)` with
all runner stats lines and all prefixed audit lines, in their original order
without line terminators. Compare the prefix on **every** field. Reject
missing, duplicate, reordered or mismatched lines on either side. Do not
substitute echo rows, combine visits, or add action rows to the frame CRC.

The reduced ledger uses `am instrument -w -r` status 2, key `dy_frame`, only
**after** owner drain and the last footprint. Retain each numeric value in wire
order with an LF, including the terminal `dy_rows` record. Run `ledger.verify`
on those bytes before consuming any costs. The CRC32 covers all numbered lines
(including `dy_seq` and LF), not the trailer. Do not recover any ledger records
from logcat. Use `LC_ALL=C awk -v target="$target" -v stats="runner" -f status.awk` on
the raw runner stream, checking both exit codes. Reserve `receipt` for the
emulator fixture, never the handset. Independent visit, collector, window
and action receipts are still required. A passed transport check alone never admits a sample.

`ledger.slow_chains(wire, stats, echoes)` is an optional handset-only reduction.
It verifies both action streams and the entire ledger before using costs. Per
zero-based `pf_w`, `start_` sums the first frames of slow runs, `prior_` their
verified immediate same-window predecessors. A gap, unknown predecessor or new
window breaks continuity. `missing` is not zero cost. Do not add the two sets or
infer savings. `u22/23/24/26/72/90` are exclusive microseconds for table pass,
table row composition/measure, body placement, list composition and row publish.
`q0/1/2/3/qo` count table row executions; `un122` counts replaced message slots.
Only with `pf_earlier=1`, `un152/153/154` count applied non-tail message items
with unknown/same/different previous object in this item slot. Unknown includes
mounts and collected references. These are not unique rows or rendering times.

`ledger.return_starts(wire, stats, echoes, windows)` is also handset-only. Pass
both independently verified committed `nav_phase=3` windows from this replay in
receipt order: `{nav_index: (action_frames, slow_frames)}`. Never derive the
window IDs from the costs. Band 1 (drag) is excluded. Band 2 includes frames
ending on or crossing UP; the first two **post**-UP frames are taken in order
from bands 3..6, not by sorting durations. Band 5 crosses motion end, 6 starts
after it. Subsets overlap: never add their totals. `pf_lead` uses exact drag
starts in [UP-100 ms, UP); on old wire the ambiguous -100000 us bin is unknown.
`first_action` and `second_action` select the first two non-drag frames (including
band 2), while `after_first_action` excludes only the first such frame.
`pf_ttl` supplies the 32 ms decision and nearest-rank P95; an empty bucket has
`p95_missing=1`. The ledger is diagnostic, not a presentation or acceptance gate.

With `pf_rebind=1` only, `pm_ui=1` has one ordered `rbN` mask per m108.
1: earlier rebound; 2: immediately preceding publication was also a rebound
of this visit; 4: both selected renderers' captures known; 8/16: previous/new
route active; 32/64/128: changed publication reader / compression state / either
speech state by identity. Without bit 4 these comparisons are **unknown**. They
cover a subset of remember keys, not value changes or the sole cause of a miss.
256: first matching visit-body read before another publish in this UI slice;
512/1024: that read was requested/authorized. A publish or read is not a commit,
layout, draw or cost. m71 counts creations, m105..108 retained/other/kept/rebound,
m109/110 requested/frozen body reads. `previous_overlap_ns` is only a verified
intersection with prior UI, not a cost to add to input wait or proof of causality.

`ui_samples` and `wait_samples` count validated intervals, including measured
zero input waits. `wait_evidence` counts only positive waits. Both missing
counts are zero for accepted data: invalid/missing app intervals reject the
visit, never shrink its denominator. Missing OS completion and unproven
previous overlap remain independent. Band numbers are not a sort key: a long
motion straddler can precede a shorter frame ending during motion.

With `pf_keys=1` (requires `pf_rebind=1`), `rkN` follows each `rbN` in the
same UI detail. The low 14 bits mean changed, and bits 14..27 independently
indicate a known comparison. In order: saveable state holder, page actions,
media parameters, image loader, assistant, user entrance, gallery, pending
galleries, display request, playing state, preparing state, draft available,
editor generation and live speech. The last three are compared by scalar
value, the others by identity. Request and live speech are context for the
speech keys, not extra content keys. A captured null differs from a cleared
weak reference: the latter gives missing evidence. Never infer Compose equality,
key miss order or time saved from identity. Bits 28 and 29 mean the selected
renderer creation was witnessed and was witnessed in this UI interval,
respectively. Neither `m71` alone nor creation of an ignored renderer suffices.
The raw keys, identities, generation and clock stay off the wire.
