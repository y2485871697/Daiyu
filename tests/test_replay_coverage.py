"""Pure reader tests with invented inputs only. No device or replay artifacts."""
from copy import deepcopy
import importlib.util
from pathlib import Path
import unittest
import zlib

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('coverage_reader', ROOT / 'scripts/diagnostics/replay_coverage.py')
reader = importlib.util.module_from_spec(spec)
spec.loader.exec_module(reader)


class ReplayCoverageTest(unittest.TestCase):
    def setUp(self):
        self.boundary = ('begin', 'end', 'before_report', 'after_report', 'owners_drained', 'persisted', 'fixture_closed')
        self.stages = [dict(stage=s, ns=n + 1, count=20, used=80, committed=120, native_allocated=1)
                       for n, s in enumerate(self.boundary)]
        self.stages.append(dict(stage='live_heap', used=200, count=500))
        self.motion = []
        for i in range(20):
            self.stages.extend([dict(stage='switch', count=i + 1),
                                dict(stage='visit_heap', lane=i, visit=i, samples=24, min_bytes=80, max_bytes=190, gc_windows=0),
                                dict(stage='workflow_paint', lane=i, visit=i), dict(stage='workflow_source', lane=i)])
            self.motion.extend([dict(kind='switch_draw', start_ns=i * 10, draw_ns=i * 10 + 1, end_ns=i * 10 + 2),
                                dict(kind='workflow_wait', lane=i, visit=i),
                                dict(kind='switch_stage', switch=i + 1, phase='click', ms=0),
                                dict(kind='switch_stage', switch=i + 1, phase='first_draw', ms=5)])
        self.env = dict(lanes=20, rich=True, workflow=True, resend=dict(live_peak=200, live_samples=500),
                        motion=deepcopy(self.motion[::4]),
                        workflow_paint=deepcopy([s for s in self.stages if s['stage'] == 'workflow_paint']))
        self.header = dict(environment=self.env, synthetic_data=True, production_delivery=False,
                           collector_overflow_count=0, framework_dropped_reports=0)

    def check(self):
        reader.check(self.stages, self.motion, self.header, 20, True)

    def test_all_readers_agree(self):
        self.check()

    def test_missing_prefix_not_reconstructed_from_raw_report(self):
        del self.motion[:16]
        with self.assertRaisesRegex(ValueError, 'first_draw_coverage'):
            self.check()

    def test_duplicate_visit_is_not_an_extra_sample(self):
        self.motion[1]['visit'] = 1
        with self.assertRaisesRegex(ValueError, 'workflow_visit_coverage'):
            self.check()

    def test_mismatched_clocks_or_paint_are_not_substitutes(self):
        self.env['motion'][0]['draw_ns'] = 9
        with self.assertRaisesRegex(ValueError, 'draw_interval_coverage'):
            self.check()
        self.env['motion'][0]['draw_ns'] = 1
        self.env['workflow_paint'][0]['lane'] = 1
        with self.assertRaisesRegex(ValueError, 'workflow_header_mismatch'):
            self.check()

    def test_missing_boundary_and_over_budget_visit_fail(self):
        next(s for s in self.stages if s['stage'] == 'visit_heap')['max_bytes'] = 350 * 1024 * 1024 + 1
        with self.assertRaisesRegex(ValueError, 'live_heap_over_budget'):
            self.check()
        del self.stages[2]
        with self.assertRaisesRegex(ValueError, 'missing_or_duplicate_before_report'):
            self.check()

    def test_all_sampled_heap_stages_count_even_after_the_live_sampler_stops(self):
        budget = 350 * 1024 * 1024
        for stage in self.boundary:
            with self.subTest(stage=stage):
                row = next(s for s in self.stages if s['stage'] == stage)
                row.update(used=budget, committed=budget * 2, native_allocated=budget * 2)
                self.check()
                row['used'] += 1
                with self.assertRaisesRegex(ValueError, 'stage_heap_over_budget'):
                    self.check()
                row['used'] = 80

    def test_non_boundary_heap_readings_cannot_be_skipped(self):
        row = next(s for s in self.stages if s['stage'] == 'switch')
        row['used'] = 351 * 1024 * 1024
        with self.assertRaisesRegex(ValueError, 'stage_heap_over_budget'):
            self.check()
        row['used'] = True
        with self.assertRaisesRegex(ValueError, 'invalid_stage_heap'):
            self.check()

    def test_heap_during_stop_and_full_persisted_read_is_not_a_live_frame(self):
        for stage in ('stop_requests', 'drain_wait', 'persist_read', 'stop_through_read_heap'):
            with self.subTest(stage=stage):
                self.stages.append(dict(stage=stage, used=350 * 1024 * 1024))
                self.check()
                self.stages[-1]['used'] += 1
                with self.assertRaisesRegex(ValueError, 'stage_heap_over_budget'):
                    self.check()
                self.stages.pop()

    def test_declared_drain_requires_complete_phases_and_verified_rows(self):
        self.env['drain_trace'] = True
        for s in self.stages:
            if 'ns' in s:
                s['ns'] *= 10
        for stage, ns, rows in (('stop_requests', 45, 0), ('drain_wait', 55, 0), ('persist_read', 65, 20)):
            self.stages.append(dict(stage=stage, ns=ns, verified_rows=rows, samples=2, min_bytes=70, max_bytes=90, used=90))
        with self.assertRaisesRegex(ValueError, 'missing_or_duplicate_stop_through_read_heap'):
            self.check()
        self.stages.append(dict(stage='stop_through_read_heap', drain_peak=85, drain_samples=5, used=90))
        self.check()
        self.stages[-1]['used'] = 85
        with self.assertRaisesRegex(ValueError, 'drain_heap_mismatch'):
            self.check()
        self.stages[-1]['used'] = 90
        self.stages[-2]['verified_rows'] = 19
        with self.assertRaisesRegex(ValueError, 'drain_row_coverage'):
            self.check()

    def test_private_snapshot_needs_all_owners_and_heap_through_drain(self):
        source = (ROOT / 'app/src/performanceTest/kotlin/app/daiyu/android/StorageSessionPressureTest.kt').read_text()
        body = source.split('private fun runPrivate(', 1)[1]
        for token in ('val sweeps = if (plan == null && !singleSweep) 20 else 1',
                      'if (singleSweep) check(order == (0 until 20).toList())',
                      'if (plan == null) MixedVisitPlan.verifyFull(probe.rows, driver.popupRows, peaks)',
                      'expected.size == 20 && ctl.activeRunOwners() == expected',
                      'sendPeak = maxOf(sendPeak, phasePeak)', 'sendPeak = maxOf(sendPeak, admitted)',
                      'visits.size == 20 && visits.all { it == sweeps }'):
            self.assertIn(token, body)
        phases = ('live.start()', 'for (sweep in 0 until sweeps)', 'until("stop_drain")',
                  'live.end(evidence, "live")', 'maxOf(evidence.getLong("live_peak"), sendPeak, visitPeak)',
                  'check(wholePeak in 1L..(350L * 1024 * 1024))', 'log("verified_visits=',
                  'if (plan == null && !singleSweep) log("private_pass=1") else log("diagnostic_pass=1")')
        indexes = [body.index(token) for token in phases]
        self.assertEqual(sorted(indexes), indexes)
        self.assertEqual(1, body.count('live.start()'))
        self.assertEqual(1, body.count('live.end('))
        self.assertIn('single == "once20_v1" && plan == null && args.getString("privateEditOnly") == null', source)
        self.assertIn('require(args.getString("privateSweep") == null)', source)
        self.assertIn('val signalled = done.await(45, TimeUnit.SECONDS)', source)
        self.assertIn('check(signalled && accepted)', source)
        self.assertIn('until("private_focus")', body)
        self.assertIn('send_verified=${window.verifiedRows.get()}', body)

    def test_wide_crops_join_the_same_draw_without_resampling_or_relaxing_pixels(self):
        base = ROOT / 'app/src/performanceTest/kotlin/app/daiyu/android'
        source = (base / 'MarkdownAdmissionVisualTest.kt').read_text()
        body = source.split('private fun wideReturn(', 1)[1].split('private fun verifyAndCapture(', 1)[0]
        self.assertEqual(body.count('takeScreenshot()'), 1)
        self.assertEqual(body.count('committed.countDown()'), 2)
        order = ['repeat(3)', 'CountDownLatch(2)', 'if (placed == n)', 'removeOnPreDrawListener',
                 'addTransactionCommittedListener', 'applyTransactionOnDraw(transaction)',
                 'registerFrameCommitCallback', 'committed.await(5,', 'queued && drawn == n && placed == n',
                 'takeScreenshot()', 'shots[0].sameAs(shots[1])', '!shots[0].sameAs(shots[2])', 'wide_solid_']
        self.assertEqual([body.index(x) for x in order], sorted(body.index(x) for x in order))
        for token in ('Thread.sleep', 'invalidate()', 'PixelCopy', 'requestLayout()'):
            self.assertNotIn(token, body)
        for token in ('!rows[i].sameAs(groups[i])', '!ordinary[i].sameAs(groups[i])', 'rejected-wide-$i.png'):
            self.assertIn(token, source)

    def test_local_isolation_has_no_path_to_a_sweep_verdict(self):
        base = ROOT / 'app/src/performanceTest/kotlin/app/daiyu/android'
        source = (base / 'StorageSessionPressureTest.kt').read_text()
        guard = source.split('val isolation = args.getString("privateIsolation")', 1)[1].split('runPrivate(', 1)[0]
        for check in ('handset == null', 'args.getString("privateChatDigest") != null', 'plan == null',
                      'args.getString("privateEditOnly") == null', 'args.getString("privateSweep") == null',
                      'args.getString("privateChatLocalOnly") == "true"', 'IsolationLoad.entries.single'):
            self.assertIn(check, guard)
        path = source.split('if (isolation != null) {', 1)[1].split('if (InstrumentationRegistry', 1)[0]
        self.assertLess(path.index('PrivateIsolation('), path.index('return'))
        isolation = (base / 'PrivateIsolation.kt').read_text()
        for token in ('HISTORY("history_v1", 0)', 'LITERAL("literal_v1", 0)', 'SETTLED("settled_v1", 0)',
                      'ONE("one_v1", 1)', 'TWENTY("twenty_v1", 20)', 'val c = chats.first()',
                      'row.status == RunStatus.COMPLETED', 'expected.size == load.live', 'ctl.activeRunOwners() == expected',
                      'sessions.all { it.drained.count == 0L }', 'runtime_history_frames=0', 'isolation_recorded=1'):
            self.assertIn(token, isolation)
        for marker in ('private_pass=', 'diagnostic_pass=', 'paint_passed=', 'motion_passed=', 'System.gc('):
            self.assertNotIn(marker, isolation)
        self.assertNotIn('chats.last()', isolation)
        self.assertIn('chats.none { it.id == row.id }', isolation)
        self.assertNotIn('getDeclaredField("pendingTextSend")', isolation)
        self.assertIn('getDeclaredMethod("composerInputIdle")', isolation)
        host = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        self.assertIn('private fun composerInputIdle() = controller.textSendState() == null && pendingTextSend == null', host)
        ordered = ['motion.switchPane(parking', 'footprint(0)', 'for (lane in 1 until load.live)', 'start(0)',
                   'footprint(1)', 'idle.invoke(host) == true && ctl.textSendState() == null', 'check(editorIdle)',
                   'reportFrames = record(c, ledger)', 'footprint(2)', 'frames_drained=1', 'heap.end(evidence', 'footprint(3)',
                   'Thread.sleep(5_000L)', 'footprint(4)', 'reportFrames()', 'isolation_recorded=1']
        for token in ('trackCollections = true', 'if (observed > 0)', 'iso_gc_low=', 'iso_gc_last=',
                      'iso_used=', 'iso_committed=', 'iso_native=', 'iso_pss_kib=', 'iso_before=', 'iso_after='):
            self.assertIn(token, isolation)
        self.assertEqual(sorted(map(isolation.index, ordered)), list(map(isolation.index, ordered)))
        self.assertIn('val ledger = if (load == IsolationLoad.ONE) PrivateFrameLedger() else null', isolation)
        after = isolation.split('val recorded = motion.intervals', 1)[1].split('fun run(load:', 1)[0]
        self.assertIn('return { if (ledger != null) { val output = PrivateFrameOutput(driver) '
                      'collector.reportLedger(recorded, ledger, sites, output::row) output.finish() } }', ' '.join(after.split()))
        self.assertEqual(1, isolation.count('collector.reportLedger('))
        ledger = (base / 'PrivateFrameLedger.kt').read_text()
        self.assertIn("detail(index, 'b', emit, sites, intended, range.input, carry)", ledger)
        self.assertIn('minOf(end, prior.drawEnd)', ledger)
        self.assertIn('maxOf(start, from, prior.input)', ledger)
        self.assertIn("check(prefix == 'b' && gap >= 0L)", ledger)
        self.assertIn('sites.appendTo(line, from, until, ::winnerAt)', ledger)
        sites = (base / 'PrivateFrameSites.kt').read_text()
        self.assertEqual(1, sites.count('ui.stackTrace'))
        self.assertIn('LockSupport.parkNanos(64_000_000L)', sites)
        self.assertIn('check(done && !worker.isAlive)', sites)
        self.assertIn('stamps[i] < until', sites)
        wire = (base / 'PrivateFrameOutput.kt').read_text()
        self.assertIn('Thread.currentThread() !== Looper.getMainLooper().thread', wire)
        self.assertEqual(1, wire.count('driver.sendStatus('))
        self.assertNotIn('Log.', wire)
        stats = (base / 'PrivateVisitStats.kt').read_text()
        for token in ('if (actionSamples > 0)', 'iso_cost=', 'iso_spent_rows=', 'iso_spent_cells=',
                      'iso_index_fields=', 'iso_display_fields=', 'iso_index_buffers=', 'iso_display_buffers=',
                      'iso_checkpoint_buffers=', 'iso_all_buffers=', 'iso_action_peak='):
            self.assertIn(token, stats)
        self.assertLess(isolation.index('stats.openAction()'), isolation.index('        action()'))
        self.assertLess(isolation.index('        action()'), isolation.index('stats.closeAction(step, counts)'))
        self.assertLess(isolation.index('collector.close()'), isolation.index('collector.isolationWindows('))
        motion = (base / 'ComplexMotionReplay.kt').read_text().split('fun isolationCycle(', 1)[1].split('fun cycle(', 1)[0]
        for token in ('repeat(2) { lap', 'drag(false, direction == 1, 85L)', 'row.getInt("lane_downs") == 4',
                      'segment("settings_enter", 900)', 'target = .40f', 'target = .65f'):
            self.assertIn(token, motion)
        self.assertNotIn('while (', motion)

    def test_collection_samples_must_belong_to_a_real_window(self):
        row = next(s for s in self.stages if s['stage'] == 'visit_heap')
        row.update(gc_low_bytes=90, gc_last_bytes=100, gc_last_committed=150)
        with self.assertRaisesRegex(ValueError, 'unobserved_collection_sample'):
            self.check()
        row['gc_windows'] = 2
        self.check()
        row['gc_last_committed'] = 99
        with self.assertRaisesRegex(ValueError, 'invalid_collection_range'):
            self.check()

    def test_runner_verdict_uses_unfiltered_report_and_exact_target_before_exit(self):
        script = (ROOT / 'scripts/diagnostics/storage_sessions.sh').read_text()
        self.assertIn('target=app.daiyu.android.StorageSessionPressureTest#testParallelStorageSessions', script)
        self.assertIn('-e class "$target"', script)
        verdict = script.index('if ! python3 -B scripts/acceptance/instrumentation_result.py --output "$report"')
        gate = script.index('test "$outcome" = 0', verdict)
        self.assertIn('--expected-tests 1 --expected-target "$target"; then', script[verdict:gate])
        self.assertIn('replay_failure=instrumentation_rejected\n  outcome=1\nfi', script[verdict:gate])
        self.assertIn('adb pull ', script[verdict:gate])

    def test_cloud_motion_work_is_one_guarded_synthetic_shard(self):
        flow = (ROOT / '.github/workflows/build.yml').read_text()
        runner = (ROOT / 'scripts/diagnostics/storage_sessions.sh').read_text()
        matrix = """inputs.database_replay_shard != 'all' && '[{"storage_only":"workflow5","lanes":5}]'"""
        self.assertIn(matrix, flow)
        self.assertIn("DB_FRAME_WORK: ${{ inputs.database_replay_shard == 'motion-work5' }}", flow)
        gate = runner[runner.index('frame_work=${DB_FRAME_WORK:-false}'):runner.index('adb install')]
        self.assertIn('"$lanes" == 5', gate)
        self.assertIn('"${DB_RICH:-false}" == true', gate)
        self.assertIn('motion_args=(-e dbFrameWork true -e dbSeconds 120)', gate)
        self.assertIn('"${motion_args[@]}" -e class "$target"', runner)
        self.assertNotIn('privateChatDigest', runner)
        self.assertNotIn('dbArchiveLoad', runner)

    def test_motion_work_matches_raw_rows_without_substituting_driver_return(self):
        ms = 1_000_000
        windows = [dict(kind='release', start_ns=100*ms, drag_ns=120*ms, release_ns=220*ms,
                        returned_ns=300*ms, end_ns=400*ms),
                   dict(kind='settings_enter', start_ns=500*ms, end_ns=620*ms),
                   dict(kind='long_older', start_ns=800*ms, end_ns=900*ms),
                   dict(kind='release', start_ns=940*ms, end_ns=1020*ms, release_evidence_missing=True)]
        frames = [dict(type='frame', index=i, metrics=[at*ms, total*ms]) for i, (at, total) in enumerate(
            [(110, 35), (150, 40), (180, 40), (182, 40), (228, 60), (490, 33), (810, 33), (970, 34)])]
        peaks = [dict(motion_index=w, band=b, frame_index=i, starts_before_boundary=before, work_status='captured',
                      before_ui_overlap={}, in_ui_overlap={}) for w, b, i, before in (
            (0, 'drag', 1, True), (0, 'crosses_release', 2, True), (0, 'after_release', 4, False),
            (1, 'entry', 5, True), (2, 'window', 6, False))]
        work = dict(schema='daiyu.synthetic.motion_work.v1', heap_acceptance=False, span_count=20,
                    omitted_spans=0, peaks=peaks)
        header = dict(synthetic_data=True, business_acceptance=False, production_delivery=False, frame_count=len(frames),
                      metric_names=['intended_vsync_timestamp_ns', 'total_duration_ns'],
                      environment=dict(lanes=5, rich=True, workflow=True, expanded=False, send_pressure=False,
                                       slow_frame_work=work, motion=windows))
        reader.check_motion_work(header, frames)
        peaks[2]['frame_index'] = 3
        with self.assertRaisesRegex(ValueError, 'motion_work_peak_mismatch'):
            reader.check_motion_work(header, frames)
        del header['environment']['slow_frame_work']
        with self.assertRaisesRegex(ValueError, 'motion_work_missing'):
            reader.check_motion_work(header, frames)

    def test_skipped_workflow_and_paired_ui_slices_are_independently_verified(self):
        ms = 1_000_000
        windows = [dict(kind='workflow_live', start_ns=100*ms, end_ns=205*ms),
                   dict(kind='settings_enter', start_ns=210*ms, end_ns=300*ms),
                   dict(kind='long_older', start_ns=310*ms, end_ns=380*ms)]
        metrics = ['intended_vsync_timestamp_ns', 'total_duration_ns', 'unknown_delay_ns',
                   'input_handling_ns', 'animation_ns', 'layout_measure_ns', 'draw_ns']
        frames = [dict(type='frame', index=i, metrics=[v*ms for v in timing]) for i, timing in enumerate(
            [(185, 45, 27, 0, 2, 2, 3), (320, 36, 0, 0, 1, 2, 3)])]
        entry = dict(motion_index=1, band='entry', frame_index=0, starts_before_boundary=True,
                     work_status='workflow_gap', estimated_input_ns=212*ms, estimated_draw_end_ns=219*ms,
                     before_ui_overlap=None, in_ui_overlap={'draw_geometry': [1, 2*ms]})
        other = dict(motion_index=2, band='window', frame_index=1, starts_before_boundary=False,
                     work_status='captured', estimated_input_ns=320*ms, estimated_draw_end_ns=326*ms,
                     before_ui_overlap={}, in_ui_overlap={})
        work = dict(schema='daiyu.synthetic.motion_work.v2', heap_acceptance=False, span_count=20,
                    omitted_spans=0, workflow_capture_gaps_ns=[[111*ms, 200*ms]], peaks=[entry, other])
        header = dict(synthetic_data=True, business_acceptance=False, production_delivery=False,
                      frame_count=len(frames), metric_names=metrics, environment=dict(lanes=5, rich=True,
                      workflow=True, expanded=False, send_pressure=False, slow_frame_work=work, motion=windows))
        reader.check_motion_work(header, frames)
        with self.assertRaisesRegex(ValueError, 'workflow_gap_reported_as_work'):
            entry['before_ui_overlap'] = {}
            reader.check_motion_work(header, frames)
        with self.assertRaisesRegex(ValueError, 'motion_work_gap_status'):
            entry['work_status'] = 'captured'
            reader.check_motion_work(header, frames)
        with self.assertRaisesRegex(ValueError, 'invalid_workflow_capture_gap'):
            work['workflow_capture_gaps_ns'][0][1] = 208*ms
            reader.check_motion_work(header, frames)

    def test_extra_drain_observation_cannot_hide_a_peak(self):
        self.stages.append(dict(stage='drain_overlap', used=350 * 1024 * 1024))
        self.check()
        self.stages[-1]['used'] += 1
        with self.assertRaisesRegex(ValueError, 'stage_heap_over_budget'):
            self.check()

    def test_late_first_draw_still_fails(self):
        self.motion[3]['ms'] = 12000
        with self.assertRaisesRegex(ValueError, 'first_draw_deadline'):
            self.check()


class PrivateLedgerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        spec = importlib.util.spec_from_file_location('ledger', ROOT / 'scripts/private-frame/ledger.py')
        cls.ledger = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.ledger)

    def setUp(self):
        self.rows = ['pc_version=1 pc_installed=1 pc_capacity=0 pc_boot_lost=0 pc_lost=0 pc_errors=0',
                     'pf_synced=1 pf_malformed=0', 'pf_version=3 pf_lost=0 pf_compose_errors=0',
                     'pc_i=83', 'pm_i=83 pm_ui=1',
                     'pf_i=83 pf_status=0 pf_in=0 pf_en=12345 pf_ttl=32000000 pf_s=0',
                     'pc_i=84', 'pm_i=84 pm_ui=0', 'pm_i=84 pm_ui=1',
                     'pf_i=84 pf_status=0 pf_in=1 pf_en=14567 pf_ttl=32000001 pf_s=1',
                     'pr_id=6 pr_at=555 pr_us=123', 'pr_count=1',
                     'pf_count=2 pf_slow=1 pf_invalid=0 pf_missing=0']

    @staticmethod
    def wire(rows):
        body = ''.join(f'{s} dy_seq={i}\n' for i, s in enumerate(rows, 1)).encode('ascii')
        return body + f'dy_rows={len(rows)} dy_bytes={len(body)} dy_crc={zlib.crc32(body)}\n'.encode('ascii')

    def test_both_slice_shapes_and_inclusive_cutoff(self):
        self.assertEqual((13, 2, 1), self.ledger.verify(self.wire(self.rows)))

    def test_binding_witness_is_optional_for_old_wire_and_exact_for_new_ui_only(self):
        rows = self.rows.copy()
        rows[0] += ' pc_path=1'
        for i in (3, 6):
            rows[i] += ' cr=0 jn=0 jx=0 jt=0 jm=0 jo=0'
        for i in (4, 8):
            rows[i] += ' qr=0 qo=0 q0=0 q1=0 q2=0 q3=0'
        rows[4] += ' m108=2 y108=0 m109=1'
        rows[5] += ' pf_tn=1000 pf_c=-1 pf_prev=-1'
        rows[7] += ' vc=1 vx=0 v12=1 m108=2'
        rows[9] += ' pf_tn=13344 pf_c=0 pf_prev=32000 pf_gap=12'
        self.assertEqual((13, 2, 1), self.ledger.verify(self.wire(rows)))
        rows[2] += ' pf_rebind=1'
        # Unknown capture, then a witnessed live read of a new active binding.
        rows[4] += ' rb0=0 rb1=1847'
        self.assertEqual((13, 2, 1), self.ledger.verify(self.wire(rows)))
        for i, old, new in [(2, ' pf_rebind=1', ''), (2, 'pf_rebind=1', 'pf_rebind=2'),
                            (4, ' rb0=0', ''), (4, 'rb1=', 'rb2='), (4, 'm109=1', 'm110=1'),
                            (4, 'rb0=0', 'rb0=2'), (4, 'rb0=0', 'rb0=32'), (4, 'rb0=0', 'rb0=512'),
                            (4, 'rb0=0', 'rb0=2048'), (4, 'rb1=1847', 'rb1=0'), (4, ' y108=0', ''),
                            (7, 'vx=0', 'vx=0 rb0=0'), (5, 'pf_tn=1000', 'pf_tn=1000 rb0=0'),
                            (4, 'rb0=0', 'rb0=1280 m110=1'), (2, 'pf_rebind=1', 'pf_rebind=0')]:
            changed = rows.copy()
            changed[i] = rows[i].replace(old, new)
            with self.subTest(old=old, new=new), self.assertRaises(ValueError):
                self.ledger.verify(self.wire(changed))

    def test_path_does_not_count_nested_or_prior_work_twice(self):
        rows = self.rows.copy()
        rows[0] += ' pc_path=1'
        rows[3] += (' cr=2 jn=2 jx=1 jt=8000 jm=6 jo=0 j1=8000 jls=1 jlg=36 jlh=-1'
                    ' jlm=0 jli=-3 jle=500 jlb=1000 jlz=9000')
        rows[4] += ' qr=4 qo=1 q0=0 q1=1 q2=2 q3=0 m100=1 y100=444'
        rows[5] += ' un137=4 pf_tn=1000 pf_c=-1 pf_prev=-1'
        rows[6] += ' cr=1 jn=0 jx=0 jt=0 jm=0 jo=0'
        rows[7] += ' vc=1 vx=0 v12=1'
        rows[8] += ' qr=0 qo=0 q0=0 q1=0 q2=0 q3=0'
        rows[9] += ' pf_tn=13344 pf_c=0 pf_prev=32000 pf_gap=12'
        self.assertEqual((13, 2, 1), self.ledger.verify(self.wire(rows)))
        for i, old, new in [(3, 'jt=8000', 'jt=9000'), (3, 'jlz=9000', 'jlz=13000'),
                            (3, 'jle=500', 'jle=-1'), (3, 'jlh=-1', 'wrong=0'),
                            (4, 'q0=0', 'q0=1'), (4, 'y100=444', 'y100=12345'),
                            (5, 'un137=4', 'un137=3'), (6, 'jm=0', 'jm=4'),
                            (7, 'vx=0', 'vx=1'), (9, 'pf_gap=12', 'pf_gap=11')]:
            changed = rows.copy()
            changed[i] = rows[i].replace(old, new)
            with self.subTest(old=old), self.assertRaises(ValueError):
                self.ledger.verify(self.wire(changed))

    def test_slow_onsets_pair_only_once_with_a_verified_same_window_predecessor(self):
        actions = [f'iso_{kind}={i} iso_n=1' for i in range(1, 12) for kind in ('cost', 'step')]
        stats = ['runner=1', *actions, 'runner=0', 'test_ok=1', 'runner=-1']
        echoes = [' '.join('echo_' + field for field in line.split()) for line in actions]
        rows = self.rows[:3]
        rows[0] += ' pc_path=1'
        rows[2] += ' pf_earlier=1'
        # The second slow frame is not another onset. Index 5 is absent; 7
        # changes window. No predecessor is inferred across either boundary.
        for index, window, slow, us in [(2, 0, 0, 6), (3, 0, 1, 8), (4, 0, 1, 400),
                                         (6, 0, 1, 10), (7, 1, 1, 11)]:
            prior = 'pf_c=-1 pf_prev=-1' if index in (2, 6) else 'pf_c=0 pf_prev=32000 pf_gap=33000'
            rows += [f'pc_i={index} jn=0 jx=0 cr=0 jt=0 jm=0 jo=0',
                     f'pm_i={index} pm_ui=1 qr=1 qo=0 q0=0 q1=1 q2=0 q3=0',
                     f'pf_i={index} pf_w={window} pf_tn={index * 33000000} pf_status=0 pf_in=0 '
                     f'pf_en=5000000 pf_ttl={32000000 + slow} pf_s={slow} {prior} un137=1 u22={us} '
                     f'un122=2 un152=3 un153=4 un154=5 u90=12']
        rows += ['pr_count=0', 'pf_count=5 pf_slow=4 pf_invalid=0 pf_missing=0']
        analyze = self.ledger.slow_chains
        wire = self.wire(rows)
        result = analyze(wire, stats, echoes)
        self.assertEqual({0, 1}, set(result))
        self.assertEqual([4, 3, 2, 2, 1, 1], [result[0][k] for k in
                         ('frames', 'slow', 'chains', 'longest', 'paired', 'missing')])
        self.assertEqual([6, 18, 1, 2, 4, 6, 8, 10, 24], [result[0][k] for k in
                         ('prior_u22', 'start_u22', 'prior_q1', 'start_q1', 'start_un122',
                          'start_un152', 'start_un153', 'start_un154', 'start_u90')])
        self.assertEqual(1, result[1]['missing'])
        self.assertNotIn('prior_u22', result[1])
        self.assertNotIn('pf_tn', str(result))
        self.assertNotIn('pf_i', str(result))
        with self.assertRaisesRegex(ValueError, 'action disagreement'):
            analyze(wire, stats, echoes[::-1])
        with self.assertRaisesRegex(ValueError, 'wire integrity'):
            analyze(wire.replace(b'u22=6', b'u22=7'), stats, echoes)
        with self.assertRaisesRegex(ValueError, 'missing window'):
            analyze(self.wire([r.replace(' pf_w=0', '') for r in rows]), stats, echoes)
        old = [r.split(' un152=')[0].replace(' pf_earlier=1', '') for r in rows]
        self.assertNotIn('start_un152', analyze(self.wire(old), stats, echoes)[0])

    def test_previous_ui_delay_is_not_the_previous_total_or_the_current_work(self):
        overlap = self.ledger.previous_overlap
        ms = 1_000_000
        previous = dict(pf_i=70, pf_tn=10*ms, pf_in=19*ms, pf_en=44*ms, pf_ttl=55*ms)
        current = dict(pf_i=71, pf_tn=26*ms, pf_in=30*ms, pf_c=25000, pf_prev=55000,
                       pf_gap=16000, pf_en=36*ms, pf_ttl=39*ms)
        pre = dict(vc=25*ms, vx=4*ms, v61=21*ms)
        self.assertEqual(25*ms, overlap(previous, current, pre))
        self.assertIsNone(overlap(dict(previous, pf_i=69), current, pre))
        self.assertIsNone(overlap(None, current, pre))
        self.assertIsNone(overlap(previous, dict(pf_i=71, pf_tn=26*ms, pf_in=30*ms, pf_c=-1, pf_prev=-1), {}))
        early = dict(previous, pf_in=ms, pf_en=16*ms)
        self.assertEqual(0, overlap(early, dict(current, pf_c=0), dict(vc=0, vx=0)))
        for ns in (24*ms, 25*ms+1, 28*ms, 30*ms):
            with self.subTest(ns=ns), self.assertRaisesRegex(ValueError, 'intersection'):
                overlap(previous, dict(current, pf_c=ns // 1000), dict(vc=ns, vx=ns))
        with self.assertRaisesRegex(ValueError, 'partition'):
            overlap(previous, current, dict(pre, v60=1))

    def test_transport_rejects_loss_duplication_reorder_mutation_and_truncation(self):
        wire = self.wire(self.rows)
        lines = wire.splitlines(keepends=True)
        for bad in (wire[:-1], wire[:-40], wire.replace(b'pr_us=123', b'pr_us=124'),
                    wire.replace(lines[6], b''), wire.replace(lines[6], lines[6] * 2),
                    wire.replace(lines[6]+lines[7], lines[7]+lines[6]), wire + lines[-1]):
            with self.assertRaises(ValueError):
                self.ledger.verify(bad)

    def test_correct_checksum_cannot_hide_an_incomplete_or_wrong_source(self):
        for i in range(len(self.rows)):
            with self.subTest(omit=i), self.assertRaises(ValueError):
                self.ledger.verify(self.wire(self.rows[:i]+self.rows[i+1:]))
        for old, new in [('pc_i=84', 'pc_i=83'), ('pc_i=84', 'pc_i=84 pc_overflow=1'),
                         ('pm_i=84 pm_ui=0', 'pm_i=84 pm_ui=1'), ('pm_i=83', 'pm_i=83 pm_overflow=1'),
                         ('pf_ttl=32000000', 'pf_ttl=32000001'), ('pr_count=1', 'pr_count=2'),
                         ('pf_lost=0', 'pf_lost=1'), ('pf_synced=1', 'pf_synced=0'),
                         ('pf_status=0', 'pf_status=4'), ('pc_i=84', 'pc_i=84 pc_i=84'),
                         ('pc_i=84', 'pc_i=84 text=private'), ('pf_en=14567', 'pf_en=0')]:
            with self.subTest(change=new), self.assertRaises(ValueError):
                self.ledger.verify(self.wire([r.replace(old, new) for r in self.rows]))

    def _return_rows(self, rebind=False):
        header = 'pf_version=3 pf_lost=0 pf_compose_errors=0'
        if rebind:
            header += ' pf_rebind=1'
        rows = [
            'pc_version=1 pc_installed=1 pc_capacity=0 pc_boot_lost=0 pc_lost=0 pc_errors=0 pc_path=1',
            'pf_synced=1 pf_malformed=0', header,
        ]
        frames = [
            (31, 2, 40_000_000), (31, 3, 10_000_000), (31, 5, 50_000_000),
            (47, 1, 15_000_000), (47, 2, 35_000_000),
            (47, 3, 12_000_000), (47, 6, 60_000_000),
        ]
        previous_total = None
        for index, (window, band, total) in enumerate(frames, 20):
            scope = f'pc_i={index} cr=0 jn=0 jx=0 jt=0 jm=0 jo=0'
            detail = (f'pm_i={index} pm_ui=1 qr=1 qo=0 q0=1 q1=0 q2=0 q3=0 '
                      'm105=1 m106=1 m107=1 m108=1 y108=0')
            if rebind:
                mask = 2047 if index == 20 else 1
                detail += f' rb0={mask}'
                if mask & 512:
                    detail += ' m109=1'
            carry = -1 if previous_total is None else 0
            predecessor = -1 if previous_total is None else previous_total // 1000
            gap = '' if previous_total is None else ' pf_gap=33000'
            input_delay = 1_000_000 if index == 22 else 0
            draw_end = 10_000_000 + input_delay
            frame = (f'pf_i={index} pf_w={window} pf_b={band} pf_rel=999999 '
                     f'pf_status=0 pf_in={input_delay} pf_en={draw_end} pf_tn={1_000_000_000 + (index - 20) * 33_000_000} '
                     f'pf_ttl={total} pf_s={int(total > 32_000_000)} pf_c={carry} '
                     f'pf_prev={predecessor}{gap} un137=1')
            if band == 1:
                frame = frame.replace('pf_rel=999999', 'pf_rel=-100000')
                if rebind:
                    frame += ' pf_lead=1'
            if index == 22:
                rows.extend([scope, 'pm_i=22 pm_ui=0 vc=0 vx=0', detail, frame])
            else:
                rows.extend([scope, detail, frame])
            previous_total = total
        rows += ['pr_count=0', 'pf_count=7 pf_slow=4 pf_invalid=0 pf_missing=0']
        return rows

    @staticmethod
    def _receipts():
        actions = [f'iso_{kind}={i} iso_n=1'
                   for i in range(1, 12) for kind in ('cost', 'step')]
        return (['runner=1', *actions, 'runner=0', 'test_ok=1', 'runner=-1'],
                [' '.join('echo_' + field for field in line.split()) for line in actions])

    def test_return_starts_uses_dynamic_windows_and_excludes_drag(self):
        stats, echoes = self._receipts()
        result = self.ledger.return_starts(
            self.wire(self._return_rows()), stats, echoes,
            {31: (3, 2), 47: (3, 2)})
        self.assertEqual([31, 47], list(result))
        first, second = result[31], result[47]
        for bucket, p95 in ((first, 50_000_000), (second, 60_000_000)):
            self.assertEqual(3, bucket['frames'])
            self.assertEqual(2, bucket['slow'])
            self.assertEqual(3, bucket['m105'])
            self.assertEqual(3, bucket['m106'])
            self.assertEqual(3, bucket['m107'])
            self.assertEqual(3, bucket['m108'])
            self.assertEqual([3, 3, 0, 0, 0, 0],
                             [bucket[key] for key in ('qr', 'q0', 'q1', 'q2', 'q3', 'qo')])
            self.assertEqual(p95, bucket['p95_ns'])
            self.assertEqual(1, bucket['p95_over_32ms'])
            self.assertEqual(30_000_000, bucket['ui_ns'])
        self.assertEqual(1_000_000, first['wait_ns'])
        self.assertEqual(0, second['wait_ns'])
        self.assertEqual(1, first['wait_evidence'])
        self.assertEqual(0, first['drag_frames'])
        self.assertEqual(1, second['drag_frames'])
        self.assertEqual(1, second['drag_boundary_unknown'])
        self.assertEqual(0, second['drag_last100']['frames'])
        self.assertEqual(0, first['budget'])
        self.assertEqual(10_000_000, first['first_after_up']['duration_ns'])
        self.assertEqual(50_000_000, first['second_after_up']['duration_ns'])
        self.assertEqual(1, first['cross_up']['frames'])
        self.assertEqual(1, first['first_after_up']['frames'])
        self.assertEqual(1, first['second_after_up']['frames'])
        self.assertEqual(1, first['motion_straddle']['frames'])
        self.assertEqual(1, second['after_motion']['frames'])
        self.assertEqual(1, first['previous_overlap_missing'])
        self.assertEqual(0, second['previous_overlap_missing'])
        self.assertNotIn('rebind_bits', first)
        self.assertNotIn('pf_i', str(result))
        self.assertNotIn('pf_tn', str(result))

    def test_return_starts_counts_declared_rebind_bits_without_inference(self):
        stats, echoes = self._receipts()
        result = self.ledger.return_starts(
            self.wire(self._return_rows(rebind=True)), stats, echoes,
            {31: (3, 2), 47: (3, 2)})
        self.assertEqual(3, result[31]['rebind_bits'][1])
        self.assertEqual(1, result[31]['cross_up']['m109'])
        self.assertEqual(0, result[31]['first_after_up']['m109'])
        self.assertEqual(1, result[47]['drag_last100']['frames'])
        self.assertEqual(0, result[47]['drag_boundary_unknown'])
        self.assertEqual(0, result[47]['rebind_bits'][4])
        for bit in (2, 4, 8, 16, 32, 64, 128, 256, 512, 1024):
            self.assertEqual(1, result[31]['rebind_bits'][bit])
        self.assertNotIn('rebind_bits', self.ledger.return_starts(
            self.wire(self._return_rows()), stats, echoes,
            {31: (3, 2), 47: (3, 2)})[31])
        changed = self._return_rows()
        changed[5] = changed[5].replace('pf_rel=999999', 'pf_rel=1')
        self.assertEqual(result[31]['p95_ns'], self.ledger.return_starts(
            self.wire(changed), stats, echoes, {31: (3, 2), 47: (3, 2)})[31]['p95_ns'])

    def test_only_selected_rebound_pairs_supply_key_changes_and_creation(self):
        stats, echoes = self._receipts()
        def analyze(data):
            return self.ledger.return_starts(self.wire(data), stats, echoes, {31: (3, 2), 47: (3, 2)})
        rows = self._return_rows(rebind=True)
        self.assertNotIn('inputs', analyze(rows)[31])
        rows[2] += ' pf_keys=1'
        full = (1 << 28) | (0x3fff << 14)
        first = full | (1 << 29) | 2 | 512 | 8192
        partial = full & ~(4 << 14)  # cleared non-null media; all other comparisons known
        for pos, row in enumerate(rows):
            if ' rb0=' in row:
                i = int(row.split()[0].split('=')[1])
                rows[pos] += ' rk0=' + str({20: first, 21: partial, 23: full | 4, 25: full | 8}.get(i, 0))
        a, b = analyze(rows).values()
        self.assertEqual((1, 1), (a['created_here'], a['creation_missing']))
        self.assertEqual(1, a['first_action']['inputs']['actions']['changed'])
        self.assertEqual(1, a['cross_up']['inputs']['playing']['changed'])
        self.assertEqual(0, a['first_after_up']['inputs']['playing']['changed'])
        self.assertEqual(0, a['first_action']['inputs']['preparing']['changed'])
        self.assertEqual(1, a['first_action']['inputs']['live']['changed'])
        self.assertEqual(1, a['second_action']['inputs']['media']['missing'])
        self.assertEqual(0, a['second_action']['inputs']['request']['missing'])
        self.assertEqual(2, a['after_first_action']['frames'])
        self.assertEqual({'changed': 0, 'missing': 2}, b['inputs']['media'])
        self.assertEqual(1, b['drag_last100']['inputs']['media']['changed'])
        self.assertEqual(1, b['first_after_up']['inputs']['loader']['changed'])
        self.assertEqual(0, b['first_action']['created_here'])
        self.assertEqual(1, b['first_action']['creation_missing'])
        self.assertNotIn('rk0', str(a))
        for old, new in [(' pf_keys=1', ''), ('pf_keys=1', 'pf_keys=2'), ('pf_keys=1', 'pf_keys=0'),
                         ('rk0=', 'rk1='), ('pm_ui=0', 'pm_ui=0 rk0=0'), ('pf_i=20 ', 'pf_i=20 rk0=0 '),
                         ('pf_i=20 ', 'pf_i=20 pf_keys=1 '), ('pf_lead=1', ''),
                         ('pm_ui=0', 'pm_ui=0 pf_lead=1'), ('pf_rel=-100000', 'pf_rel=-100001'),
                         ('pf_b=3 ', 'pf_b=3 pf_lead=1 '), (f' rk0={first}', '')]:
            with self.subTest(field=new), self.assertRaises(ValueError):
                analyze([r.replace(old, new) for r in rows])
        for invalid in (-1, 1 << 30, 1 << 29, full, (1 << 28) | 1,
                        first & ~(512 << 14), first & ~(1 << 27)):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                analyze([r.replace(f'rk0={first}', f'rk0={invalid}') for r in rows])

    def test_read_counts_are_local_to_their_own_return_not_the_rebound_count(self):
        stats, echoes = self._receipts()
        rows = self._return_rows(rebind=True)
        # A requested but denied read, an unrequested read during drag,
        # then two frozen reads (only the first witnesses a rebound).
        changes = {21: 'rb0=769 m109=1', 23: 'rb0=257 m110=1',
                   25: 'rb0=257 m110=2', 26: 'rb0=1 m109=1'}
        for i, row in enumerate(rows):
            for index, fields in changes.items():
                if row.startswith(f'pm_i={index} pm_ui=1 '):
                    rows[i] = row.replace('rb0=1', fields)
        def analyze(data):
            return self.ledger.return_starts(self.wire(data), stats, echoes, {31: (3, 2), 47: (3, 2)})
        first, second = analyze(rows).values()
        for bucket, reads in ((first, (2, 0)), (second, (1, 2)),
                              (first['first_after_up'], (1, 0)), (first['second_after_up'], (0, 0)),
                              (second['first_after_up'], (0, 2)), (second['second_after_up'], (1, 0)),
                              (second['drag_last100'], (0, 1))):
            self.assertEqual(reads, (bucket['m109'], bucket['m110']))
            self.assertEqual((bucket['frames'], 0, bucket['frames'], 0),
                             (bucket['ui_samples'], bucket['ui_missing'],
                              bucket['wait_samples'], bucket['wait_missing']))
        self.assertEqual(0, second['wait_ns'])
        self.assertEqual(0, second['wait_evidence'])
        for bucket, witness in ((first['cross_up'], (1, 1, 1)),
                                (first['first_after_up'], (1, 1, 0)),
                                (second['first_after_up'], (1, 0, 0)),
                                (second['second_after_up'], (0, 0, 0))):
            self.assertEqual(witness, tuple(bucket['rebind_bits'][b] for b in (256, 512, 1024)))
        empty = first['after_motion']
        self.assertEqual((0, 0, 1), (empty['ui_samples'], empty['wait_samples'], empty['p95_missing']))
        for bad in ('rb0=257 m109=2', 'rb0=1281 m110=2'):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                analyze([r.replace(changes[25], bad) for r in rows])

    def test_return_order_follows_starts_not_straddler_completion_times(self):
        stats, echoes = self._receipts()
        def classify(first, second):
            rows = self._return_rows()
            for i, row in enumerate(rows):
                if row.startswith('pf_i=21 '):
                    rows[i] = row.replace('pf_b=3', f'pf_b={first}')
                if row.startswith('pf_i=22 '):
                    rows[i] = row.replace('pf_b=5', f'pf_b={second}')
            return self.ledger.return_starts(self.wire(rows), stats, echoes, {31: (3, 2), 47: (3, 2)})
        # A long motion straddler may be emitted before a shorter in-motion
        # frame. Swap their durations as well, keeping previous evidence exact.
        rows = self._return_rows()
        for i, row in enumerate(rows):
            if row.startswith('pf_i=21 '):
                rows[i] = row.replace('pf_b=3', 'pf_b=5').replace('pf_ttl=10000000 pf_s=0', 'pf_ttl=50000000 pf_s=1')
            elif row.startswith('pf_i=22 '):
                rows[i] = row.replace('pf_b=5', 'pf_b=3').replace('pf_prev=10000 ', 'pf_prev=50000 ').replace(
                    'pf_ttl=50000000 pf_s=1', 'pf_ttl=12000000 pf_s=0')
            elif row.startswith('pf_i=23 '):
                rows[i] = row.replace('pf_prev=50000 ', 'pf_prev=12000 ')
        result = self.ledger.return_starts(self.wire(rows), stats, echoes, {31: (3, 2), 47: (3, 2)})
        self.assertEqual(50_000_000, result[31]['first_after_up']['duration_ns'])
        self.assertEqual(12_000_000, result[31]['second_after_up']['duration_ns'])
        for bands in ((4, 3), (6, 5), (3, 2)):
            with self.subTest(bands=bands), self.assertRaisesRegex(ValueError, 'return order'):
                classify(*bands)

    def test_return_starts_rejects_missing_reordered_and_mismatched_receipts(self):
        stats, echoes = self._receipts()
        wire = self.wire(self._return_rows())
        analyze = self.ledger.return_starts
        good = {31: (3, 2), 47: (3, 2)}
        with self.assertRaisesRegex(ValueError, 'action disagreement'):
            analyze(wire, stats, echoes[::-1], good)
        with self.assertRaisesRegex(ValueError, 'wire integrity'):
            analyze(wire.replace(b'pf_b=1', b'pf_b=2'), stats, echoes, good)
        for old, new in [('pf_b=5', 'pf_b=2'), ('pf_w=31', 'wrong=31'), ('pf_b=6', 'pf_b=0'),
                         ('pm_i=22 pm_ui=0', 'pm_i=22 pm_ui=1')]:
            with self.subTest(old=old), self.assertRaises(ValueError):
                analyze(self.wire([row.replace(old, new) for row in self._return_rows()]), stats, echoes, good)
        for windows in (
            {31: (3, 2)}, {31: (4, 2), 47: (3, 2)},
            {47: (3, 2), 31: (3, 2)},
            {31: (3, 2), 99: (1, 0)},
            {31: (3, 1), 47: (3, 2)},
        ):
            with self.subTest(windows=windows), self.assertRaises(ValueError):
                self.ledger.return_starts(wire, stats, echoes, windows)


class LiveActionReceiptTest(unittest.TestCase):
    def test_single_lane_uses_independent_live_and_drained_channels(self):
        base = ROOT / 'app/src/performanceTest/kotlin/app/daiyu/android'
        source = (base / 'PrivateIsolation.kt').read_text()
        self.assertIn('actions = if (ledger != null) PrivateActionOutput(driver) else null', source)
        self.assertIn('if (sink == null) log(line) else sink.row(line)', source)
        ordered = ['val elapsed = System.nanoTime() - start', 'stats.closeAction(step, counts)',
                   'live(cost)', 'live(summary)', 'it.add(cost); it.add(summary)',
                   'footprint(4)', 'actions?.requireComplete()', '"echo_$it"', 'reportFrames()']
        self.assertEqual(sorted(map(source.index, ordered)), list(map(source.index, ordered)))
        writer = (base / 'PrivateActionOutput.kt').read_text()
        self.assertIn('driver.sendStatus(2, Bundle().apply { putString("dy_action", line) })', writer)
        self.assertNotIn('Thread.sleep', writer)
        self.assertNotIn('Log.', writer)

    def test_action_filter_requires_both_records_in_order_before_frames(self):
        import subprocess
        import tempfile
        actions = [line for i in range(1, 12) for line in
                   (f'iso_cost={i} iso_samples_action=2', f'iso_step={i} iso_us=123 iso_front=-1')]
        identity = 'INSTRUMENTATION_STATUS: class=App\nINSTRUMENTATION_STATUS: test=run\n'
        status = 'INSTRUMENTATION_STATUS_CODE: '
        footer = 'INSTRUMENTATION_STATUS: dy_frame=dy_rows=1 dy_bytes=10 dy_crc=1\n' + status + '2\n'
        def send(lines, after=''):
            values = ''.join('INSTRUMENTATION_STATUS: dy_action=' + x + '\n' + status + '2\n' for x in lines)
            raw = (identity + status + '1\n' + values + footer + after + identity + status + '0\n'
                   + 'OK (1 test)\nINSTRUMENTATION_CODE: -1\n')
            with tempfile.TemporaryDirectory() as folder:
                stats = Path(folder) / 'stats'
                result = subprocess.run(['awk', '-v', 'target=App#run', '-v', 'stats=' + str(stats),
                    '-f', str(ROOT / 'scripts/private-frame/status.awk')], input=raw, text=True, capture_output=True)
                if not result.returncode:
                    self.assertEqual(['runner=1', *actions, 'runner=0', 'test_ok=1', 'runner=-1'],
                                     stats.read_text().splitlines())
                    self.assertEqual('dy_rows=1 dy_bytes=10 dy_crc=1\n', result.stdout)
                return result.returncode
        self.assertEqual(0, send(actions))
        for bad in [[], actions[:12] + actions[14:], actions[:-1], actions[:12] + actions[10:],
                    actions[:12] + actions[12:14][::-1] + actions[14:],
                    [actions[0] + ' iso_cost=1', *actions[1:]], [actions[0] + ' text=a', *actions[1:]],
                    [actions[0] + ' iso_extra=' + '1' * 21, *actions[1:]]]:
            self.assertNotEqual(0, send(bad))
        self.assertNotEqual(0, send(actions, 'INSTRUMENTATION_STATUS: dy_action=' + actions[0] + '\n' + status + '2\n'))

    def test_runner_and_logcat_agree_including_every_prefix(self):
        spec = importlib.util.spec_from_file_location('actions', ROOT / 'scripts/private-frame/ledger.py')
        actions = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(actions)
        rows = [r for i in range(1, 12) for r in
                (f'iso_cost={i} iso_samples_action=2', f'iso_step={i} iso_us=123 iso_front=-1')]
        stats = ['runner=1', *rows, 'runner=0', 'test_ok=1', 'runner=-1']
        echo = [' '.join('echo_' + f for f in r.split()) for r in rows]
        self.assertEqual(22, actions.verify_actions(stats, echo))
        for invalid in (echo[:12] + echo[14:], echo[::-1], echo + echo[-1:],
                        [echo[0].replace('echo_iso_samples', 'iso_samples'), *echo[1:]],
                        [*echo[:-1], echo[-1].replace('123', '124')]):
            with self.assertRaises(ValueError):
                actions.verify_actions(stats, invalid)
        for invalid in (stats[:13] + stats[15:], stats[:-1], stats + ['test_ok=1'],
                        [*stats[:1], *rows[::-1], *stats[-3:]]):
            with self.assertRaises(ValueError):
                actions.verify_actions(invalid, echo)
