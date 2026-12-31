"""Guest-only bindings for the pinned wbspy. No mutation of the shared runtime on disk."""
import math
import select


class TraeRequest:
    def __init__(self, payload, disconnected):
        self.used = 0
        self.trae = self.committed = False
        self.disconnected = disconnected
        session = payload.get('session_id')
        self.session = session if isinstance(session, str) and session.strip() else secrets.token_hex(16)

    def check(self):
        from wbspy.upstream import UpstreamError
        if self.disconnected():
            raise UpstreamError(499, 'client_closed', '客户端已断开。')
        if self.committed:
            raise UpstreamError(502, 'upstream_interrupted', '响应已开始，不再重试。')


_trae_request = contextvars.ContextVar('trae_request', default=None)


def native_response(base):
    class BudgetResponse(base):
        def __init__(self, sock, reader):
            from wbspy.upstream import UpstreamError
            request = _trae_request.get()
            # Poll from the original ASGI worker. Raising closes the socket via native_chat,
            # which also cancels the OkHttp call or backoff on the Android side.
            deadline = time.monotonic() + 240
            while not select.select([sock], [], [], 0.08)[0]:
                request.check()
                if time.monotonic() >= deadline:
                    raise UpstreamError(504, 'local_queue_timeout', '等待响应超时。')
            request.check()
            header = reader.readline(32)
            receipt = re.fullmatch(rb'used:([123]):(ok|busy|cancelled|error)\n', header)
            if not receipt or not request.used < int(receipt[1]) <= 3:
                raise UpstreamError(503, 'bridge_unavailable', '本机通道中断。')
            request.used = int(receipt[1])
            if receipt[2] == b'busy':
                raise UpstreamError(429, 'daiyu_pool_busy', '排队超时。', retry_after=1)
            if receipt[2] == b'cancelled':
                raise UpstreamError(499, 'client_closed', '请求已取消。')
            request.committed = receipt[2] == b'ok'
            super().__init__(sock, reader)
    return BudgetResponse


def _text_value(value):
    return value.strip() if isinstance(value, str) else ''


def _positive(value):
    if isinstance(value, str) and re.fullmatch('[0-9]{1,16}', value):
        value = int(value)
    return value if type(value) is int and 0 < value < 10**16 else 0


def trae_auth(result, previous, now):
    token = _text_value(result.get('Token')) or _text_value(result.get('access_token'))
    if not token:
        raise ValueError('TRAE 换票响应缺少 Token。')
    refresh = _text_value(result.get('RefreshToken')) or _text_value(result.get('refreshToken'))
    expires = _positive(result.get('TokenExpireAt')) or _positive(result.get('tokenExpireAt'))
    if expires and expires < 10**12:
        expires *= 1000
    if not expires:
        duration = _positive(result.get('TokenExpireDuration')) or _positive(result.get('tokenExpireDuration'))
        expires = now + duration * 1000 if duration else None
    return dict(accessToken=token, refreshToken=refresh or previous, expiresAt=expires)


def trae_login(ticket):
    from wbspy.login_flows import trae
    from wbspy.document import parse_auth
    if not ticket.callback:
        return None
    try:
        previous = _text_value(trae._parse_callback(ticket.callback).get('refresh'))
        if not previous:
            raise ValueError('callback')
        data = trae._exchange_refresh(previous)
        auth = trae_auth(data.get('Result') or data.get('result') or data, previous, int(time.time()*1000))
        info = trae._user_info(auth['accessToken'])
        uid = info.get('UserID') or info.get('userId') or info.get('uid')
        uid = str(uid).strip() if type(uid) in (int, str) else ''
        if not uid or uid.lower() in ('0', 'trae-user', 'null', 'none'):
            raise ValueError('identity')
        nickname = _text_value(info.get('ScreenName') or info.get('screenName')) or 'TRAE 用户 ' + uid[-4:]
        return parse_auth(dict(account=dict(uid=uid, nickname=nickname), channel='trae',
                               auth=dict(auth, domain='api.trae.com.cn'), device_id=secrets.token_hex(16)))
    except Exception as exc:
        # The session manager retains str(exc); never let transport diagnostics reach it.
        issue, code = trae_failure(str(exc))
        if issue == 'exchange' and 400 <= code < 600:
            raise ValueError(f'TRAE ExchangeToken 失败（HTTP {code}）') from None
        if str(exc) == 'TRAE 换票响应缺少 Token。':
            raise ValueError('TRAE 换票响应缺少 Token。') from None
        raise ValueError('TRAE identity unavailable') from None


