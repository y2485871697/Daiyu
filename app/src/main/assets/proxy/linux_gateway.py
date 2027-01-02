"""Daiyu Linux guest. No web admin, snapshot import, desktop or shared home."""
import collections
import contextvars
import re
import datetime
import hashlib
import hmac
import io
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import threading
import time
import urllib.request
import zipfile

REV = 'cbd9a84fd5488e2f0dd71ad68fa2cba8205daf5f'
DIGEST = '2c0f62baff5473369ee3a1152636ee74e5b7f472ac38cc459b20375823eba3c0'
ARCHIVE = 'https://codeload.github.com/y2485871697/workbuddy-switch-python/zip/' + REV
LOCK = '''@DAIYU_LOCK@'''
ALPINE = Path('/etc/alpine-release').is_file()
if ALPINE:
    # Alpine uses musl wheels; keep the Debian lock and its runtime cache unchanged.
    overrides = {line.split('==')[0]: line for line in '''@DAIYU_MUSL@'''.splitlines()}
    LOCK = ''.join(overrides.get(line.split('==')[0], line) + '\n' for line in LOCK.splitlines())
BASE = Path.home() / '.daiyu-proxy'
HOME = BASE / 'profile'
ENV = BASE / ('runtime-' + REV[:12] + '-' + hashlib.sha256(LOCK.encode()).hexdigest()[:12] + '-%d.%d' % sys.version_info[:2])
PYTHON = ENV / 'bin/python'
LOOP = '127.0.0.1'
POLICIES = {'顺序轮换': 'round-robin', '优先级': 'priority', '均衡分配': 'balanced'}
PORT, CONTROL = map(int, sys.argv[1:3])


def stage(name):
    print('DY:' + name, flush=True)


