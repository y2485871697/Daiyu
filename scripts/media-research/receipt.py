"""Check only the fixed diagnostic vocabulary. Never include raw output in errors."""
import re


def verified(status, junit_ok, live, native):
    markers = [s for s in status if s.startswith('requests=')]
    if len(markers) != 1 or markers[0] != status[-1]:
        raise SystemExit('Missing or conflicting instrumentation receipt; batch stopped')
    marker = re.fullmatch(r'requests=([0-9]{1,2});complete=(true|false)', markers[0])
    if not marker or int(marker[1]) > (17 if native else 16):
        raise SystemExit('Invalid instrumentation receipt; batch stopped')
    complete = marker[2] == 'true'
    if not live:
        return junit_ok and complete
    if [s for s in status if s.startswith('authorized_base=')] != ['authorized_base=true']:
        raise SystemExit('Unverified configuration; batch stopped')
    # A public index can time out before the reader is called. Configuration
    # validation is independent; never accept zero calls or continue a batch.
    if int(marker[1]) == 0:
        raise SystemExit('No query model call recorded; batch stopped')
    # Model access, quota and interrupted streams can lack an HTTP status. A final
    # Android counter means instrumentation returned, not that the model replied.
    if any(s.startswith(('model=', 'output_limit=', 'summary_output_limit=', 'stream_signal=', 'native_stop=NO_COMPLETION')) for s in status):
        raise SystemExit('Query refusal or incomplete model result; batch stopped')
    if any(s.startswith('action_syntax=') for s in status):
        raise SystemExit('Malformed query action; batch stopped')
    if any(s.startswith('field_gap=') for s in status):
        raise SystemExit('Unverified request field; batch stopped')
    failures = [s.split(';', 1)[0] for s in status if s.startswith('failure=')]
    if complete != junit_ok or (complete and failures):
        raise SystemExit('Conflicting test result; batch stopped')
    if not complete:
        if len(failures) != 1 or failures[0] not in {
            'failure=LOOKUP_DOCUMENT', 'failure=LOOKUP_SOURCE', 'failure=LOOKUP_OPTIONS',
            'failure=LOOKUP_LIMIT', 'failure=LOOKUP_JSON', 'failure=LOOKUP_NO_CITATION',
            'failure=LOOKUP_NO_EVENT',
        }:
            raise SystemExit('Missing or incomplete query result; batch stopped')
        return False
    # One result per stage. A positive line cannot erase a contradictory one.
    required = ['public_search=', 'proof=', 'assembly_match=', 'choices_sha256=', 'assembled=']
    if native:
        required.extend(['events=', 'seeded=', 'search_tool='])
    if any(sum(s.startswith(key) for s in status) != 1 for key in required):
        raise SystemExit('Missing or conflicting stage receipt; batch stopped')
    if any(s.startswith('native_stop=') for s in status):
        raise SystemExit('Fallback conflicts with completion; batch stopped')

    def once(pattern):
        return sum(bool(re.fullmatch(pattern, s)) for s in status) == 1
    if not once(r'choices_sha256=[0-9a-f]{64}'):
        raise SystemExit('Invalid choices digest; batch stopped')
    fixed = [s.partition('=')[2] for s in status if s.startswith('fixed_choices=')]
    if fixed:
        if not (len(fixed) == 1 and re.fullmatch('[1-9][0-9]{0,2}', fixed[0]) and
                once('proof=2;ratios=0;resolutions='+fixed[0]+';durations=0;groups=0;selectable=true') and
                once('assembly_match=true;assembly_fields=1')):
            raise SystemExit('Missing fixed-size receipt; batch stopped')
    elif not once(r'proof=[1-9]\d*;ratios=\d+;resolutions=[1-9]\d*;durations=\d+;groups=[1-9]\d*;selectable=true'):
        raise SystemExit('Missing choices receipt; batch stopped')
    if native:
        if not ('native_event=COMPLETED' in status and once('public_search=false') and once('search_tool=true;required=true;sources=true') and
                once(r'seeded=true;count=[1-9]\d*') and
                once(r'events=[1-9]\d*;citations=[1-9]\d*;fallback=null;read_seed=true;check=[A-Za-z_]+')):
            raise SystemExit('Missing native search receipt; batch stopped')
    elif not once('public_search=true') or any(s.startswith(('native_event=', 'seeded=', 'search_tool=', 'events=')) for s in status):
        raise SystemExit('Missing independent document search receipt; batch stopped')
    if status.count('assembled=true;generation_posts=0') != 1 or sum(
            bool(re.fullmatch(r'assembly_match=true;assembly_fields=[1-3]', s)) for s in status) != 1:
        raise SystemExit('Missing assembly receipt; batch stopped')
    return True


