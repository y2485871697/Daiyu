"""Progress evidence never substitutes for the strict instrumentation result."""
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import tempfile
import subprocess
import sys
import threading
import unittest
from unittest.mock import patch

from scripts.acceptance import instrumentation_progress as progress


def frame(code, current=1, name='testOne'):
    return (f'INSTRUMENTATION_STATUS: class=app.daiyu.android.ExampleTest\r\n'
            f'INSTRUMENTATION_STATUS: test={name}\r\n'
            f'INSTRUMENTATION_STATUS: current={current}\r\n'
            'INSTRUMENTATION_STATUS: numtests=2\r\n'
            f'INSTRUMENTATION_STATUS_CODE: {code}\r\n').encode()


class InstrumentationProgressTest(unittest.TestCase):
    def test_partial_lines_and_repeats_do_not_fabricate_completions(self):
        observer = progress.Progress(0)
        raw = frame(1) + frame(0) + frame(0) + b'repeated log\n' + frame(1, 2, 'testTwo')
        for index in range(0, len(raw), 7):
            observer.feed(raw[index:index + 7], 10)
        result = observer.snapshot(1800, 'interval')
        self.assertEqual((result['unique_started'], result['unique_completed']), (2, 1))
        self.assertEqual(result['completion_status_counts'], {'0': 1})
        self.assertEqual(result['current_frame']['current'], '2')
        self.assertEqual(result['repeated_frames'], 1)
        self.assertEqual(result['output_sha256'], hashlib.sha256(raw).hexdigest())
        self.assertEqual(result['output_bytes'], len(raw))
        self.assertFalse(result['acceptance'])
        self.assertFalse(result['progress_unconfirmed'])
        observer.feed(frame(1, 2, 'testTwo') * 3, 1900)
        later = observer.snapshot(3600, 'interval')
        self.assertTrue(later['progress_unconfirmed'])
        self.assertEqual(later['new_completions'], 0)
        self.assertEqual(later['seconds_since_new_completion'], 3590)

    def test_incomplete_metadata_is_unknown_not_a_completion(self):
        observer = progress.Progress(0)
        observer.feed(b'INSTRUMENTATION_STATUS_CODE: 0\n', 2)
        self.assertEqual(observer.snapshot(3, 'final')['unique_completed'], 0)
        observer.feed(frame(-2)[:-1], 4)
        self.assertEqual(observer.snapshot(5, 'interval')['unique_completed'], 0)
        observer.feed(b'\n', 6)
        result = observer.snapshot(7, 'final')
        self.assertEqual(result['completion_status_counts'], {'-2': 1})
        self.assertEqual(result['unique_completed'], 1)

    def test_pass_fail_and_skip_remain_distinct(self):
        observer = progress.Progress(0)
        for current, code in enumerate(('0', '-1', '-2', '-3', '-4'), 1):
            observer.feed(frame(code, current, f'test{current}'), current)
        self.assertEqual(observer.snapshot(9, 'final')['completion_status_counts'],
                         {'0': 1, '-1': 1, '-2': 1, '-3': 1, '-4': 1})

    def test_silence_generates_fixed_interval_evidence_without_stopping_runner(self):
        class SilentQueue(progress.queue.Queue):
            now = 0

            def get(self, timeout):
                self.now += 1800
                if self.now <= 3600:
                    raise progress.queue.Empty
                return super().get(timeout=timeout)

        class InlineThread:
            def __init__(self, target, args, daemon):
                self.target, self.args = target, args

            def start(self):
                self.target(*self.args)

            def is_alive(self):
                return False

            def join(self, timeout):
                pass

        chunks = SilentQueue()
        read_fd, write_fd = os.pipe()
        os.close(write_fd)
        with os.fdopen(read_fd, 'rb') as source, tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            output = io.BytesIO()
            with patch.object(progress.queue, 'Queue', return_value=chunks), \
                    patch.object(progress.time, 'monotonic', side_effect=lambda: chunks.now), \
                    patch.object(progress.threading, 'Thread', InlineThread), \
                    patch.object(progress, 'collect_diagnostics', return_value={'logcat': 124}) as diagnostics, \
                    contextlib.redirect_stderr(io.StringIO()):
                progress.observe(source, output, directory, 2)
            intervals = [json.loads(path.read_text()) for path in sorted(directory.glob('*-interval.json'))]
            self.assertEqual([entry['elapsed_seconds'] for entry in intervals], [1800, 3600])
            self.assertTrue(all(entry['progress_unconfirmed'] for entry in intervals))
            self.assertEqual(diagnostics.call_count, 2)
            self.assertTrue(list(directory.glob('*-final.json')))
            self.assertEqual(output.getvalue(), b'')

    def test_stall_review_is_timed_from_last_completion_and_rearmed_only_by_progress(self):
        clock = 0
        repeated = frame(1, 2, "testTwo")
        events = iter([(10, frame(1) + frame(0) + repeated), (1800, None),
                       (1810, None), (2000, repeated), (3600, None),
                       (4000, frame(0, 2, "testTwo") + frame(1, 3, "testThree")),
                       (5400, None), (5800, None), (6000, b"")])

        def get(timeout):
            nonlocal clock
            clock, data = next(events)
            if data is None:
                raise progress.queue.Empty
            return data

        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            output = io.BytesIO()
            stderr = io.StringIO()
            with patch.object(progress.queue, 'Queue') as queue, \
                    patch.object(progress.time, 'monotonic', side_effect=lambda: clock), \
                    patch.object(progress.threading, 'Thread', **{'return_value.is_alive.return_value': False}), \
                    patch.dict(os.environ, {'GITHUB_ACTIONS': 'true'}), contextlib.redirect_stderr(stderr):
                queue.return_value.get.side_effect = get
                progress.observe(None, output, directory, 3)
            reviews = [json.loads(path.read_text()) for path in sorted(directory.glob('*-stall-review.json'))]
            self.assertEqual([(r['elapsed_seconds'], r['unique_completed']) for r in reviews],
                             [(1810, 1), (5800, 2)])
            self.assertEqual([r['current_frame']['test'] for r in reviews], ["testTwo", "testThree"])
            self.assertTrue(all(r['progress_unconfirmed'] and not r['acceptance'] for r in reviews))
            self.assertEqual(stderr.getvalue().count('::warning title=Instrumentation progress requires review::'), 2)
            self.assertIn(repeated * 2, output.getvalue())
            self.assertTrue(list(directory.glob('*-final.json')))

    def test_pipe_is_forwarded_byte_exact_and_eof_is_final(self):
        raw = frame(1) + frame(0) + b'\xffpartial'
        read_fd, write_fd = os.pipe()
        os.write(write_fd, raw)
        os.close(write_fd)
        with os.fdopen(read_fd, 'rb') as source, tempfile.TemporaryDirectory() as temporary:
            output = io.BytesIO()
            with patch.dict(os.environ, {'DAILY_API': '37.2', 'SMOKE_SHARD_INDEX': '1'}), \
                    contextlib.redirect_stderr(io.StringIO()):
                progress.observe(source, output, Path(temporary), 2)
            self.assertEqual(output.getvalue(), raw)
            final = json.loads(next(Path(temporary).glob('*-final.json')).read_text())
            self.assertEqual((final['api'], final['shard']), ('37.2', '1'))
            self.assertEqual(final['unique_completed'], 1)
            self.assertEqual(final['output_bytes'], len(raw))

    def test_pipe_read_failure_keeps_forwarded_bytes_and_is_not_success(self):
        read_fd, write_fd = os.pipe()
        os.close(write_fd)
        with os.fdopen(read_fd, 'rb') as source, tempfile.TemporaryDirectory() as temporary:
            output = io.BytesIO()
            with patch.object(progress.os, 'read', side_effect=[b'raw-before-error', OSError('read failed')]), \
                    contextlib.redirect_stderr(io.StringIO()), self.assertRaisesRegex(OSError, 'read failed'):
                progress.observe(source, output, Path(temporary), 2)
            self.assertEqual(output.getvalue(), b'raw-before-error')
            self.assertFalse(list(Path(temporary).glob('*-final.json')))

    def test_diagnostics_are_read_only_and_bounded(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(progress.subprocess, 'run') as run:
            run.return_value.returncode = 124
            result = progress.collect_diagnostics(Path(temporary))
        self.assertEqual(set(result.values()), {124})
        for call in run.call_args_list:
            self.assertEqual(call.args[0][:4], ['timeout', '--kill-after=5', '10', 'adb'])
            self.assertEqual(call.kwargs['timeout'], 16)
            self.assertEqual(call.kwargs['stdin'], progress.subprocess.DEVNULL)
            self.assertNotIn('force-stop', call.args[0])
            self.assertNotIn('kill', call.args[0])

    def test_slow_diagnostic_does_not_block_raw_forwarding(self):
        entered, forwarded = threading.Event(), threading.Event()
        payload = b'x' * 200000
        class Output(io.BytesIO):
            def write(self, value):
                result = super().write(value)
                if self.tell() >= len(payload):
                    forwarded.set()
                return result

        def diagnose(directory):
            entered.set()
            if not forwarded.wait(3):
                raise AssertionError('raw forwarding blocked by diagnostics')
            return {'logcat': 0}

        read_fd, write_fd = os.pipe()
        def produce():
            entered.wait(3)
            with os.fdopen(write_fd, 'wb') as stream:
                stream.write(payload)

        producer = threading.Thread(target=produce)
        producer.start()
        with os.fdopen(read_fd, 'rb') as source, tempfile.TemporaryDirectory() as temporary:
            output = Output()
            with patch.object(progress, 'INTERVAL_SECONDS', 0.02), \
                    patch.object(progress, 'collect_diagnostics', side_effect=diagnose), \
                    contextlib.redirect_stderr(io.StringIO()):
                progress.observe(source, output, Path(temporary), 2)
            self.assertEqual(output.getvalue(), payload)
        producer.join(3)
        self.assertFalse(producer.is_alive())

    def test_evidence_error_is_reported_only_after_forwarding_raw_input(self):
        raw = frame(1) + frame(0)
        read_fd, write_fd = os.pipe()
        os.write(write_fd, raw)
        os.close(write_fd)
        with os.fdopen(read_fd, 'rb') as source, tempfile.TemporaryDirectory() as temporary:
            output = io.BytesIO()
            with patch.object(Path, 'write_text', side_effect=OSError('disk full')), \
                    contextlib.redirect_stderr(io.StringIO()), self.assertRaises(RuntimeError):
                progress.observe(source, output, Path(temporary), 2)
            self.assertEqual(output.getvalue(), raw)

    def test_live_repeated_completed_method_cannot_extend_watchdog_even_after_all_tests(self):
        # The same method is repeated with a different claimed ordinal each time.
        payload = [frame(0, i) for i in range(1, 60)]
        code = ("import os,time\nfor data in " + repr(payload) +
                ":\n    os.write(1, data + b'emulator noise\\n')\n    time.sleep(.05)\n")
        script = Path(progress.__file__)
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            (directory / 'adb').write_text('#!/bin/sh\nexit 0\n')
            (directory / 'adb').chmod(0o755)
            result = subprocess.run([sys.executable, str(script), '--directory', str(directory),
                                     '--expected-tests', '1', '--stall-seconds', '1', '--',
                                     sys.executable, '-c', code], capture_output=True, timeout=8,
                                    env=dict(os.environ, PATH=f"{directory}{os.pathsep}{os.environ['PATH']}"))
            self.assertEqual(result.returncode, 124, result.stderr.decode())
            self.assertIn(b'emulator noise', result.stdout)
            snapshot = json.loads(next(directory.glob('*-stall-timeout.json')).read_text())
            self.assertEqual(snapshot['unique_completed'], 1)
            self.assertFalse(snapshot['acceptance'])
            self.assertFalse(list(directory.glob('*-final.json')))

    def test_child_exit_code_and_original_bytes_are_not_translated_to_success(self):
        raw = frame(0) + b'other output\xff'
        with tempfile.TemporaryDirectory() as temporary:
            result = subprocess.run([sys.executable, progress.__file__, '--directory', temporary,
                                     '--expected-tests', '1', '--stall-seconds', '1', '--',
                                     sys.executable, '-c', f'import os,sys; os.write(1,{raw!r}); sys.exit(7)'],
                                    capture_output=True, timeout=8)
        self.assertEqual(result.returncode, 7, result.stderr.decode())
        self.assertEqual(result.stdout, raw)

    def test_shell_uses_separate_evidence_and_preserves_pipefail_and_budgets(self):
        source = (Path(__file__).resolve().parents[1] / 'scripts/smoke_boot.sh').read_text()
        self.assertIn('set -euo pipefail', source)
        self.assertIn('--directory smoke/instrumentation-progress --expected-tests "$expected" --stall-seconds 600', source)
        self.assertIn('-- timeout --foreground --kill-after=5 "$limit" adb "$@" 2>&3', source)
        self.assertIn('tee smoke/platform-tests.txt', source)
        self.assertIn('smoke/visual-diagnostics smoke/instrumentation-progress', source)
        self.assertIn('release) instrumentation_budget=9600', source)
        self.assertIn('candidate) instrumentation_budget=3000', source)
