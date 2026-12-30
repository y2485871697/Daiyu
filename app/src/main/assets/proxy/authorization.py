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
