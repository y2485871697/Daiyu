"""Exercise the pinned adapter in a cloud-only, offline fixture. No account login."""
import sys
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, sys.argv[1])
from wbspy.channels import CHANNELS
from wbspy.login_flows.manager import LoginSessionManager, _FLOWS

exec(Path('app/src/main/assets/proxy/authorization.py').read_text())


assert trae_failure('TRAE PKCE ExchangeToken 失败（HTTP 403）') == ('pkce', 403)
assert trae_failure('TRAE ExchangeToken 失败（HTTP 429）') == ('exchange', 429)
assert trae_failure('TRAE 换票响应缺少 Token。') == ('empty', 0)
assert trae_failure('HTTPSConnectionPool(private): Read timed out.') == ('timeout', 0)
assert trae_failure('TRAE ExchangeToken 失败（HTTP 401）?code=private') == ('processing', 0)
assert trae_failure('arbitrary private input') == ('processing', 0)
print('TRAE safe failure categories and redaction passed')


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
with patch.dict('os.environ', {'WBSPY_PUBLIC_SHARECODE': 'fixture-only'}):
    auth = login.start(catalog['trae'])
assert '127.0.0.1:18080' in auth['hint']
assert 'code_challenge' not in auth['url']
assert 'code_verifier_session' not in auth['url']
assert 'sharecode' not in auth['url'].lower()
assert 'fixture-only' not in auth['url']
fields = dict(parse_qsl(urlsplit(auth['url']).query))
assert not {'codechallenge', 'codechallengemethod', 'codeverifiersession', 'sharecode'}.intersection(map(_key_name, fields))
callback = urlsplit(fields['auth_callback_url'])
assert callback.netloc == '127.0.0.1:18080' and callback.path == '/authorize' and not callback.query
assert fields['login_trace_id'] == sessions._tickets[login.ticket].state
try:
    sessions.paste_trae(login.ticket, {'state':'unrelated', 'code':'example'})
    raise AssertionError('unrelated login accepted')
except ValueError:
    pass
sessions.paste_trae(login.ticket, {'refresh_token':'offline-only'})
assert _parse_callback(sessions._tickets[login.ticket].callback)['refresh'] == 'offline-only'
login.close()

# The reference app accepts refreshToken (or userJwt.RefreshToken) only.
# Authorization-code envelopes must be rejected locally and never dispatched.
from wbspy.login_flows import trae
from requests import Response
from urllib.parse import urlencode
for query in (
    urlencode({'code': 'private'}),
    urlencode({'authCodeInfo': '{"AuthCode":"private"}'}),
    urlencode({'userJwt': '{"Token":"private"}'}),
):
    try:
        trae_callback(query)
        raise AssertionError('non-refresh callback accepted')
    except InvalidTraeCode:
        pass
assert trae_callback(urlencode({'refresh_token': 'safe', 'code': '{}'})) == {'refresh_token': 'safe'}
assert trae_callback(urlencode({'userJwt': '{"RefreshToken":"safe"}', 'code': '{}'})) == {
    'userJwt': '{"RefreshToken":"safe"}'
}
assert trae_callback(urlencode({'user_jwt': '{"RefreshToken":"safe"}', 'code': '{}'})) == {
    'user_jwt': '{"RefreshToken":"safe"}',
    'userJwt': '{"RefreshToken":"safe"}'
}

# Fabricated 401: verify the exact original endpoint and RefreshToken body.
response = Response()
response.status_code = 401
response._content = b'{"error":"unauthorized","private":"redacted"}'
transport = trae.requests
login.start(catalog['trae'])
sessions.paste_trae(login.ticket, {'refresh_token': 'private'})
with patch.object(transport, 'post', return_value=response) as post:
    result = login.poll()
    post.assert_called_once()
    sent = post.call_args
    assert sent.args[0] == trae.OAUTH_HOST + trae.EXCHANGE_PATH
    assert sent.kwargs['json'] == {
        'ClientID': trae.CLIENT_ID, 'RefreshToken': 'private',
        'ClientSecret': '-', 'UserID': ''
    }
