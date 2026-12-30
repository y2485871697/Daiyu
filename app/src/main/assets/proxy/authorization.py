"""Only chat channels; use an explicit interactive flow, never desktop imports."""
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
        self.ticket = None

    def start(self, provider):
        if self.ticket or provider['method'] not in ('browser', 'qr'):
            raise ValueError('unavailable')
        # ZCode declares qr but starts a device flow with an HTTPS verification URL.
        auth = self.sessions.start(provider['id'], provider['method'])
        self.ticket = auth['ticket']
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
