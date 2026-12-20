"""Single-use runner. No credential in command arguments, device storage or reports."""
import os, re, socket, subprocess, threading

secret = os.environ.pop('RESEARCH_AUTH', '').strip()
mode = os.environ['MODE']
route = os.environ['ROUTE']
target = os.environ['TARGET']
live = os.environ['LIVE'] == 'true'
if not re.fullmatch(r'[a-zA-Z0-9][a-zA-Z0-9._/-]{0,80}', target) or mode not in ('i2v','t2v','t2i','i2i'):
    raise SystemExit('Invalid public test case')
if route not in ('native','chat') or (not live and route=='native'):
    raise SystemExit('Invalid route')
if live and len(secret.strip().splitlines()) != 2:
    raise SystemExit('No temporary configuration')

def adb(*args):
    return subprocess.run(['adb',*args], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=True).stdout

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
        '-e','route',route,'-e','operation',mode,'-e','targetId',target,'-e','live','yes' if live else 'no',
        'app.daiyu.android.test/androidx.test.runner.AndroidJUnitRunner').decode(errors='replace')
    status=[]
    for line in result.splitlines():
        if line.startswith('INSTRUMENTATION_STATUS: research='):
            entry=line.partition('research=')[2]
            if len(entry)<12000 and not any(x in entry for x in secret.splitlines() if x):
                status.append(entry)
                print('research:',entry)
    if 'OK (1 test)' not in result or not any('complete=true' in s for s in status):
        raise SystemExit('No verified result; no automatic retry')
