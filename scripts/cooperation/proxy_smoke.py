"""CI: run the actual bundled guest on ephemeral HOME, without login."""
import asyncio, base64, gzip, json, os, socket, subprocess, sys, tempfile, urllib.request, urllib.error
from pathlib import Path

assets = Path('app/src/main/assets/proxy')
source = (assets / 'linux_gateway.py').read_text().replace('@DAIYU_LOCK@', (assets / 'requirements.lock').read_text())
source = source.replace('@DAIYU_MUSL@', (assets / 'requirements-musl.lock').read_text())
source = source.replace('# @DAIYU_CREDITS@', (assets / 'credits.py').read_text())
source = source.replace('# @DAIYU_AUTH@', (assets / 'authorization.py').read_text())
source = source.replace('# @DAIYU_TRAE@', (assets / 'trae_policy.py').read_text())
# Match ProxyGuest.command, including the default GZIPOutputStream compression level.
source = '\n'.join(line for line in source.split('\n') if not line.lstrip().startswith('# '))
payload = base64.b64encode(gzip.compress(source.encode(), compresslevel=6)).decode()
bootstrap = f'import base64,gzip;exec(gzip.decompress(base64.b64decode("{payload}")))'
def command(port):
    script = f"export TZ='UTC'; s='{bootstrap}'; port=18178; control={port}\n" + (assets / 'bootstrap.sh').read_text()
    assert len(script.encode()) < 32768 - 128
    return script


def container_case(case):
    # Only the disposable container executes package manager commands. No mounted checkout.
    image = 'alpine:3.24' if case == 'alpine' else 'debian:trixie-slim'
    cid = subprocess.check_output(['docker', 'run', '--rm', '-d', '--network=host', image, 'sleep', '900'], text=True).strip()
    try:
        run = ['docker', 'exec', cid, '/bin/sh', '-c']
        subprocess.run(run + ['! command -v python3'], check=True)
        denied = subprocess.run(['docker', 'exec', '-u', '65534', '-e', 'HOME=/tmp', cid, '/bin/sh', '-c', command(1)],
                                text=True, stdout=subprocess.PIPE, timeout=60)
        assert denied.returncode and denied.stdout.strip() in ('DY:index', 'DY:packages'), denied.stdout[:100]
        if case == 'venv':
            subprocess.run(run + ['apt-get -qq update && apt-get -qq -y --no-install-recommends install python3 ca-certificates '
                                  '&& ! python3 -I -c "import ensurepip" 2>/dev/null'], check=True, stdout=subprocess.DEVNULL)
        for cold in (True, False):
            with socket.socket() as server:
                server.bind(('127.0.0.1', 0))
                server.listen(1)
                server.settimeout(12)
                proc = subprocess.Popen(run + [command(server.getsockname()[1])], stdout=subprocess.PIPE, text=True)
                stages = []
                for line in proc.stdout:
                    if line.startswith('DY:ready:'):
                        proof = line.strip().split(':')[-1]
                        break
                    if line.startswith('DY:'):
                        stages.append(line.strip()[3:])
                        print(case, stages[-1], flush=True)
                else:
                    raise RuntimeError('no ready receipt: ' + str(stages))
                with server.accept()[0] as sock, sock.makefile('rb') as stream:
                    sock.settimeout(10)
                    assert len(proof) == 64 and stream.readline().decode().strip() == proof
                    sock.sendall(b'{"action":"snapshot"}\n')
                    state = json.loads(stream.readline())
                    assert not state['channels'] and not state['automation']['enabled']
                assert proc.wait(timeout=15) == 0
                assert stages[-2:] == ['loading', 'bind'], stages
                if cold:
                    assert 'packages' in stages and 'verify_python' in stages and 'dependencies' in stages
                else:
                    assert stages == ['python_ok', 'loading', 'bind'], stages
        print(case, 'permission failure, cold start and cached restart passed')
    finally:
        subprocess.run(['docker', 'rm', '-f', cid], check=True)

if len(sys.argv) == 2:
    assert sys.argv[1] in ('debian', 'venv', 'alpine')
    container_case(sys.argv[1])
    sys.exit(0)

