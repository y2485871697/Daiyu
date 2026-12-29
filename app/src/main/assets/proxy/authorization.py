"""Interactive guest authorization only; no shared profiles or desktop login."""
import base64
import re
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, urlsplit


def provider_info(channel):
    methods = channel.method.split('+')
    method = next((m for m in ('browser', 'qr') if m in methods), '')
    label = '网页授权' if method == 'browser' else '扫码授权' if method else '暂不支持'
    if channel.login_kind.endswith('-device'):
        label = '设备授权'
    elif channel.login_kind == 'zcode-oauth':
        label = '网页授权'
    return dict(id=channel.id, name=channel.name, method=method, label=label,
                chat='chat' in channel.capabilities, unit=channel.unit)


def qr_payload(ticket):
    # A ticket may provide an image instead of text. Never render upstream HTML.
    image = re.match(r'<img src="data:image/(?:png|jpeg);base64,([a-zA-Z0-9+/=]+)"', ticket.qr_svg)
    if image:
        raw = base64.b64decode(image.group(1), validate=True)
    elif ticket.platform == 'loomy-wechat':
        url = ticket.qr_content
        if not re.fullmatch(r'https://open\.weixin\.qq\.com/connect/qrcode/[\w-]+', url):
            raise ValueError('qr')
        import requests
        with requests.get(url, stream=True, allow_redirects=False, timeout=10) as r:
            if r.status_code != 200:
                raise ValueError('qr')
            raw = r.raw.read(262145)
    elif ticket.qr_content and len(ticket.qr_content) <= 2048:
        import qrcode
        qr = qrcode.QRCode(border=4)
        qr.add_data(ticket.qr_content)
        matrix = qr.get_matrix()
        return dict(matrix=[''.join('1' if cell else '0' for cell in row) for row in matrix])
    else:
        raise ValueError('qr')
    if not 0 < len(raw) <= 262144:
        raise ValueError('image size')
    return dict(image=base64.b64encode(raw).decode('ascii'))


class CallbackHandler(BaseHTTPRequestHandler):
    timeout = 2

    def log_message(self, *args):
        pass

    def do_GET(self):
        server = self.server
        ticket = server.ticket
        target = urlsplit(self.path)
        accepted = False
        if (self.headers.get('Host') == server.expected_host and not target.netloc and
                target.path == server.expected_path and len(target.query) <= 16384 and
                not server.done and time.time() < ticket.expires_at):
            values = parse_qs(target.query, max_num_fields=64)
            params = {k: v[0] for k, v in values.items() if len(v) == 1}
            state = params.get('loginTraceID') or params.get('state')
            if state and state == ticket.state and len(params) == len(values):
                if server.gemini and params.get('code'):
                    from wbspy.login_session import GEMINI_CALLBACK_CODES
                    GEMINI_CALLBACK_CODES[state] = params['code']
                    accepted = True
                elif not server.gemini:
                    server.sessions.deliver_callback(params)
                    accepted = True
                server.done = accepted
        self.send_response(200 if accepted else 400)
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Referrer-Policy', 'no-referrer')
        self.send_header('Content-Type', 'text/plain; charset=utf-8')
        self.end_headers()
        self.wfile.write(('已接收回调，请返回代鱼查看授权结果。' if accepted else '无效或过期的回调。').encode())


class InteractiveLogin:
    def __init__(self, sessions):
        self.sessions = sessions
        self.server = self.ticket = None

    def start(self, channel):
        method = provider_info(channel)['method']
        if not method or self.ticket:
            raise ValueError('unavailable')
        origin = None
        kind = channel.login_kind
        try:
            if kind.endswith('-callback') or kind in ('codearts-vscode', 'gemini-oauth'):
                gemini = kind == 'gemini-oauth'
                server = self.server = HTTPServer((LOOP, 8199 if gemini else 0), CallbackHandler)
                server.gemini = gemini
                server.expected_path = '/oauth-callback' if gemini else '/authorize'
                server.expected_host = 'localhost:8199' if gemini else '%s:%d' % server.server_address
                server.sessions, server.done = self.sessions, False
                origin = 'http://' + server.expected_host
            auth = self.sessions.start(channel.id, method, origin=origin)
            # Pinned wbspy's public view lacks QR content and callback state. Keep
            # these local, and never send its raw `code` or verifier to Android.
            ticket = self.ticket = self.sessions._tickets[auth['ticket']]
            if ticket.kind == 'qr':
                return dict(hint=ticket.message[:160], **qr_payload(ticket))
            url = urlsplit(ticket.auth_url)
            if ticket.kind not in ('browser', 'device') or url.scheme != 'https' or not url.hostname or url.username is not None:
                raise ValueError('authorization')
            if self.server:
                if not ticket.state:
                    raise ValueError('state')
                self.server.ticket = ticket
                threading.Thread(target=self.server.serve_forever, args=(.1,), daemon=True).start()
            hint = ticket.message[:160] if kind in ('minimax-device', 'cline-device') else ''
            return dict(url=ticket.auth_url, hint=hint)
        except Exception:
            self.close()
            raise

    def close(self):
        if self.server:
            if hasattr(self.server, 'ticket'):
                self.server.shutdown()
            self.server.server_close()
            self.server = None
        if self.ticket:
            from wbspy.login_session import GEMINI_CALLBACK_CODES
            GEMINI_CALLBACK_CODES.pop(self.ticket.state, None)
            self.sessions.drop(self.ticket.id)
            self.ticket = None
