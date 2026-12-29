"""Exercise the pinned adapter in a cloud-only, offline fixture. No account login."""
import sys
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, sys.argv[1])
from wbspy.channels import CHANNELS
from wbspy.login_flows.manager import LoginSessionManager, _FLOWS

exec(Path('app/src/main/assets/proxy/authorization.py').read_text())


def fixture(channel, ticket):
    ticket.state = 'test-state'
    ticket.code = 'test-private'
    ticket.kind = 'browser'
    ticket.auth_url = 'https://example.invalid/'
    if channel.login_kind.endswith('-device') or channel.id == 'zcode':
        ticket.kind = 'device'


catalog = chat_catalog(CHANNELS)
for cid, provider in catalog.items():
    flow = _FLOWS[provider['method'], CHANNELS[cid].login_kind]
    login = InteractiveLogin(LoginSessionManager())
    with patch.object(flow, 'start', fixture):
        try:
            response = login.start(provider)
            assert 'test-private' not in str(response)
            assert response['url'] == 'https://example.invalid/'
        finally:
            login.close()
        assert not login.sessions._tickets
print('Offline chat dispatch and cleanup:', len(catalog))