command(65535)
# Offline policy check with two regional channels offering the same route.
import runpy
from types import SimpleNamespace
old_argv = sys.argv
try:
    sys.argv = ['gateway', '18178', '18179']
    module = runpy.run_path(str(assets / 'linux_gateway.py'))
    policy = module['ModelPolicy']
finally:
    sys.argv = old_argv
class TestPool:
    def disabled_channels(self): return set()
    def _route_id(self, doc, model): return 'workbuddy:' + model
    def _models_by_account_raw(self): return [(d, [{'id': 'workbuddy:x'}]) for d in docs]
    def _is_usable(self, *args, **kwargs): return True
class Filtered(policy, TestPool):
    pass
docs = [SimpleNamespace(channel_id=c, uid='0') for c in ('buddy', 'workbuddy')]
filtered = Filtered()
filtered.load_models({'daiyu_closed': {'buddy': ['workbuddy:x']}}, docs)
assert [r['id'] for r in filtered.models()] == ['x']
assert not filtered._is_usable(docs[0], 'x') and filtered._is_usable(docs[1], 'x') and filtered.models()
filtered.set_model('model', json.dumps(['workbuddy', 'workbuddy:x', False]), {'workbuddy': ['workbuddy:x']})
assert not filtered.models() and filtered._is_usable(docs[0], '*')
# Simulate only the upstream boundary; the bundled ASGI wrapper and routing hooks
# are real. Cross a worker boundary before sending the response on the parent task.
class TransportPool(TestPool):
    def _chat_safe(self, doc, body):
        if body['result'] == 'fail':
            raise ConnectionError('test transport')
        return object()

    def chat_failover(self, payload):
        for doc, result in payload['picks']:
            body = {'model': payload['model'], 'result': result}
            try:
                return doc, self._chat_safe(doc, body)
            except ConnectionError:
                pass
        raise ConnectionError('no response')

class RoutedPool(policy, TransportPool):
    pass

async def check_attribution():
    cases = {
        'stream': ([(docs[0], 'ok')], True, 200),
        'failover': ([(docs[0], 'fail'), (docs[1], 'ok')], False, 200),
        'failed': ([(docs[1], 'fail'), (docs[0], 'fail')], False, 502),
        'unrouted': ([], False, 503),
    }
    pool = RoutedPool()
    pool.load_models({}, docs)
    pool.models()
    events = []

    async def asgi(scope, receive, send):
        picks, streaming, code = cases[scope['fixture']]
        try:
            await asyncio.to_thread(pool.chat_failover, {'model': 'x', 'picks': picks})
            assert code == 200
        except ConnectionError:
            assert code != 200
        mime = b'text/event-stream; charset=utf-8' if streaming else b'application/json'
        await send({'type': 'http.response.start', 'status': code, 'headers': [(b'content-type', mime)]})
        await send({'type': 'http.response.body', 'body': b''})

    app = module['local_gateway'](asgi, {'buddy', 'workbuddy'}, 'test', lambda *args: events.append(args), pool)

    async def invoke(case, authorized=True):
        async def send(_):
            pass
        headers = [(b'authorization', b'Bearer test')] if authorized else []
        await app({'type': 'http', 'method': 'POST', 'path': '/v1/chat/completions',
                   'headers': headers, 'fixture': case}, None, send)
        assert module['request_channel'].get() is None

    await asyncio.gather(*(invoke(c) for c in cases), invoke('stream', authorized=False))
    assert sorted((cid, stream, code) for cid, stream, ms, code in events if ms >= 0) == sorted([
        ('buddy', True, 200), ('workbuddy', False, 200), ('buddy', False, 502), ('', False, 503),
    ]), events

asyncio.run(check_attribution())
print('request attribution: worker, concurrent channels, stream, failover, final error, unauthenticated', flush=True)

