"""Bounded failure context for the synthetic emulator, never an acceptance signal."""
from pathlib import Path
import re


_KINDS = ('IllegalStateException', 'IllegalArgumentException', 'AssertionError',
          'NullPointerException', 'ClassCastException', 'IndexOutOfBoundsException',
          'ArrayIndexOutOfBoundsException', 'NoSuchElementException', 'RuntimeException',
          'UnsupportedOperationException', 'SecurityException', 'SQLiteException',
          'NoSuchMethodError', 'NoSuchFieldError', 'NoClassDefFoundError', 'VerifyError',
          'ExceptionInInitializerError', 'OutOfMemoryError', 'TimeoutException')
_SITE = re.compile(r'^[ \t]+at app\.daiyu\.android\.[\w.$<>-]+\(([A-Za-z0-9_]+\.kt):([1-9][0-9]{0,4})\)$', re.M)


def failure_site(report):
    # Discard exception messages, methods, paths and unrecognized source names.
    kinds = [name for name in _KINDS if re.search(r'\b' + name + r'\b', report)]
    root = Path(__file__).resolve().parents[2] / 'app/src'
    known = {p.name for src in ('performanceTest', 'main') for p in (root / src / 'kotlin').rglob('*.kt')}
    sites = {}
    for name, line in _SITE.findall(report):
        if name not in known:
            continue
        role = 'fixture' if name == 'MarkdownAdmissionVisualTest.kt' else 'app_or_helper'
        sites.setdefault(role, (name, int(line)))
    return {'kinds': kinds[:4], 'sites': sites}
