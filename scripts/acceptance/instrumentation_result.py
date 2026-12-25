#!/usr/bin/env python3
"""解析 am instrument -w 汇总，供在线冒烟和离线审查共用。

只统一 CRLF 换行，其余协议文本严格匹配。
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import sys

NEGATIVE = re.compile(
    r"\b(?:fail(?:ure|ures|ed)?|crash(?:ed|ing)?|fatal|exception|errors?|"
    r"abort(?:ed)?|timed[ -]?out|timeout|cancel(?:led|ed)?|skipped|ignored)\b"
    r"|\b[A-Za-z_$][\w$]*(?:Error|Exception)\b"
    r"|INSTRUMENTATION_(?:FAILED|ABORTED)|shortMsg\s*=", re.IGNORECASE)
IDENTIFIER = r"[A-Za-z_$][A-Za-z0-9_$]*"
TEST_METADATA = re.compile(
    rf"INSTRUMENTATION_STATUS: (?:id|class|test)={IDENTIFIER}(?:\.{IDENTIFIER})*\Z")
OK = re.compile(r"OK \(([1-9][0-9]{0,8}) tests?\)\Z")
MAX_TEXT_BYTES = 4 * 1024 * 1024
MARKDOWN_VISUAL_TARGET = 'app.daiyu.android.MarkdownAdmissionVisualTest#testReleaseWithoutResizingPaintsFullText'
MARKDOWN_GL_ATTRIBUTE = re.compile(
    rb's_glBindAttribLocation: bind attrib [0-9] name (position|color|localCoord)')


class ResultError(ValueError):
    pass


def require(condition, code):
    if not condition:
        raise ResultError(code)


def report_text(raw, *, allow_test_metadata=False):
    try:
        text = raw.decode("utf-8").replace("\r\n", "\n")
    except UnicodeError:
        raise ResultError("invalid_report_encoding") from None
    require(text.strip() and all(c in "\n\t" or (ord(c) >= 32 and ord(c) != 127)
                                 for c in text), "invalid_report_text")
    diagnostic = "\n".join(line for line in text.split("\n")
                           if not (allow_test_metadata and TEST_METADATA.fullmatch(line)))
    require(not NEGATIVE.search(diagnostic), "negative_report_signal")
    return text


def verify_target(text, target):
    require(re.fullmatch(r"app\.daiyu\.android\.(?:[A-Za-z_][A-Za-z_0-9]*\.)*[A-Za-z_][A-Za-z_0-9]*#test[A-Za-z_0-9]+", target),
            "invalid_expected_target")
    expected_class, expected_method = target.split('#')
    frame, statuses = {}, []
    for line in text.split('\n'):
        # A targeted runner has only two progress streams, one class banner
        # and a numeric timing line. An unfamiliar diagnostic is not success,
        # even when it lacks 'Error'/'Exception' and a later summary looks OK.
        if line.startswith(('INSTRUMENTATION_STATUS: stream=', 'INSTRUMENTATION_RESULT: stream=')):
            require(line.partition('=')[2] in ('', '.', expected_class + ':'), 'unexpected_target_stream')
        elif line and not line.startswith('INSTRUMENTATION_'):
            require(line == expected_class + ':' or line == '.' or OK.fullmatch(line)
                    or re.fullmatch(r'Time: [0-9]+(?:[.,][0-9]+)?', line), 'unexpected_target_output')
        if OK.fullmatch(line):
            require(not frame and len(statuses) == 2, 'premature_target_summary')
        for key in ('id', 'class', 'test', 'numtests', 'current'):
            prefix = 'INSTRUMENTATION_STATUS: ' + key + '='
            if line.startswith(prefix):
                require(key not in frame, "duplicate_target_metadata")
                frame[key] = line[len(prefix):]
        if line.startswith('INSTRUMENTATION_STATUS_CODE:'):
            require(frame == {'id': 'AndroidJUnitRunner', 'class': expected_class, 'test': expected_method,
                              'numtests': '1', 'current': '1'},
                    "instrumentation_target_conflict")
            statuses.append(line)
            frame = {}
    require(not frame and statuses == ['INSTRUMENTATION_STATUS_CODE: 1',
                                       'INSTRUMENTATION_STATUS_CODE: 0'],
            "instrumentation_target_pair_required")


def instrumentation(raw, expected_tests, expected_target=None):
    require(type(expected_tests) is int and 0 < expected_tests <= 999999999,
            "invalid_expected_tests")
    text = report_text(raw, allow_test_metadata=True)
    successes, terminal_codes = [], []
    for line in text.split("\n"):
        require("INSTRUMENTATION_" not in line
                or (line.startswith("INSTRUMENTATION_") and line.count("INSTRUMENTATION_") == 1),
                "unsupported_instrumentation_line")
        match = OK.fullmatch(line)
        if match:
            successes.append(int(match[1]))
        elif re.search(r"\bOK\b", line):
            raise ResultError("ambiguous_instrumentation_ok")
        if line.startswith("INSTRUMENTATION_CODE:"):
            require(line == "INSTRUMENTATION_CODE: -1", "instrumentation_terminal_conflict")
            terminal_codes.append(line)
        elif line.startswith("INSTRUMENTATION_STATUS_CODE:"):
            require(line in ("INSTRUMENTATION_STATUS_CODE: 0", "INSTRUMENTATION_STATUS_CODE: 1"),
                    "instrumentation_status_conflict")
        elif line.startswith("INSTRUMENTATION_STATUS: numtests="):
            require(line == f"INSTRUMENTATION_STATUS: numtests={expected_tests}",
                    "instrumentation_count_conflict")
        elif line.startswith("INSTRUMENTATION_STATUS: current="):
            count = line.partition("=")[2]
            require(re.fullmatch(r"[1-9][0-9]{0,8}", count)
                    and int(count) <= expected_tests, "instrumentation_count_conflict")
        elif line.startswith("INSTRUMENTATION_RESULT:"):
            require(line.startswith("INSTRUMENTATION_RESULT: stream="),
                    "unsupported_instrumentation_result")
        elif line.startswith("INSTRUMENTATION_"):
            require(line.startswith(tuple("INSTRUMENTATION_STATUS: " + key + "="
                                          for key in ("id", "class", "test", "stream"))),
                    "unsupported_instrumentation_line")
    require(len(successes) == 1 and successes[0] == expected_tests,
            "instrumentation_unique_ok_required")
    require(len(terminal_codes) == 1, "instrumentation_terminal_conflict")
    # A terminal success before the summary, or followed by another frame, is
    # not the final result of this invocation. Do not merge repeated runs.
    require(text.rstrip("\n").endswith("\nINSTRUMENTATION_CODE: -1"),
            "instrumentation_not_terminal")
    if expected_target is not None:
        require(expected_tests == 1, "method_requires_one_test")
        verify_target(text, expected_target)
    return successes[0]


def verify_markdown_emulator_stderr(raw, expected_target):
    # These three shader attribute notices were observed on the isolated
    # API 34 emulator's stderr. They are not JUnit results or ADB errors.
    require(expected_target == MARKDOWN_VISUAL_TARGET, "unexpected_transport_target")
    require(len(raw) <= 256, "unexpected_markdown_transport")
    seen = set()
    if raw:
        lines = raw.replace(b"\r\n", b"\n").removesuffix(b"\n").split(b"\n")
        for line in lines:
            match = MARKDOWN_GL_ATTRIBUTE.fullmatch(line)
            require(match is not None and match[1] not in seen, "unexpected_markdown_transport")
            seen.add(match[1])


class Parser(argparse.ArgumentParser):
    def error(self, message):
        raise ResultError("invalid_cli_arguments")


def main(argv=None):
    parser = Parser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--expected-tests", required=True, type=int)
    parser.add_argument("--expected-target")
    parser.add_argument("--markdown-emulator-stderr", type=Path)
    try:
        args = parser.parse_args(argv)
        with args.output.open("rb") as stream:
            raw = stream.read(MAX_TEXT_BYTES + 1)
        require(len(raw) <= MAX_TEXT_BYTES, "file_too_large")
        count = instrumentation(raw, args.expected_tests, args.expected_target)
        if args.markdown_emulator_stderr is not None:
            with args.markdown_emulator_stderr.open("rb") as stream:
                verify_markdown_emulator_stderr(stream.read(257), args.expected_target)
    except ResultError as error:
        print(json.dumps({"valid": False, "error": str(error)}, sort_keys=True))
        return 2
    except (OSError, ValueError, TypeError, OverflowError):
        print('{"valid": false, "error": "unreadable_or_invalid_input"}')
        return 2
    print(json.dumps({"valid": True, "tests_passed": count}, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