assert result['status'] == 'failed'
assert trae_failure(result['error']) == ('exchange', 401)
assert result['diagnosis'] == 'unknown'
assert 'private' not in str(result)
assert trae.requests is transport
login.close()
print('TRAE legacy callback: refreshToken only, PKCE removed, exact ExchangeToken request and 401 redaction passed')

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

# Account-scope reporting on an isolated clock and ephemeral profile.
import tempfile
from wbspy import store
from wbspy.credit_book import CreditBook, DAY
from wbspy.document import Document
from wbspy.pool import AccountPool
from wbspy.upstream import WorkBuddyClient
from unittest.mock import MagicMock

with tempfile.TemporaryDirectory() as folder, patch.object(store, 'ROOT', Path(folder)), patch('time.time') as clock:
    now = 1800000000000
    clock.return_value = now / 1000
    a, b = [Document(raw={}, uid=uid, domain='api.trae.com.cn', token='fixture',
                     refresh_token='fixture', token_expires_at=now+3*DAY) for uid in ('a', 'b')]
    w = Document(raw={}, uid='a', domain='www.codebuddy.cn', token='fixture')
    pool = AccountPool([a, b, w])
    pool.credit_book = book = CreditBook()
    def pack(end, used=0):
        return dict(entitlement_base_info=dict(end_time=end, quota={'credits_limit': 250}),
                    usage=dict(credits_amount=used))
    def report(packs, used):
        return trae_client._usage_report(dict(usage_summary=dict(total_amount=2000, consumed_amount=used),
                                               user_entitlement_pack_list=packs), int(clock.return_value*1000))
    end = now + DAY
    first = report([pack(end//1000, 66), pack(end), pack(now-1), pack(end+DAY,250)],316)
    for _ in range(2):
        book.record(a, first)
    book.record(b, report([pack(end+DAY)],0))
    assert book.summary(a,now)['amount'] == 434 and book.summary(a,now)['used'] == 316
    assert pool.pick('test', lane='trae', session='sticky') is a
    assert pool.pick('test', lane='trae', exclude={(a.storage_scope,a.uid)}) is b
    assert pool.pick('test', lane='trae', session='sticky') is a
    assert book.pick([a,b],now+7200001,0,0) is None
    assert book.due(a, now)
    book.configure('ahead_days','1')
    assert not book.due(a, now)
    book.configure('auto_renew','false')
    assert not pool._revive(a)
    book.configure('expiry_first','false')
    assert book.pick([a,b], now,0,0) is None
    c = WorkBuddyClient(w)
    def wb(left):
        row = dict(CapacitySize=1000, CapacityRemain=left, ExpiredTime=end+DAY)
        response = MagicMock(ok=True, status_code=200)
        response.json.return_value = {'code':0, 'data':{'Response':{'Data':{'Accounts':[row]}}}}
        with patch.object(c.http, 'post', return_value=response):
            book.record(w, c.credits())
    wb(174)
    assert book.summary(w,now)['used'] == 826
    assert pool.credit_key(a) != pool.credit_key(w)
    book.configure('expiry_first', 'true')
    assert book.pick([w,a], now, 0, 0) is a
    assert book.pick([w], now, 0, 0) is w
    clock.return_value += 86401
    book = CreditBook()
    assert not book.options['auto_renew'] and book.options['ahead_days'] == 1
    book.record(a, report([], 0))
    assert book.summary(a,end+1000)['used'] == 316
    book.record(a, report([pack(end+DAY*3,5)],5))
    wb(124)
    assert CreditBook().summary(a,end+1000)['used'] == 321
    assert CreditBook().summary(w,end+1000)['used'] == 876
print('Credit book: scoped persistence, rollover, expiry, sticky selection and renewal gates passed')
