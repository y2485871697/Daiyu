"""Single-use runner. No credential in command arguments, device storage or reports."""
import os, re, socket, subprocess, threading

secret = os.environ.pop('RESEARCH_AUTH', '').strip()
mode = os.environ['MODE']
route = os.environ['ROUTE']
target = os.environ['TARGET']
live = os.environ['LIVE'] == 'true'
reader = os.environ.get('READER', '') if live else 'offline'
if not re.fullmatch(r'[a-zA-Z0-9][a-zA-Z0-9._/-]{0,80}',reader) or reader.lower().startswith('sk-'):
    raise SystemExit('Specify an authorized public reader ID')
paired = route == 'paired'
extra = os.environ.get('EXTRA_CASES','').strip()
if route not in ('native','chat','paired') or (not live and route != 'chat') or (extra and route not in ('native','paired')):
    raise SystemExit('Invalid route')
cases = [(mode,target)]
if extra:
    cases.extend(tuple(row.strip().split(':',1)) for row in extra.split(','))
if not 1 <= len(cases) <= 7 or len(set(cases)) != len(cases):
    raise SystemExit('Invalid number of cases or duplicate')
for case in cases:
    if len(case) != 2 or case[0] not in ('i2v','t2v','t2i','i2i') or not re.fullmatch(r'[a-zA-Z0-9][a-zA-Z0-9._/-]{0,80}',case[1]):
        raise SystemExit('Invalid public test case')
if live and len(secret.strip().splitlines()) != 2:
    raise SystemExit('No temporary configuration')

def adb(*args):
    return subprocess.run(['adb',*args], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=True).stdout

def lookup(mode, target, route):
    with socket.socket() as server:
        if live:
            server.bind(('127.0.0.1',0))
            server.listen(1)
            server.settimeout(90)
            adb('reverse','tcp:31827','tcp:'+str(server.getsockname()[1]))
            def deliver():
                conn, _ = server.accept()
                with conn:
                    conn.sendall((secret.strip()+'\n').encode())
            threading.Thread(target=deliver,daemon=True).start()
        result=adb('shell','am','instrument','-w','-r','-e','class','app.daiyu.android.model.generation.CloudResearch#lookup',
            '-e','route',route,'-e','readerId',reader,'-e','operation',mode,'-e','targetId',target,'-e','live','yes' if live else 'no',
            'app.daiyu.android.test/androidx.test.runner.AndroidJUnitRunner').decode(errors='replace')
        status=[]
        for line in result.splitlines():
            if line.startswith('INSTRUMENTATION_STATUS: research='):
                entry=line.partition('research=')[2]
                if len(entry)<12000 and not any(x in entry for x in secret.splitlines() if x):
                    status.append(entry)
                    print('research:',entry)
    if live:
        adb('reverse','--remove','tcp:31827')
    # Only accept the instrumented test's own completion marker. Stop the batch on
    # lost instrumentation or access/rate errors, rather than retrying a paid request.
    if not any(re.fullmatch(r'requests=\d+;complete=(true|false)',s) for s in status):
        raise SystemExit('No instrumented result; batch stopped')
    if live and ('authorized_base=true' not in status or 'requests=0;complete=false' in status):
        raise SystemExit('Unverified configuration; batch stopped')
    if any(re.search(r'^model=.*;http=(401|402|403|429)$',s) for s in status):
        raise SystemExit('Access or rate limit; batch stopped')
    return 'OK (1 test)' in result and any(s.endswith(';complete=true') for s in status)

# Predeclare all cases and rounds independently of results. Never rerun a failed trial.
plan = [(trial,i,op,name,path) for trial in range(1,3 if paired else 2)
        for i,(op,name) in enumerate(cases,1)
        for path in (('chat','native') if paired else (route,))]
passed = 0
for trial,i,op,name,path in plan:
    print(f'research-case: trial={trial};case={i};mode={op};route={path}')
    ok = lookup(op,name,path)
    passed += int(ok)
    print(f'research-result: trial={trial};case={i};mode={op};route={path};passed={int(ok)}')
print(f'research-total: passed={passed};planned={len(plan)}')
if passed != len(plan):
    raise SystemExit('Not all results verified; no automatic retry')