def trae_checkin(client):
    def status():
        data = client._post('status')
        if type(data.get('code')) is bool or data.get('code', 0) not in (0, '0'):
            raise ValueError('status')
        return client._flags(data)
    try:
        before = status()
        if before['checked_in'] is True:
            return {'checkin': '今日已签'}
        if before['enable'] is False:
            return {'checkin': '未开放签到活动'}
        if before['checked_in'] is False:
            code = client._post('claim').get('code')
            if type(code) in (int, str) and code in (0, '0') and status()['checked_in'] is True:
                credits = _positive(before.get('credits'))
                return {'checkin': '签到成功' + (f' +{credits} 积分' if credits else '')}
    except Exception:
        pass
    return {'checkin': '失败：未确认本次领取'}


class InvalidRenewal(Exception):
    pass


def renewal_result(response, previous, now):
    status = response.status_code
    if status in (400, 401, 403):
        raise InvalidRenewal()
    if status == 429 or status >= 500:
        raise ValueError('temporary')
    data = response.json()
    error = (data.get('ResponseMetadata') or {}).get('Error') or data.get('error') or {}
    code = error.get('Code') or error.get('code') if isinstance(error, dict) else error
    code = re.sub('[^a-z]', '', str(code or data.get('code') or '').lower())
    if code in ('invalidgrant', 'invalidrefreshtoken', 'refreshtokeninvalid', 'refreshtokenexpired',
                'expiredrefreshtoken', 'refreshtokenrevoked'):
        raise InvalidRenewal()
    if not response.ok or error:
        raise ValueError('temporary')
    return trae_auth(data.get('Result') or data.get('result') or {}, previous, now)


def request_renewal(doc):
    from wbspy import trae_client as api
    response = api.requests.post(api.OAUTH + '/cloudide/api/v3/trae/oauth/ExchangeToken',
        timeout=api.TIMEOUT, allow_redirects=False,
        json=dict(ClientID=api.CLIENT_ID, RefreshToken=doc.refresh_token, ClientSecret='-', UserID=''),
        headers={'Content-Type': 'application/json', 'User-Agent': f'Trae/{api.IDE_VERSION}'})
    return renewal_result(response, doc.refresh_token, int(time.time()*1000))


def renewal_due(book, doc, now, urgent=False):
    raw = doc.raw
    last = _positive(raw.get('traeRenewedAt'))
    if not book.options['auto_renew'] or raw.get('traeReauth') or (last and now < last + 21600000):
        return False
    if now < _positive(raw.get('traeRetryAt')):
        return False
    expiry = _positive(doc.token_expires_at)
    return urgent or not expiry or expiry <= now + book.options['ahead_days'] * 86400000


def renewal_write(doc, auth, permanent, now):
    from wbspy.document import parse_auth
    raw = dict(doc.raw)
    if permanent:
        raw['traeReauth'] = True
    elif auth:
        raw.update(auth={**raw['auth'], **auth}, traeRenewedAt=now)
        for field in ('traeRetryAt', 'traeFailures', 'traeReauth'):
            raw.pop(field, None)
    else:
        n = min(4, _positive(raw.get('traeFailures')) + 1)
        raw.update(traeFailures=n, traeRetryAt=now + (30, 120, 360, 1440)[n-1] * 60000)
    return parse_auth(raw)


