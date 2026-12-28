#!/usr/bin/env python3
"""Forward runner output and fail a shard whose instrumentation stops progressing."""
from __future__ import annotations

import argparse
import collections
import datetime
import hashlib
import json
import os
from pathlib import Path
import queue
import signal
import subprocess
import sys
import time
import threading

INTERVAL_SECONDS = 1800
STALL_REVIEW_SECONDS = 1800
WATCHDOG_EXIT = 124


class InstrumentationStalled(RuntimeError):
    pass


class Progress:
    def __init__(self, now):
        self.started_at = now
        self.last_progress_at = now
        self.pending = b""
        self.frame = {}
        self.current = None
        self.started = set()
        self.completed = {}
        self.frames = set()
        self.repeated_frames = 0
        self.bytes = 0
        self.digest = hashlib.sha256()
        self.tail = b""
        self.previous_completed = 0
        self.sequence = 0

    def feed(self, data, now):
        self.bytes += len(data)
        self.digest.update(data)
        self.tail = (self.tail + data)[-4096:]
        lines = (self.pending + data).split(b"\n")
        self.pending = lines.pop()
        for raw in lines:
            line = raw.rstrip(b"\r").decode("utf-8", errors="replace")
            prefix = "INSTRUMENTATION_STATUS: "
            if line.startswith(prefix):
                key, separator, value = line[len(prefix):].partition("=")
                if separator and key in ("class", "test", "current", "numtests"):
                    self.frame[key] = value
            elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
                code = line.partition(": ")[2]
                frame = dict(self.frame, status_code=code)
                self.frame = {}
                self.current = frame
                if not all(frame.get(key) for key in ("class", "test", "current")):
                    continue
                identity = tuple(frame[key] for key in ("class", "test", "current"))
                fingerprint = (*identity, code)
                if fingerprint in self.frames:
                    self.repeated_frames += 1
                self.frames.add(fingerprint)
                if code == "1":
                    self.started.add(identity)
                elif code in ("0", "-1", "-2", "-3", "-4") and identity[:2] not in self.completed:
                    self.completed[identity[:2]] = (identity[2], code)
                    self.last_progress_at = now

    def snapshot(self, now, reason):
        completed = len(self.completed)
        result = {
            "sequence": self.sequence,
            "observed_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
            "reason": reason,
            "elapsed_seconds": round(now - self.started_at, 3),
            "seconds_since_new_completion": round(now - self.last_progress_at, 3),
            "current_frame": self.current,
            "unique_started": len(self.started),
            "unique_completed": completed,
            "new_completions": completed - self.previous_completed,
            "completion_status_counts": dict(collections.Counter(code for _, code in self.completed.values())),
            "completed_records": [dict(zip(("class", "test", "current", "status_code"), (*key, current, code)))
                                  for key, (current, code) in sorted(self.completed.items())],
            "repeated_frames": self.repeated_frames,
            "output_bytes": self.bytes,
            "output_sha256": self.digest.hexdigest(),
            "raw_tail": self.tail.decode("utf-8", errors="replace"),
            "progress_unconfirmed": reason in ("stall-review", "stall-timeout") or (
                reason == "interval" and completed == self.previous_completed),
            "acceptance": False,
        }
        if reason != "stall-review":
            self.previous_completed = completed
        self.sequence += 1
        return result


def collect_diagnostics(directory):
    commands = {
        "logcat": ["logcat", "-d", "-t", "300", "-b", "all"],
        "activity": ["shell", "dumpsys", "activity", "instrumentation"],
        "test-phase": ["logcat", "-d", "-b", "main", "-s", "DaiyuFormalPhase:I", "*:S"],
        "processes": ["shell", "ps", "-A"],
    }
    exits = {}
    for name, args in commands.items():
        with (directory / (name + ".txt")).open("wb") as output:
            try:
                result = subprocess.run(["timeout", "--kill-after=5", "10", "adb", *args],
                                        stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT, timeout=16,
                                        env=dict(os.environ, ADB_OUTER_TIMEOUT="1"))
                exits[name] = result.returncode
            except (OSError, subprocess.TimeoutExpired) as error:
                exits[name] = type(error).__name__
    return exits


