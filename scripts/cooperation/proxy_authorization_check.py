"""Exercise the pinned adapter in a cloud-only, offline fixture. No account login."""
import sys
import threading
import time
import urllib.request
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, sys.argv[1])
from wbspy.channels import CHANNELS
from wbspy.login_flows.manager import LoginSessionManager, _FLOWS

LOOP = '127.0.0.1'
exec(Path('app/src/main/assets/proxy/authorization.py').read_text())


def fixture(channel, ticket):
    ticket.state = 'test-state'
    ticket.code = 'test-private'
    ticket.kind = 'browser'
    ticket.auth_url = 'https://example.invalid/'
    if channel.id in ('raccoon', 'doubao', 'loomy'):
        ticket.kind = 'qr'
        ticket.qr_content = 'test-matrix'
    elif channel.login_kind.endswith('-device') or channel.id == 'zcode':
        ticket.kind = 'device'


for channel in CHANNELS.values():
    flow = _FLOWS[provider_info(channel)['method'], channel.login_kind]
    login = InteractiveLogin(LoginSessionManager())
    with patch.object(flow, 'start', fixture):
        try:
            response = login.start(channel)
            assert 'test-private' not in str(response)
            assert response.get('url') or response.get('matrix')
            if login.server:
                target = 'http://' + login.server.expected_host + login.server.expected_path
                with urllib.request.urlopen(target + '?state=test-state&code=test-callback', timeout=4) as r:
                    assert r.status == 200 and login.server.done
                if channel.id != 'gemini':
                    assert login.ticket.callback['code'] == 'test-callback'
        finally:
            login.close()
        assert login.server is None and not login.sessions._tickets
print('Offline dispatch, callback and cleanup:', len(CHANNELS))