def prepare():
    if sys.version_info < (3, 9):
        raise RuntimeError('python')
    BASE.mkdir(mode=0o700, exist_ok=True)
    HOME.mkdir(mode=0o700, exist_ok=True)
    os.chdir(BASE)
    marker = ENV / 'ready'
    if not marker.is_file() or marker.read_text() != DIGEST:
        stage('venv')
        def setup(args):
            subprocess.run(args, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=90)
        setup([sys.executable, '-I', '-m', 'venv', '--without-pip', str(ENV)])
        stage('pip')
        if ALPINE:
            # Use distro pip as a driver only; --python targets the isolated environment.
            pip = [sys.executable, '-I', '-m', 'pip', '--isolated', '--python', str(PYTHON)]
        else:
            setup([str(PYTHON), '-I', '-m', 'ensurepip', '--upgrade', '--default-pip'])
            pip = [str(PYTHON), '-I', '-m', 'pip', '--isolated']
        stage('download')
        with urllib.request.urlopen(ARCHIVE, timeout=40) as response:
            raw = response.read(16 * 1024 * 1024)
        if hashlib.sha256(raw).hexdigest() != DIGEST:
            stage('integrity')
            raise ValueError('release')
        stage('dependencies')
        (ENV / 'requirements.lock').write_text(LOCK)
        subprocess.run(pip + ['install',
                        '--disable-pip-version-check', '--only-binary=:all:',
                        '--require-hashes', '-r', str(ENV / 'requirements.lock')], timeout=240, check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        prefix = 'workbuddy-switch-python-' + REV + '/'
        with zipfile.ZipFile(io.BytesIO(raw)) as archive:
            for key in archive.namelist():
                if not key.startswith(prefix) or key.endswith('/'):
                    continue
                path = key[len(prefix):]
                if path in ('LICENSE', 'NOTICE.md') or path.startswith('wbspy/'):
                    if '..' in Path(path).parts or Path(path).is_absolute():
                        raise ValueError('path')
                    target = ENV / path
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(archive.read(key))
        (ENV / 'ready').write_text(DIGEST)
    stage('loading')
    os.execv(str(PYTHON), [str(PYTHON), '-I', '-c', sys.argv[3], str(PORT), str(CONTROL), sys.argv[3], 'serve'])


# @DAIYU_AUTH@


# @DAIYU_CREDITS@


# @DAIYU_TRAE@


# A model id can be shared by two regional channels. Apply the same per-channel
# rule to directory publication, normal selection, affinity and failover.
request_channel = contextvars.ContextVar('request_channel', default=None)


def note_channel(doc):
    # Updating a ContextVar binding inside a child task/worker does not flow
    # back to the outer ASGI sender. Share only a request-local metadata cell.
    cell = request_channel.get()
    if cell is not None:
        cell[0] = doc.channel_id


def local_model_id(cid, raw):
    lane = 'workbuddy' if cid == 'buddy' else cid
    return raw.removeprefix(lane + ':') or raw


def model_owner(doc):
    return hashlib.sha256(json.dumps([doc.channel_id, doc.uid]).encode()).hexdigest()


class ModelPolicy:
    # Persist independently of config: catalogs can finish on request workers
    # while the control thread is saving unrelated settings.
    def load_models(self, cfg, previous=(), path=None):
        self.model_path = path
        self.model_lock = threading.Lock()
        if path and path.exists():
            self._publish(json.loads(path.read_text()))
        else:
            self._save(dict(selected={}, closed=cfg.get('daiyu_closed', {}),
                            paused=cfg.get('daiyu_paused_models', []),
                            pending=sorted({model_owner(d) for d in previous})))

    def _publish(self, state):
        self.selected = {c: frozenset(rows) for c, rows in state['selected'].items()}
        self.paused = frozenset(state['paused'])
        self.closed = state['closed']
        self.model_state = state

    def _save(self, state):
        if self.model_path:
            from wbspy.automation import _write_json
            _write_json(self.model_path, state)
        self._publish(state)

    def _models_by_account_raw(self, *args, **kwargs):
        rows = super()._models_by_account_raw(*args, **kwargs)
        # Legacy profiles only recorded exclusions. Import each pre-upgrade
        # account's first nonempty catalog once, never a later login's rows.
        if self.model_state['pending']:
            with self.model_lock:
                pending = set(self.model_state['pending'])
                selected = self.model_state['selected'].copy()
                for doc, items in rows:
                    if not items or model_owner(doc) not in pending:
                        continue
                    cid = doc.channel_id
                    pending.remove(model_owner(doc))
                    selected[cid] = sorted(set(selected.get(cid, ())) |
                        ({r['id'] for r in items} - set(self.closed.get(cid, ()))))
                if len(pending) != len(self.model_state['pending']):
                    self._save(dict(self.model_state, selected=selected, pending=sorted(pending)))
        return rows

    def set_model(self, op, value, catalog):
        with self.model_lock:
            if op == 'model_power':
                mid, opened = json.loads(value)
                if not isinstance(opened, bool) or not any(local_model_id(c, raw) == mid
                        for c, rows in catalog.items() for raw in rows):
                    raise ValueError('model')
                paused = self.paused - {mid} if opened else self.paused | {mid}
                self._save(dict(self.model_state, paused=sorted(paused)))
            else:
                cid, raw, opened = json.loads(value)
                if raw not in catalog.get(cid, ()) or not isinstance(opened, bool):
                    raise ValueError('model')
                selected = set(self.selected.get(cid, ()))
                disabled = set(self.closed.get(cid, ()))
                if opened:
                    selected.add(raw)
                    disabled.discard(raw)
                else:
                    selected.discard(raw)
                    disabled.add(raw)
                self._save(dict(self.model_state, closed={**self.closed, cid: sorted(disabled)},
                                selected={**self.model_state['selected'], cid: sorted(selected)}))

    def _blocked(self, model, doc=None):
        return model in self.paused or (doc is not None and
                self._route_id(doc, model) not in self.selected.get(doc.channel_id, ()))

    def _check_model(self, model, doc=None):
        if self._blocked(model, doc) or (doc is None and not self.model_state['pending'] and not any(
                local_model_id(c, raw) == model for c, rows in self.selected.items() for raw in rows)):
            from wbspy.upstream import UpstreamError
            raise UpstreamError(403, 'model_disabled', '模型或渠道已关闭。')

    def _is_usable(self, doc, model, now=None, lane=None):
        if model != '*' and self._blocked(model, doc):
            return False
        return super()._is_usable(doc, model, now, lane=lane)

    def models(self):
        seen = {}
        for doc, rows in self._models_by_account_raw():
            cid = doc.channel_id
            if cid in self.disabled_channels():
                continue
            for row in rows:
                raw = row['id']
                mid = local_model_id(cid, raw)
                if mid in seen or mid in self.paused or raw not in self.selected.get(cid, ()):
                    continue
                # Keep route ids private; never alter the per-account routing cache.
                data = dict(id=mid, name=mid, object='model', owned_by='wbspy')
                # Only publish capability metadata, never upstream labels or pricing.
                extra = row.get('wbspy') or {}
                for field in ('region', 'supports_images', 'supported_efforts', 'context_length',
                              'function', 'multimodal', 'thinking', 'member_only'):
                    if field in row or field in extra:
                        data[field] = row.get(field, extra.get(field))
                if data.get('supports_images') is True:
                    data['input'] = ['text', 'image']
                seen[mid] = data
        return list(seen.values())

    def _chat_safe(self, doc, body):
        # If all attempts fail, use the last account actually called, not a
        # model prefix shared by multiple regions or an account never used.
        # A setting may change after reservation, including during failover.
        self._check_model(body['model'], doc)
        note_channel(doc)
        return super()._chat_safe(doc, body)

    def chat_failover(self, payload, *args, **kwargs):
        self._check_model(payload['model'])
        doc, response = super().chat_failover(payload, *args, **kwargs)
        note_channel(doc)
        return doc, response


def local_gateway(gateway, providers, key, record_response, pool):
    async def limited(scope, receive, send):
        if scope['type'] != 'http':
            return await gateway(scope, receive, send)
        path = scope['path']
        route = (scope['method'], path)
        status = 404
        if route in (('GET', '/v1/models'), ('POST', '/v1/chat/completions')):
            auth = dict(scope['headers']).get(b'authorization', b'')
            status = 0 if hmac.compare_digest(auth, b'Bearer ' + key.encode()) else 401
        if status:
            await send({'type': 'http.response.start', 'status': status, 'headers': []})
            await send({'type': 'http.response.body', 'body': b''})
            return
        if route[0] == 'GET':
            # The desktop handler adds unselected pseudo-models and rewrites
            # names with prices. Reuse only the pool's own catalog cache here.
            import asyncio
            from starlette.responses import JSONResponse
            try:
                response = JSONResponse(dict(object='list', data=await asyncio.to_thread(pool.models)))
            except Exception:
                response = JSONResponse(dict(error={'code': 'catalog_unavailable'}), status_code=503)
            return await response(scope, receive, send)
        cell = ['']
        token = request_channel.set(cell)
        started = time.monotonic()
        # Only bounded metadata is kept. Never store request or response content.
        async def counted(event):
            if event['type'] == 'http.response.start' and route[0] == 'POST':
                mime = dict(event.get('headers', ())).get(b'content-type', b'')
                elapsed = round((time.monotonic() - started) * 1000)
                cid = cell[0]
                code = event['status']
                record_response(cid if cid in providers else '', mime.startswith(b'text/event-stream'), elapsed, code)
            await send(event)
        try:
            await gateway(scope, receive, counted)
        finally:
            request_channel.reset(token)

    return limited


def usage_day(detail, stat, credits, providers):
    # Count responses at the same boundary as channel attribution and SSE.
    # LEDGER can miss a stream on shutdown, or close it on another day.
    # Integer-only history (and mixed upgrade days) lacks a full breakdown.
    streams = detail if isinstance(detail, int) else detail['streams']
    totals = {} if isinstance(detail, int) else detail['channels']
    hits = sum(v[0] for v in totals.values())
    count = hits if totals and hits >= streams else stat.get('requests', 0)
    return count, dict(stream=streams, tokens=stat.get('prompt_tokens', 0) + stat.get('completion_tokens', 0),
                       credits=credits, channels={k: v[0] for k, v in totals.items() if k in providers},
                       latency={k: round(v[1]/v[0]) for k, v in totals.items() if k in providers and v[0]})


def serve():
    os.environ['HOME'] = str(HOME)
    os.chdir(HOME)
    sys.path.insert(0, str(ENV))
    import uvicorn
    from wbspy.trae_client import bind_android
    proof = secrets.token_hex(32)
    install_trae_policy()
    bind_android(CONTROL, proof)
    from wbspy.channels import CHANNELS
    from wbspy.gateway import create_app
    from wbspy.login_session import LoginSessionManager
    from wbspy.pool import _can_refresh
    from wbspy.daiyu_pool import DaiyuPool
    from wbspy.credit_book import OPTIONS
    from wbspy.store import load_accounts, load_config, save_config
    from wbspy.usage import LEDGER
    providers = chat_catalog(CHANNELS)
    # Fixed local profile, independent of the Android master switch.
    cfg = load_config()
    cfg.setdefault('gateway', {}).update(enabled=True, aggregate=False, vision=True,
                                         memory_inject=False, fallback_groups=[], debug=False)
    auto = cfg.setdefault('automation', {})
    auto.setdefault('enabled', False)
    auto['mode'] = 'interval'
    auto.setdefault('interval_minutes', 180)
    auto.pop('daily_at', None)
    save_config(cfg)
    credits = Credits()
    class LocalPool(ModelPolicy, TraePolicy, DaiyuPool):
        pass
    accounts = load_accounts()
    pool = LocalPool(accounts)
    pool.credit_book = daily_credit_book()
    # Old profiles may override renewal. Restore adapter defaults before workers start.
    for key in ('auto_renew', 'ahead_days'):
        pool.credit_book.options[key] = OPTIONS[key][0]
    sessions = LoginSessionManager()
    keyfile = HOME / 'gateway.key'
    pool.load_models(cfg, accounts if keyfile.exists() else (), HOME / 'models.json')
    if not keyfile.exists():
        with keyfile.open('x') as out:
            out.write(secrets.token_hex(32))
    key = keyfile.read_text().strip()
    if len(key) != 64 or not key.isascii() or not key.isalnum():
        raise ValueError('key')
    gateway = create_app(pool, api_key=key)
    if not (gateway.state.gw_enabled and gateway.state.gw_vision and not gateway.state.gw_memory
            and not gateway.state.gw_aggregate):
        raise RuntimeError('profile')
    logs = collections.deque(maxlen=80)
    cache = {}
    login = InteractiveLogin(sessions)
    counts_file = HOME / 'streams.json'
    metrics = json.loads(counts_file.read_text()) if counts_file.exists() else {}

    usage_lock = threading.Lock()

    def record_request(cid, streaming, latency):
        today = str(datetime.date.today())
        with usage_lock:
            # Older profiles stored only the number of streams per date.
            old = metrics.get(today, 0)
            entry = old if isinstance(old, dict) else {'streams': old, 'channels': {}}
            entry['streams'] += int(streaming)
            if cid in providers:
                totals = entry['channels'].setdefault(cid, [0, 0])
                totals[0] += 1
                totals[1] += latency
            metrics[today] = entry
            while len(metrics) > 7:
                del metrics[min(metrics)]
            temp = counts_file.with_suffix('.tmp')
            try:
                temp.write_text(json.dumps(metrics))
                temp.replace(counts_file)
            except OSError:
                pass

    catalog_busy = threading.Lock()

    def update_catalog():
        if not catalog_busy.acquire(blocking=False):
            return
        try:
            rows = pool.models_by_account()
            data = {}
            for item in rows:
                if item['channel_id'] not in providers:
                    continue
                group = data.setdefault(item['channel_id'], set())
                group.update(m['id'] for m in item['models'] if isinstance(m.get('id'), str))
            cache['models'] = data
        except Exception:
            pass
        finally:
            catalog_busy.release()

    def refresh():
        threading.Thread(target=update_catalog, daemon=True).start()

    def snapshot():
        config = load_config().get('gateway') or {}
        policy = config.get('distribution') or 'round-robin'
        balances = pool._credits_cache()
        rows = []
        today = datetime.date.today()
        stats = LEDGER.summary()
        day = stats.get(str(today), {})
        docs = load_accounts()
        spent = pool.credit_book.by_day(docs, providers)
        days, week = [], []
        with usage_lock:
            for i in range(6, -1, -1):
                date = str(today - datetime.timedelta(days=i))
                detail = metrics.get(date, 0)
                stat = stats.get(date, {})
                count, record = usage_day(detail, stat, spent.get(date, {}), providers)
                days.append(count)
                week.append(record)
        now = int(time.time() * 1000)
        for cid in providers:
            accounts = []
            for doc in docs:
                if doc.channel_id != cid:
                    continue
                rec = balances.get(pool.credit_key(doc)) or {}
                usage = pool.credit_book.summary(doc, now)
                if cid == 'trae':
                    usage.update(token_expiry=doc.token_expires_at, renewable=_can_refresh(doc) and not doc.raw.get('traeReauth', False),
                                 renewed=doc.raw.get('traeRenewedAt', 0))
                credit = rec.get('total') if isinstance(rec, dict) else None
                identity = '••••' + str(doc.uid)[-4:] if len(str(doc.uid)) > 6 else '—'
                accounts.append(dict(usage=usage, identity=identity, name=account_name(doc), status='可用' if doc.api_ready and not doc.raw.get('traeReauth') else '待授权',
                                     credits=str(credit) if isinstance(credit, (float, int)) else '—'))
            if accounts:
                models = sorted(cache.get('models', {}).get(cid, set()))[:600]
                rows.append(dict(id=cid, closed=sorted(set(models) - pool.selected.get(cid, frozenset())),
                                 enabled=cid not in pool.disabled_channels(), accounts=accounts[:80], models=models))
        return dict(paused_models=sorted(pool.paused), policy_options=pool.credit_book.options, automation=credits.snapshot(docs), providers=list(providers.values()), channels=rows, logs=[x for x in logs.copy() if x['date'] == str(today)], week=week,
                    strategy=next((k for k, v in POLICIES.items() if v == policy), '顺序轮换'),
                    days=days,
                    floor=pool._credits_floor(), threshold=pool._priority_threshold(),
                    stream=week[-1]['stream'], tokens=day.get('prompt_tokens', 0)+day.get('completion_tokens', 0))

    def record_response(cid, streaming, elapsed, code):
        if cid:
            record_request(cid, streaming, elapsed)
        logs.appendleft(dict(date=str(datetime.date.today()), time=time.strftime('%H:%M:%S'),
                             channel=cid, code=code, ms=elapsed))

    def auth_issue(issue, started, code=0):
        # Reuse the bounded memory log, not chat traffic or usage counters.
        logs.appendleft(dict(date=str(datetime.date.today()), time=time.strftime('%H:%M:%S'),
                             channel='trae', code=code, ms=int((time.monotonic()-started)*1000),
                             auth_issue=issue))
        return dict(auth_issue=issue, auth_http=code)

    limited = local_gateway(gateway, providers, key, record_response, pool)
    stage('bind')
    server = uvicorn.Server(uvicorn.Config(limited, log_level='critical', access_log=False,
                                          proxy_headers=False, ws='none', timeout_graceful_shutdown=3))
    listener = socket.socket()
    listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    listener.bind((LOOP, PORT))
    listener.listen(64)
    worker = threading.Thread(target=server.run, kwargs={'sockets': [listener]}, daemon=True)
    worker.start()
    for _ in range(200):
        if server.started:
            break
        if not worker.is_alive():
            raise RuntimeError('startup')
        time.sleep(.05)
    if not server.started:
        raise TimeoutError('startup')
    pool.start_credits_sampler()
    pool.start_auto_refresh()
    refresh()
    # The parent learns the random proof via the process pipe, never the command line.
    stage('ready:' + proof)
    with socket.create_connection((LOOP, CONTROL), timeout=10) as control:
        control.settimeout(120)
        control.sendall((proof+'\n').encode())
        stream = control.makefile('rb')
        first_request = True
        while worker.is_alive():
            line = stream.readline(65537)
            if not line or len(line) > 65536:
                break
            msg = json.loads(line)
            op, value = msg['action'], msg.get('value', '')
            if op == 'stop':
                break
            if first_request:
                first_request = False
                credits.restart(cold=op == 'snapshot' and value == 'cold')
            started = time.monotonic()
            diagnostic = None
            if op == 'add' and value == 'trae':
                diagnostic = 'start'
            elif login.provider == 'trae' and op in ('paste', 'poll'):
                diagnostic = 'callback' if op == 'paste' else 'poll'
            try:
                result = {}
                if op in ('policy_expiry_first', 'policy_window_hours', 'policy_minimum', 'policy_cooldown'):
                    pool.credit_book.configure(op.partition('_')[2], value)
                elif op.startswith('credits_'):
                    credits.action(op, value)
                elif op == 'add':
                    result = login.start(providers[value])
                elif op == 'cancel':
                    login.close()
                elif op == 'paste':
                    raw = str(value or '').strip()
                    if len(raw) > 8000 or any(ord(ch) < 32 for ch in raw):
                        raise ValueError('callback')
                    parts = urlsplit(raw)
                    if (parts.scheme not in ('http', 'https') or parts.hostname not in ('127.0.0.1', 'localhost')
                            or parts.path.rstrip('/') != '/authorize' or parts.username is not None):
                        raise ValueError('callback')
                    try:
                        params = trae_callback(parts.query)
                    except MissingTraeRefresh:
                        diagnostic = 'missing' if login.provider == 'trae' else None
                        raise
                    except InvalidTraeCode:
                        diagnostic = 'code_format' if login.provider == 'trae' else None
                        raise
                    diagnostic = 'session' if login.provider == 'trae' else None
                    sessions.paste_trae(login.ticket, params)
                    diagnostic = None
                elif op == 'poll' and login.ticket:
                    outcome = pool.poll_login(login, load_accounts)
                    status = outcome['status']
                    if diagnostic and status == 'failed':
                        issue, code = trae_failure(outcome.get('error'))
                        if (issue, code) == ('pkce', 400) and outcome.get('diagnosis'):
                            issue = 'pkce:' + outcome['diagnosis']
                        result.update(auth_issue(issue, started, code))
                    elif diagnostic and status == 'expired':
                        result.update(auth_issue('expired', started))
                    del outcome  # do not retain raw errors or account metadata in the control loop
                    diagnostic = 'refresh' if diagnostic and status == 'success' else None
                    if status in ('success', 'failed', 'expired'):
                        login.close()
                        if status == 'success':
                            pool.request_credit_sample()
                            pool.invalidate_model_cache()
                            refresh()
                    result['authorization'] = status
                elif op in ('model', 'model_power'):
                    pool.set_model(op, value, cache.get('models', {}))
                elif op in ('floor', 'threshold'):
                    if len(value) > 10 or not re.fullmatch(r'[0-9]+(?:\.[0-9]{1,2})?', value):
                        raise ValueError('amount')
                    if op == 'floor':
                        pool.set_credits_floor(float(value))
                    elif pool._distribution() == 'priority':
                        pool.set_priority_threshold(float(value))
                    else:
                        raise ValueError('strategy')
                elif op in ('strategy', 'channel'):
                    cfg = load_config()
                    gw = cfg.setdefault('gateway', {})
                    if op == 'strategy':
                        gw['distribution'] = POLICIES[value]
                    else:
                        disabled = pool.disabled_channels() ^ {providers[value]['id']}
                        gw['disabled_channels'] = sorted(disabled)
                    save_config(cfg)
                    pool.invalidate_model_cache()
                    if op == 'channel':
                        refresh()
                elif op == 'clear':
                    logs.clear()
                elif op == 'refresh':
                    pool.request_credit_sample()
                    pool.invalidate_model_cache()
                    refresh()
                elif op == 'key':
                    result['key'] = key
                elif op == 'ping':
                    control.sendall(b'{"ok":true}\n')
                    continue
                elif op != 'snapshot':
                    raise ValueError('action')
                result.update(snapshot())
            except Exception:
                result = {'error': True}
                if diagnostic:
                    result.update(auth_issue(diagnostic, started))
            control.sendall(json.dumps(result, ensure_ascii=False).encode() + b'\n')
    login.close()
    credits.stop.set()
    server.should_exit = True
    worker.join(5)


if __name__ == '__main__':
    os.umask(0o077)
    if len(sys.argv) == 4:
        prepare()
    else:
        serve()
