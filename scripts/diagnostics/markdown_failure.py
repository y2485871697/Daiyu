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
    result = {'kinds': kinds[:4], 'sites': sites}
    if 'VerifyError' in kinds:
        result['verifier'] = verifier_detail(report, root)
    return result


def verifier_detail(report, root):
    # ART rejects a whole class at first use. The runner's first location can
    # therefore be the caller, not the method containing the failing instruction.
    match = re.search(r'Verifier rejected class (app\.daiyu\.android\.[\w.$]+):', report)
    if not match:
        return {}
    owner = match[1]
    path = root / 'main/kotlin' / Path(*owner.partition('$')[0].split('.')).with_suffix('.kt')
    if not path.is_file():
        return {}
    source = path.read_text(encoding='utf-8')
    detail = report[match.end():match.end() + 4096].split('\n', 1)[0]
    known = set(re.findall(r'\bfun\s+(?:<[^>]+>\s+)?(\w+)\(', source))
    methods = re.findall(re.escape(owner) + r'\.([\w<>]+)(?:\$[\w$]+)?\(', detail)
    codes = ('register', 'expected', 'conflict', 'undefined', 'precise reference', 'uninitialized',
             'long', 'integer', 'float', 'wide', 'zero', 'array', 'monitor', 'lock', 'return',
             'access', 'assignable', 'argument', 'branch', 'handler', 'invoke', 'move-result')
    return {'file': path.name,
            'method': next((m for m in methods if m in known or m == '<init>'), None),
            'pc': [int(n, 16) for n in re.findall(r'\[0x([0-9a-fA-F]{1,6})\]', detail)[:3]],
            'flags': [v for v in codes if re.search(r'\b' + v + r'\b', detail.lower())]}