class TraePolicy:
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.trae_writes = threading.Lock()
        self._renew_after = 0

    def poll_login(self, login, load):
        # Serialize the manager's save + pool publication with the renewal commit,
        # not with its network call. A concurrent login always wins.
        with self.trae_writes:
            result = login.poll()
            if result['status'] == 'success':
                self.refresh_documents(load())
                self.invalidate_model_cache()
            return result

    def _do_refresh(self, doc):
        from wbspy.pool import _can_refresh, _key
        from wbspy import store
        if doc.channel_id != 'trae':
            return super()._do_refresh(doc)
        k = _key(doc)
        with self._trae_renew:
            if self.documents.get(k) is not doc or not _can_refresh(doc) or not renewal_due(
                    self.credit_book, doc, int(time.time()*1000), urgent=True):
                raise ValueError('not due')
            delay = self._renew_after - time.monotonic()
            if delay > 0:
                time.sleep(delay)
            if self.documents.get(k) is not doc:
                raise ValueError('replaced')
            auth, permanent = None, False
            try:
                auth = request_renewal(doc)
                if auth['accessToken'] == doc.token and auth['expiresAt'] == doc.token_expires_at and auth['refreshToken'] == doc.refresh_token:
                    auth = None
            except InvalidRenewal:
                permanent = True
            except Exception:
                pass
            self._renew_after = time.monotonic() + 0.6
            now = int(time.time()*1000)
            fresh = renewal_write(doc, auth, permanent, now)
            with self.trae_writes, self._lock:
                current = self.documents.get(k)
                if current is None or current.raw != doc.raw:
                    raise ValueError('replaced')
                store.save_account(fresh)
                if auth:
                    self.refresh_documents([fresh])
                    self.invalidate_model_cache()
                    self._last_refresh[k] = time.time()
                    return fresh
                # Do not clear an existing auth cooldown on failure.
                self.documents[k] = fresh
                if permanent:
                    self.dead_until[k] = float('inf')
                raise ValueError('renewal unavailable')

    def _is_usable(self, doc, model, now=None, lane=None):
        if doc.channel_id == 'trae' and doc.raw.get('traeReauth'):
            return False
        return super()._is_usable(doc, model, now, lane=lane)

    def chat_failover(self, payload, *args, **kwargs):
        request = TraeRequest(payload, kwargs.get('disconnected', lambda: False))
        marker = _trae_request.set(request)
        try:
            return super().chat_failover(payload, *args, **kwargs)
        finally:
            _trae_request.reset(marker)

    def _reserve(self, routes, model, tried, session, last):
        from wbspy.upstream import UpstreamError
        req = _trae_request.get()
        if req:
            req.check()
            if req.trae and req.used >= 3:
                raise last or UpstreamError(429, 'daiyu_pool_busy', '账号繁忙。', retry_after=2)
            if req.used >= 3:
                routes = {k: v for k, v in routes.items() if k in self.documents and self.documents[k].channel_id != 'trae'}
        return super()._reserve(routes, model, tried, session, last)

    def _chat_safe(self, doc, body):
        from wbspy.upstream import UpstreamError
        req = _trae_request.get()
        if not req:
            return super()._chat_safe(doc, body)
        req.check()
        if doc.channel_id != 'trae':
            req.used += 1
            return super()._chat_safe(doc, body)
        req.trae = True
        prior = req.used
        try:
            return super()._chat_safe(doc, dict(body, _daiyu_used=prior, _daiyu_session=req.session))
        except UpstreamError as exc:
            req.check()
            if exc.code == 'upstream_transport_error' and req.used == prior:
                # Unconfirmed handoff. Never issue another call with an unknown balance.
                raise UpstreamError(503, 'bridge_unavailable', '本机通道不可用。') from None
            raise

    def apply_error(self, doc, error, model):
        req = _trae_request.get()
        if req and req.committed:
            from wbspy.upstream import UpstreamError
            raise UpstreamError(502, 'upstream_interrupted', '响应中断。')
        return super().apply_error(doc, error, model)

    def _revive(self, doc):
        req = _trae_request.get()
        if req and req.trae and req.used >= 3:
            return False
        return super()._revive(doc)


