"""Only chat channels; use an explicit interactive flow, never desktop imports."""
import re
from urllib.parse import urlsplit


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
        response = self.transport.post(url, **kwargs)
        if url == self.endpoint and response.status_code == 400:
            try:
                self.reason = exchange_reason(response)
                # Some callbacks carry a structured authCodeInfo. Detect an
                # unparsed envelope sent in place of a code without recording it.
                if self.reason in ('unknown', 'params'):
                    field = kwargs.get('json', {}).get('AuthCode')
                    if isinstance(field, str) and field.lstrip().startswith(('{', '[')):
                        self.reason = 'envelope'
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