def observe(source, destination, directory, expected_tests, *, stall_seconds=None, stop=None):
    if (stall_seconds is None) != (stop is None):
        raise ValueError("Watchdog needs both a deadline and an owned stop callback")
    progress = Progress(time.monotonic())
    next_audit = progress.started_at + INTERVAL_SECONDS
    diagnostics = None
    reviewed_completed = None
    review_seconds = STALL_REVIEW_SECONDS if stall_seconds is None else min(STALL_REVIEW_SECONDS, stall_seconds / 2)
    stalled = None
    evidence_errors = []

    def diagnose(directory):
        try:
            directory.mkdir()
            exits = collect_diagnostics(directory)
            (directory / "exits.json").write_text(json.dumps(exits) + "\n")
        except OSError as error:
            evidence_errors.append(type(error).__name__)

    def save(reason, diagnose_if_unconfirmed):
        nonlocal diagnostics
        directory.mkdir(parents=True, exist_ok=True)
        snapshot = progress.snapshot(time.monotonic(), reason)
        snapshot.update(expected_tests=expected_tests,
                        run_id=os.environ.get("GITHUB_RUN_ID"),
                        attempt=os.environ.get("GITHUB_RUN_ATTEMPT"),
                        sha=os.environ.get("GITHUB_SHA"),
                        shard=os.environ.get("SMOKE_SHARD_INDEX"),
                        api=os.environ.get("DAILY_API"))
        path = directory / f'{snapshot["sequence"]:04d}-{reason}.json'
        if (diagnose_if_unconfirmed and snapshot["progress_unconfirmed"] and (reason == "stall-timeout" or
                expected_tests <= 0 or snapshot["unique_completed"] < expected_tests) and
                (diagnostics is None or not diagnostics.is_alive())):
            diagnostic = directory / f'{snapshot["sequence"]:04d}-diagnostics'
            snapshot["diagnostic_directory"] = diagnostic.name
            diagnostics = threading.Thread(target=diagnose, args=(diagnostic,), daemon=True)
            diagnostics.start()
        path.write_text(json.dumps(snapshot, ensure_ascii=False, indent=2) + "\n")
        print("INSTRUMENTATION_PROGRESS " + json.dumps({key: snapshot[key] for key in (
            "sequence", "reason", "unique_completed", "new_completions", "current_frame",
            "seconds_since_new_completion", "repeated_frames", "progress_unconfirmed")}),
              file=sys.stderr, flush=True)

    def stall_deadline():
        completed = len(progress.completed)
        if completed == reviewed_completed or (stall_seconds is None and expected_tests > 0 and completed >= expected_tests):
            return float("inf")
        return progress.last_progress_at + review_seconds

    def save_evidence(reason, diagnose_if_unconfirmed=True):
        try:
            save(reason, diagnose_if_unconfirmed)
        except OSError as error:
            evidence_errors.append(type(error).__name__)
            print("INSTRUMENTATION_PROGRESS evidence_write_error=" + type(error).__name__,
                  file=sys.stderr, flush=True)

    chunks = queue.Queue(maxsize=8)

    def read_pipe():
        try:
            while True:
                data = os.read(source.fileno(), 65536)
                chunks.put(data)
                if not data:
                    return
        except OSError as error:
            chunks.put(error)

    save_evidence("start")
    reader = threading.Thread(target=read_pipe, args=(), daemon=True)
    reader.start()
    while True:
        now = time.monotonic()
        deadline = float("inf") if stall_seconds is None else progress.last_progress_at + stall_seconds
        if now >= deadline:
            stalled = (f"No new instrumentation completion or runner exit for {int(now - progress.last_progress_at)}s "
                       f"({len(progress.completed)}/{expected_tests}); stopped the owned instrumentation command.")
            # Capture the state before stopping the live process, with bounded diagnostics.
            save_evidence("stall-timeout")
            if diagnostics is not None:
                diagnostics.join(timeout=66)
            stop()
            print("::error title=Instrumentation stalled::" + stalled, file=sys.stderr, flush=True)
            break
        review_due = now >= stall_deadline()
        if review_due:
            reviewed_completed = len(progress.completed)
            message = (f"No new instrumentation completion for {int(now - progress.last_progress_at)}s "
                       f"({reviewed_completed}/{expected_tests}); inspect the current test and diagnostics. "
                       "The shard has not been cancelled.")
            if os.environ.get("GITHUB_ACTIONS") == "true":
                print("::warning title=Instrumentation progress requires review::" + message,
                      file=sys.stderr, flush=True)
            save_evidence("stall-review")
        if now >= next_audit:
            save_evidence("interval", diagnose_if_unconfirmed=not review_due)
            next_audit += INTERVAL_SECONDS
        wake = min(next_audit, stall_deadline(), deadline)
        try:
            data = chunks.get(timeout=max(0, min(1, wake - time.monotonic())))
        except queue.Empty:
            continue
        if isinstance(data, OSError):
            raise data
        if not data:
            break
        destination.write(data)
        destination.flush()
        progress.feed(data, time.monotonic())
    reader.join(timeout=1)
    if stalled is not None:
        raise InstrumentationStalled(stalled)
    if diagnostics is not None:
        diagnostics.join(timeout=66)
        if diagnostics.is_alive():
            evidence_errors.append("diagnostic_did_not_finish")
    save_evidence("final")
    if evidence_errors:
        raise RuntimeError("Progress evidence failed after forwarding runner output: " + ",".join(evidence_errors))


def stop_command(process):
    # The command owns a separate session; never signal the adb server or other shards.
    if os.name == 'nt':
        # No killpg or SIGKILL on Windows. Signal only our Popen handle, never
        # a process selected by name or the independently owned adb server.
        if process.poll() is None:
            process.terminate()
        try:
            return process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            return process.wait(timeout=5)
    for sig in (signal.SIGTERM, signal.SIGKILL):
        try:
            os.killpg(process.pid, sig)
        except ProcessLookupError:
            break
        if sig == signal.SIGTERM:
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                pass
    return process.wait(timeout=5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", type=Path, required=True)
    parser.add_argument("--expected-tests", type=int, required=True)
    parser.add_argument("--stall-seconds", type=int)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    if not command or not args.stall_seconds or args.stall_seconds < 0:
        parser.error("an owned command and positive --stall-seconds are required")
    with subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          start_new_session=True) as process:
        try:
            observe(process.stdout, sys.stdout.buffer, args.directory, args.expected_tests,
                    stall_seconds=args.stall_seconds, stop=lambda: stop_command(process))
            # EOF alone is not proof of process exit (a runner may close stdout then hang).
            returncode = process.wait(timeout=30)
            return returncode if returncode >= 0 else 128 - returncode
        except InstrumentationStalled:
            return WATCHDOG_EXIT
        except subprocess.TimeoutExpired:
            print("::error title=Instrumentation stalled::Runner closed its output but did not exit", file=sys.stderr)
            return WATCHDOG_EXIT
        finally:
            if process.poll() is None:
                stop_command(process)


if __name__ == "__main__":
    sys.exit(main())