def _mapping(v):
    return v if isinstance(v, dict) else {}


def trae_metadata(item):
    from wbspy.trae_client import _declared_efforts
    contact = item.get('display_contact_config')
    if isinstance(contact, str):
        try:
            contact = json.loads(contact)
        except ValueError:
            contact = None
    contact = _mapping(contact)
    out = {}
    for field, key in (('multimodal', 'multimodal'), ('thinking', 'reasoning'),
                       ('member_only', 'member_only'), ('supports_images', 'supports_images')):
        value = item.get(field, _mapping(contact.get(key)).get('enable'))
        if type(value) is bool:
            out[field] = value
    identities = _mapping(_mapping(contact.get('access')).get('data')).get('identity_list')
    if isinstance(identities, list) and identities and all(type(v) is int and v >= 0 for v in identities):
        out.setdefault('member_only', 0 not in identities)
    window = _mapping(item.get('context_window_tokens'))
    context = _positive(window.get('max')) or _positive(window.get('dev')) or _positive(item.get('context_length'))
    if context:
        out['context_length'] = context
    rate = item.get('credit_multiplier', _mapping(_mapping(contact.get('consumption_rate')).get('data')).get('rate'))
    if type(rate) in (int, float) and 0 <= rate < 1e12 and math.isfinite(rate):
        out['credit_multiplier'] = rate
    efforts = [x for x in _declared_efforts(item) if re.fullmatch('[a-zA-Z0-9_-]{1,32}', x)]
    if efforts:
        out['supported_efforts'] = list(dict.fromkeys(efforts))
    return out


def trae_models(token, uid):
    from wbspy import trae_client as api
    details = {}
    for function in (api.MAIN_FUNCTION, api.AGENT_FUNCTION):
        for item in api._detail(token, uid, function):
            mid = _text_value(item.get('config_name'))
            if mid:
                details.setdefault(mid, (item, function))
    response = api.requests.get(api.HOST + '/api/remote/v1/models',
        params={'functions': f'{api.AGENT_FUNCTION},{api.MAIN_FUNCTION}'},
        headers=api._headers(token, uid, False), timeout=api.TIMEOUT)
    catalog = {}
    if response.ok:
        for group in _mapping(response.json().get('data')).get('list') or []:
            if _mapping(group).get('function') != api.AGENT_FUNCTION:
                continue
            for entry in group.get('models') or []:
                mid = _text_value(_mapping(entry).get('name'))
                if mid:
                    catalog[mid] = entry
    rows = []
    for mid in catalog or details:
        entry = catalog.get(mid, {})
        item, function = details.get(mid, ({}, api.AGENT_FUNCTION))
        display = _mapping(item.get('display_config'))
        name = _text_value(entry.get('display_name')) or _text_value(display.get('display_name')) or mid
        meta = {**trae_metadata(item), **trae_metadata(entry), 'function': function}
        if 'multimodal' in meta:
            meta.setdefault('supports_images', meta['multimodal'])
        # The locked /v1/models handler expands only this explicit extension map.
        rows.append(dict(id=mid, name=name[:80], wbspy=meta, **meta))
    return rows


def install_trae_policy():
    from wbspy import benefits, trae_client, trae_native
    from wbspy.login_flows import trae
    from wbspy.credit_book import CreditBook
    trae.poll = trae_login
    benefits.TraeCheckin.run = trae_checkin
    trae_client.models = trae_models
    trae_native.NativeResponse = native_response(trae_native.NativeResponse)
    CreditBook.due = renewal_due
