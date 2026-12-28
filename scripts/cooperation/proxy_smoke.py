"""CI: run the actual bundled guest on empty ephemeral HOME, without login."""
import base64, gzip, json, os, socket, subprocess, sys, tempfile, urllib.request, urllib.error
from pathlib import Path

assets = Path('app/src/main/assets/proxy')
source = (assets / 'linux_gateway.py').read_text().replace('@DAIYU_LOCK@', (assets / 'requirements.lock').read_text())
source = source.replace('# @DAIYU_CREDITS@', (assets / 'credits.py').read_text())
payload = base64.b64encode(gzip.compress(source.encode())).decode()
bootstrap = f'import base64,gzip;exec(gzip.decompress(base64.b64decode("{payload}")))'
assert len(bootstrap) < 32000
with tempfile.TemporaryDirectory() as home, socket.socket() as server:
    server.bind(('127.0.0.1', 0))
    server.listen(1)
    server.settimeout(15)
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
            state = call('snapshot')
            assert len(state['providers']) == 5 and not state['channels'] and state['days'] == [0]*7
            cfg, = Path(home).rglob('.wbspy/config.json')
            gw = json.loads(cfg.read_text())['gateway']
            assert gw['enabled'] and gw['vision'] and not gw['aggregate'] and not gw['memory_inject'] and not gw['fallback_groups']
            auto = state['automation']
            assert auto['interval_minutes'] == 180 and not auto['enabled'] and not auto['history'] and auto['count'] == 0
            assert call('credits_daily','08:45')['automation']['daily_at'] == '08:45'
            assert call('credits_enabled','true')['automation']['alive']
            assert call('credits_interval','20')['automation']['interval_minutes'] == 20
            assert call('credits_restart')['automation']['alive']
            assert not call('credits_enabled','false')['automation']['alive']
            for action, value in [('credits_interval','4'),('credits_daily','25:00'),('credits_run','')]:
                sock.sendall(json.dumps(dict(action=action,value=value)).encode()+b'\n')
                assert json.loads(stream.readline())['error']
            assert call('strategy','优先级')['strategy'] == '优先级'
            assert call('threshold','24')['threshold'] == 24
            assert call('floor','6')['floor'] == 6
            assert call('trace')['trace'] and call('clear')['logs'] == []
            for path, code in [('/api/accounts',404),('/v1/models',401)]:
                try:
                    urllib.request.urlopen('http://127.0.0.1:18178'+path,timeout=5)
                    raise AssertionError(path)
                except urllib.error.HTTPError as error:
                    assert error.code == code
            assert len(call('key')['key']) == 64 and call('ping')['ok']
        assert proc.wait(timeout=12) == 0
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait()