with tempfile.TemporaryDirectory() as home, socket.socket() as server:
    server.bind(('127.0.0.1', 0))
    server.listen(1)
    server.settimeout(15)
    # Simulate an upgrade from the former user-configurable renewal policy.
    book = Path(home) / '.daiyu-proxy/profile/.wbspy/credit-book.json'
    book.parent.mkdir(parents=True)
    book.with_name('config.json').write_text(json.dumps({'automation': {'mode': 'daily', 'daily_at': '23:59',
                                                                       'enabled': False, 'interval_minutes': 180}}))
    book.write_text(json.dumps({'trae': {'auto_renew': False, 'ahead_days': 2, 'minimum': 321}}))
    proc = subprocess.Popen([sys.executable, '-I', '-c', bootstrap, '18178', str(server.getsockname()[1]), bootstrap],
                            stdout=subprocess.PIPE, text=True, env={'HOME':home, 'PATH':os.environ['PATH']})
    try:
        for line in proc.stdout:
            if line.startswith('DY:ready:'):
                proof = line.strip().split(':')[-1]
                break
            if line.startswith('DY:'):
                print(line.strip(), flush=True)
        else:
            raise RuntimeError('gateway failed to start')
        with server.accept()[0] as sock, sock.makefile('rb') as stream:
            sock.settimeout(10)
            assert stream.readline().decode().strip() == proof
            def call(action, value=''):
                sock.sendall(json.dumps(dict(action=action,value=value)).encode()+b'\n')
                data = json.loads(stream.readline())
                assert not data.get('error'), action
                return data
            state = call('snapshot', 'cold')
            assert not state['channels'] and state['days'] == [0]*7 and state['paused_models'] == []
            assert state['policy_options']['expiry_first'] and state['policy_options']['ahead_days'] == 7
            assert call('policy_window_hours', '72')['policy_options']['window_hours'] == 72
            assert state['policy_options']['auto_renew'] and state['policy_options']['minimum'] == 321
            saved = json.loads(book.read_text())['trae']
            assert saved['auto_renew'] and saved['ahead_days'] == 7 and saved['minimum'] == 321
            assert call('snapshot')['policy_options']['window_hours'] == 72
            registry, = Path(home).glob('.daiyu-proxy/runtime-*/wbspy/channels.py')
            import runpy
            channels = runpy.run_path(str(registry))['CHANNELS']
            providers = state['providers']
            expected = [k for k, ch in channels.items() if 'chat' in ch.capabilities]
            assert expected and [p['id'] for p in providers] == expected
            assert 'zcode' in expected and 'trae' in expected
            for p in providers:
                ch = channels[p['id']]
                assert p['name'] == ch.name
                assert p['method'] in ('browser', 'qr') and p['method'] in ch.method.split('+')
            auth = call('add', 'trae')
            assert '127.0.0.1:18080' in auth['hint']
            assert 'code_challenge' not in auth['url']
            assert 'code_verifier_session' not in auth['url']
            assert 'sharecode' not in auth['url'].lower()
            sock.sendall(json.dumps(dict(action='paste', value='http://localhost/authorize?refresh_token=' + 'x'*5000 + '&state=wrong')).encode()+b'\n')
            assert json.loads(stream.readline()) == {'error': True, 'auth_issue': 'session', 'auth_http': 0}
            assert call('snapshot')['logs'][0]['auth_issue'] == 'session'
            malformed = 'http://localhost/authorize?authCodeInfo=%7B%22other%22%3A%22offline-private-fixture%22%7D'
            sock.sendall(json.dumps(dict(action='paste', value=malformed)).encode()+b'\n')
            assert json.loads(stream.readline()) == {'error': True, 'auth_issue': 'code_format', 'auth_http': 0}
            assert call('poll')['authorization'] == 'pending'
            # Metadata only: no code, no usable credentials and no network exchange.
            metadata = 'http://localhost/authorize?userInfo=offline-private-fixture'
            sock.sendall(json.dumps(dict(action='paste', value=metadata)).encode()+b'\n')
            assert json.loads(stream.readline()) == {'error': True, 'auth_issue': 'missing', 'auth_http': 0}
            outcome = call('poll')
            assert outcome['authorization'] == 'pending'  # no invalid callback delivered
            assert 'offline-private-fixture' not in str(outcome) and 'error' not in outcome
            assert [e['auth_issue'] for e in outcome['logs']] == ['missing', 'code_format', 'session']
            assert all(e['channel'] == 'trae' and e['code'] == 0 and e['ms'] >= 0 for e in outcome['logs'])
            assert outcome['days'] == [0]*7 and not outcome['channels']
            assert call('clear')['logs'] == []
            call('cancel')
            assert call('add', 'trae')['hint']
            call('cancel')
            assert call('ping')['ok']
            for action in ('add', 'channel'):
                sock.sendall(json.dumps(dict(action=action, value='not-a-provider')).encode()+b'\n')
                assert json.loads(stream.readline())['error']
            print('registry:', len(channels), 'chat providers:', expected)
            runtime = registry.parent.parent
            subprocess.run([str(runtime / 'bin/python'), '-I', 'scripts/cooperation/proxy_authorization_check.py', str(runtime)],
                           check=True, timeout=25, env={'HOME':home, 'PATH':os.environ['PATH']})
            cfg, = Path(home).rglob('.wbspy/config.json')
            gw = json.loads(cfg.read_text())['gateway']
            assert gw['enabled'] and gw['vision'] and not gw['aggregate'] and not gw['memory_inject'] and not gw['fallback_groups']
            auto = state['automation']
            assert auto['interval_minutes'] == 180 and not auto['enabled'] and not auto['history'] and auto['count'] == 0
            assert auto['checkins'] == {'buddy': 0, 'trae': 0}
            assert 'mode' not in auto and 'daily_at' not in auto and not auto['alive']
            assert json.loads(cfg.read_text())['automation']['mode'] == 'interval'
            assert call('credits_enabled','true')['automation']['alive']
            assert call('credits_interval','20')['automation']['interval_minutes'] == 20
            assert call('credits_restart')['automation']['alive']
            assert not call('credits_enabled','false')['automation']['alive']
            for action, value in [('policy_minimum','-1'),('policy_window_hours','169'),('trae_ahead_days','2'),('trae_auto_renew','false'),('credits_interval','4'),('credits_daily','08:45'),('credits_run','')]:
                sock.sendall(json.dumps(dict(action=action,value=value)).encode()+b'\n')
                assert json.loads(stream.readline())['error']
            assert call('strategy','优先级')['strategy'] == '优先级'
            assert call('threshold','24')['threshold'] == 24
            assert call('floor','6.25')['floor'] == 6.25
            assert len(state['week']) == 7 and not any(d['channels'] for d in state['week'])
            # Even a legacy disabled preference cannot pause the bounded metadata log.
            old = json.loads(cfg.read_text())
            old['daiyu_trace'] = False
            cfg.write_text(json.dumps(old))
            assert 'trace' not in call('strategy', '优先级')
            sock.sendall(b'{"action":"trace"}\n')
            assert json.loads(stream.readline())['error']
            local_key = call('key')['key']
            assert len(local_key) == 64
            def check_log():
                # Invalid fixture, no accounts and no upstream traffic.
                request = urllib.request.Request('http://127.0.0.1:18178/v1/chat/completions', data=b'{}',
                    headers={'Authorization': 'Bearer ' + local_key, 'Content-Type': 'application/json'})
                try:
                    urllib.request.urlopen(request, timeout=5)
                    raise AssertionError('unexpected success')
                except urllib.error.HTTPError as error:
                    code = error.code
                entry, = call('snapshot')['logs']
                assert set(entry) == {'date', 'time', 'channel', 'code', 'ms'}
                assert entry['code'] == code and entry['ms'] >= 0 and not entry['channel']
            check_log()
            assert call('clear')['logs'] == []
            check_log()
            for path, code in [('/api/accounts',404),('/v1/models',401)]:
                try:
                    urllib.request.urlopen('http://127.0.0.1:18178'+path,timeout=5)
                    raise AssertionError(path)
                except urllib.error.HTTPError as error:
                    assert error.code == code
            assert call('ping')['ok']
        assert proc.wait(timeout=12) == 0
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait()
