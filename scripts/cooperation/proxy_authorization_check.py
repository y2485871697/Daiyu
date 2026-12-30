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

# Real TRAE ticket and parser, no exchange and no account writes.
from wbspy.login_flows.trae import _parse_callback
from wbspy.trae_native import NativeResponse
from wbspy.gateway import _sse_aggregate
from wbspy.upstream import UpstreamError
from wbspy import trae_client
from io import BytesIO
from types import SimpleNamespace
import json

sessions = LoginSessionManager()
login = InteractiveLogin(sessions)
assert '127.0.0.1:18080' in login.start(catalog['trae'])['hint']
try:
    sessions.paste_trae(login.ticket, {'state':'unrelated', 'code':'example'})
    raise AssertionError('unrelated login accepted')
except ValueError:
    pass
sessions.paste_trae(login.ticket, {'refresh_token':'offline-only'})
assert _parse_callback(sessions._tickets[login.ticket].callback)['refresh'] == 'offline-only'
login.close()
trae_client.bind_android(18179, '1'*64)
with patch.object(trae_client, '_android_chat', return_value='native') as native, patch.object(trae_client,'chat') as old:
    assert trae_client.TraeClient(SimpleNamespace(uid='example',token='example')).chat({'model':'m'}) == 'native'
    native.assert_called_once()
    old.assert_not_called()

def stream(deltas):
    def frame(delta):
        return ('data: '+json.dumps({'choices':[{'delta':delta}]})+'\n\n').encode()
    raw = b''.join(map(frame, deltas)) + b'data: [DONE]\n\n'
    return NativeResponse(BytesIO(),BytesIO(raw))
parts = [{'tool_calls':[{'index':0,'id':'t1','function':{'name':'lookup','arguments':'{'}}]},
         {'tool_calls':[{'index':0,'function':{'arguments':'}'}}]}]
combined = _sse_aggregate(stream(parts), 'm')['choices'][0]['message']['tool_calls'][0]
assert combined['id'] == 't1' and combined['function'] == {'name':'lookup','arguments':'{}'}
assert len(list(stream(parts).iter_lines())) == 3
try:
    _sse_aggregate(stream([{'reasoning_content':'invisible'}]), 'm')
    raise AssertionError('accepted reasoning only')
except UpstreamError:
    pass
print('TRAE offline callback binding, native routing, streaming, tool aggregation and empty response: passed')