if __name__ == '__main__':
    # Run before any credential is injected, including in the renderer-only workflow.
    start = ['authorized_base=true']
    end = ['requests=3;complete=false']
    proof = ['proof=4;ratios=1;resolutions=2;durations=0;groups=2;selectable=true']
    direct = ['public_search=true']
    search = ['native_event=COMPLETED', 'public_search=false', 'search_tool=true;required=true;sources=true', 'seeded=true;count=2',
              'events=3;citations=2;fallback=null;read_seed=true;check=null']
    fingerprint = 'choices_sha256=' + 'a' * 64
    assembly = ['assembly_match=true;assembly_fields=2', fingerprint, 'assembled=true;generation_posts=0', 'requests=3;complete=true']
    miss = start + ['failure=LOOKUP_OPTIONS;type=MediaLookupFailure'] + end
    zero = direct + ['failure=LOOKUP_TIMEOUT;type=MediaLookupFailure', 'requests=0;complete=false']
    for rows, message in [(start + zero, 'No query model call recorded'),
                          (start + direct + proof + assembly[:-1] + ['requests=0;complete=true'], 'No query model call recorded'),
                          (zero, 'Unverified configuration'),
                          (start + ['authorized_base=false'] + zero, 'Unverified configuration'),
                          (start + ['authorized_base=false'] + direct + proof + assembly, 'Unverified configuration')]:
        try:
            verified(rows, rows[-1].endswith('=true'), True, False)
        except SystemExit as e:
            assert str(e) == message + '; batch stopped'
        else:
            raise AssertionError('Missing configuration or counter stop')
    for native in (False, True):
        route = search if native else direct
        ok = start + route + proof + assembly
        assert verified(ok, True, True, native)
        pixels = start + route + ['proof=2;ratios=0;resolutions=2;durations=0;groups=0;selectable=true',
                                  'fixed_choices=2', 'assembly_match=true;assembly_fields=1'] + assembly[1:]
        assert verified(pixels, True, True, native)
        assert not verified(miss, False, True, native)
        for rows, junit in [(start,False), (miss + end,False), (end,False), (ok,False), (ok[:-4] + ok[-3:],True),
                            (pixels[:-5] + pixels[-4:],True), (pixels[:-4] + assembly,True),
                            (ok[:-3] + ok[-2:],True), (ok[:-3] + ['choices_sha256=missing'] + ok[-2:],True),
                            (ok[:-3] + [fingerprint] + ok[-3:],True),
                            (start + proof + assembly,True), (start + route + assembly,True),
                            (start + (direct if native else search) + proof + assembly,True),
                            (ok[:-1] + ['public_search=' + str(native).lower()] + ok[-1:],True),
                            (ok[:-1] + ['proof=0;selectable=false'] + ok[-1:],True),
                            (ok[:-1] + ['assembly_match=false;assembly_fields=2'] + ok[-1:],True),
                            (ok[:-1] + ['native_stop=PUBLIC_SEARCH'] + ok[-1:],True),
                            (start + search[1:] + proof + assembly,True),
                            (miss,True), (ok + ['requests=1;complete=true'],True),
                            (start + ['failure=LOOKUP_RECEIPT'] + end,False),
                            (ok[:-1] + ['field_gap=ABSENT;role=RATIO;nested=false;allow=true'] + ok[-1:],True),
                            (start + ['field_gap=LEAF_ONLY;role=DURATION;nested=true;allow=false'] + miss[1:],False),
                            (ok[:-1] + ['action_syntax=OBJECT'] + ok[-1:],True),
                            (start + ['action_syntax=OTHER','failure=LOOKUP_JSON;type=MediaLookupFailure'] + end,False),
                            (ok[:-1] + ['summary_output_limit=false'] + ok[-1:],True),
                            (ok[:-1] + ['output_limit=false'] + ok[-1:],True),
                            (ok[:-1] + ['stream_signal=OTHER'] + ok[-1:],True),
                            (start + ['stream_signal=OUTPUT_LIMIT'] + miss[1:],False),
                            (start + ['native_stop=NO_COMPLETION'] + miss[1:],False)] + [
                                (start + ['model=' + code] + miss[1:],False) for code in (
                                    'RATE_LIMIT;http=null', 'AUTHENTICATION;http=401', 'REQUEST;http=402',
                                    'PERMISSION;http=403', 'RATE_LIMIT;http=429', 'INCOMPLETE;http=null')]:
            try:
                verified(rows, junit, True, native)
            except SystemExit:
                continue
            raise AssertionError('Missing stop')
    print('research receipt guard: passed')
