"""Only chat channels; use an explicit interactive flow, never desktop imports."""
import json
import re
from urllib.parse import parse_qsl, unquote, urlsplit


def chat_catalog(registry):
    providers = {}
    for cid, channel in registry.items():
        if 'chat' not in channel.capabilities:
            continue
        methods = channel.method.split('+')
        method = next((m for m in ('browser', 'qr') if m in methods), '')
        label = '设备授权' if channel.login_kind.endswith('-device') else '网页授权'
        providers[cid] = dict(id=cid, name=channel.name, method=method,
                              label=label if method else '暂不支持', unit=channel.unit)
    return providers


# The pinned adapter falls back to the entire authCodeInfo string when
# it cannot find a lower camel-case field. Normalize before ticket delivery.
_CODE_KEYS = {'code', 'authcode', 'authorizationcode'}


def _key_name(name):
    return name.replace('_', '').lower()


def _unique_fields(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError('duplicate')
    return obj


def _code_values(value, depth=0):
    if depth > 5:
        raise ValueError('depth')
    if isinstance(value, str):
        value = value.strip()
        # parse_qsl already decoded the outer URL. Only decode an additional
        # structured layer; an opaque code can itself contain +, % or =.
        if value[:3].lower() in ('%7b', '%5b', '%22'):
            value = unquote(value, errors='strict').strip()
        if value.startswith(('{', '[', '"')):
            yield from _code_values(json.loads(value, object_pairs_hook=_unique_fields), depth + 1)
        elif value and all(32 < ord(c) < 127 for c in value):
            yield value
        else:
            raise ValueError('code')
    elif isinstance(value, dict):
        for key, field in value.items():
            name = _key_name(key)
            if name in _CODE_KEYS or name == 'authcodeinfo':
                yield from _code_values(field, depth + 1)
            elif name in ('data', 'result') and isinstance(field, (dict, list)):
                yield from _code_values(field, depth + 1)
    elif isinstance(value, list) and len(value) == 1 and isinstance(value[0], dict):
        yield from _code_values(value[0], depth + 1)
    else:
        raise ValueError('code')


def trae_callback(query):
    from wbspy.login_flows.trae import _parse_callback
    params = _unique_fields(parse_qsl(query, keep_blank_values=False, max_num_fields=40, errors='strict'))
    fields = [k for k in params if _key_name(k) in _CODE_KEYS | {'authcodeinfo'}]
    if not fields and not any(params.get(k) for k in ('refreshToken', 'refresh_token', 'userJwt', 'userInfo')):
        raise ValueError('callback')
    # Never alter state or loginTraceID: the session manager still validates both.
    raw = [params.pop(key) for key in fields]
    if raw and not _parse_callback(params)['refresh']:
        try:
            codes = {code for field in raw for code in _code_values(field)}
            if len(codes) != 1:
                raise ValueError('ambiguous')
            params['code'] = codes.pop()
        except (ValueError, RecursionError):
            raise InvalidTraeCode() from None
    return params


class InvalidTraeCode(ValueError):
    pass


class InteractiveLogin:
    def __init__(self, sessions):
        self.sessions = sessions
        self.provider = None
        self.ticket = None

    def start(self, provider):
        if self.ticket or provider['method'] not in ('browser', 'qr'):
            raise ValueError('unavailable')
        # ZCode declares qr but starts a device flow with an HTTPS verification URL.
        auth = self.sessions.start(provider['id'], provider['method'])
        self.ticket = auth['ticket']
        self.provider = provider['id']
        try:
            url = urlsplit(auth['auth_url'])
            if (auth['kind'] not in ('browser', 'device') or url.scheme != 'https'
                    or not url.hostname or url.username is not None):
                raise ValueError('authorization')
            # Never return the raw ticket or the flow's private `code` field.
            return dict(url=auth['auth_url'], hint=auth['message'][:160] if provider['id'] in ('cline', 'trae') else '')
        except Exception:
            self.close()
            raise

    def poll(self):
        if self.provider != 'trae':
            return self.sessions.poll(self.ticket)
        # Only this guest's serial control loop polls the pasted TRAE callback.
        # Observe the single exchange, not global requests or the renewal client.
        from wbspy.login_flows import trae
        probe = TraeExchangeProbe(trae.requests, trae.ACCOUNT_ORIGIN + trae.PKCE_EXCHANGE_PATH)
        trae.requests = probe
        try:
            result = self.sessions.poll(self.ticket)
        finally:
            trae.requests = probe.transport
        if (probe.reason and result.get('status') == 'failed' and
                trae_failure(result.get('error')) == ('pkce', 400)):
            result['diagnosis'] = probe.reason
        return result

    def close(self):
        if self.ticket:
            self.sessions.drop(self.ticket)
            self.ticket = None
            self.provider = None


def trae_failure(error):
    # Only fixed categories and a validated HTTP status may leave the guest.
    # Never forward exceptions, callbacks, query fields or upstream response text.
    text = error if isinstance(error, str) else ''
    match = re.fullmatch(r'TRAE (PKCE )?ExchangeToken 失败（HTTP ([45][0-9]{2})）', text)
    if match:
        return ('pkce' if match[1] else 'exchange'), int(match[2])
    if text == 'TRAE callback code format':
        return 'code_format', 0
    if text.startswith('TRAE 回调未携带'):
        return 'missing', 0
    if text == 'TRAE 换票响应缺少 Token。':
        return 'empty', 0
    if 'CERTIFICATE_VERIFY_FAILED' in text or 'SSLError' in text:
        return 'tls', 0
    if 'NameResolutionError' in text or 'Failed to resolve' in text:
        return 'dns', 0
    if 'timed out' in text.lower():
        return 'timeout', 0
    if 'ConnectionPool(' in text or 'Failed to establish a new connection' in text:
        return 'connection', 0
    if text.startswith('Expecting value: line '):
        return 'format', 0
    return 'processing', 0


class TraeExchangeProbe:
    def __init__(self, transport, endpoint):
        self.transport = transport
        self.endpoint = endpoint
        self.reason = None

    def __getattr__(self, name):
        return getattr(self.transport, name)

    def post(self, url, **kwargs):
        if url == self.endpoint:
            code = kwargs.get('json', {}).get('AuthCode')
            if not isinstance(code, str) or not code or code.lstrip().startswith(('{', '[', '"')):
                raise ValueError('TRAE callback code format')
        response = self.transport.post(url, **kwargs)
        if url == self.endpoint and response.status_code == 400:
            try:
                self.reason = exchange_reason(response)
            except Exception:
                self.reason = 'unknown'
        return response


def exchange_reason(response):
    # Never log, interpolate or retain strings supplied by the upstream.
    if len(response.content) > 32768:
        return 'unknown'
    try:
        body = response.json()
    except ValueError:
        return 'format'
    if not isinstance(body, dict):
        return 'unknown'
    metadata = body.get('ResponseMetadata')
    errors = [metadata.get('Error') if isinstance(metadata, dict) else None,
              body.get('Error'), body.get('error'), body]
    for error in errors:
        value = (error.get('Code') or error.get('code')) if isinstance(error, dict) else error
        if not isinstance(value, str) or len(value) > 64:
            continue
        category = {
            'invalidgrant': 'grant', 'invalidcode': 'code', 'invalidauthcode': 'code',
            'authorizationcodeexpired': 'expired', 'authcodeexpired': 'expired',
            'invalidclient': 'client', 'unauthorizedclient': 'client',
            'invalidrequest': 'params', 'invalidparameter': 'params', 'missingparameter': 'params',
            'invalidcodeverifier': 'verifier', 'codeverifiermismatch': 'verifier',
            'invalidredirecturi': 'redirect', 'redirecturimismatch': 'redirect',
        }.get(value.lower().replace('_', ''))
        if category:
            return category
    return 'unknown'
