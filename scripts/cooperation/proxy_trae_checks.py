"""No network or credentials: exercise guest policy with the exact locked transport and pool."""
import json
import runpy
import socket
import sys
from types import SimpleNamespace as Obj
from unittest.mock import patch, Mock

import pytest
from test_daiyu_pool import Pool, Response
from wbspy import trae_client, trae_native, store
from wbspy.benefits import TraeCheckin
from wbspy.document import parse_auth
from wbspy.daiyu_pool import DaiyuPool
from wbspy.login_flows import trae
from wbspy.pool import _key
from wbspy.upstream import UpstreamError

with patch.object(sys, 'argv', ['guest', '18178', '18179']):
    g = runpy.run_path('linux_gateway.py')
NOW = 1800000000000
BOOK = Obj(options=dict(auto_renew=True, ahead_days=7))


def account():
    return parse_auth(dict(channel='trae', account={'uid': 'fixture'},
                           auth=dict(accessToken='offline-a', refreshToken='offline-r', domain='api.trae.com.cn')))


@pytest.mark.parametrize('info', [{}, {'UserID': '  '}, {'uid': 'trae-user'}, {'UserID': 0}])
def test_identity_required(info):
    with patch.object(trae, '_parse_callback', return_value=dict(refresh='offline-r', uid='untrusted')), \
            patch.object(trae, '_exchange_refresh', return_value={'Result': {'Token': 'offline-a'}}), \
            patch.object(trae, '_user_info', return_value=info):
        with pytest.raises(ValueError, match='identity unavailable'):
            g['trae_login'](Obj(callback=True))


def test_identity_expiry_and_rotation():
    data = {'Token': 'offline-a', 'RefreshToken': '  ', 'TokenExpireDuration': '900'}
    with patch.object(trae, '_parse_callback', return_value=dict(refresh='offline-r', uid='untrusted')), \
            patch.object(trae, '_exchange_refresh', return_value={'Result': data}), \
            patch.object(trae, '_user_info', return_value={'UserID': 42}), patch('time.time', return_value=NOW/1000):
        doc = g['trae_login'](Obj(callback=True))
        assert doc.uid == '42' and doc.refresh_token == 'offline-r' and doc.token_expires_at == NOW+900000
    for absolute in (NOW, str(NOW//1000)):
        assert g['trae_auth'](dict(data, TokenExpireAt=absolute), '', NOW)['expiresAt'] == NOW


@pytest.mark.parametrize('before,claim,after,success,calls', [
    (True, {}, True, False, 1), (None, {}, True, False, 1), (False, {}, True, False, 2),
    (False, {'code': False}, True, False, 2), (False, {'code': 9004}, True, False, 2),
    (False, {'code': 0}, False, False, 3), (False, {'code': 0}, True, True, 3)])
def test_checkin_transition(before, claim, after, success, calls):
    client = TraeCheckin(account())
    client._post = Mock(side_effect=[dict(checked_in=before), claim, dict(data=dict(checked_in=after))])
    assert g['trae_checkin'](client)['checkin'].startswith('签到成功') == success
    assert client._post.call_count == calls


@pytest.mark.parametrize('status,code,permanent', [(400, '', True), (401, '', True), (403, '', True),
    (200, 'InvalidRefreshToken', True), (200, '', False), (429, 'invalid_grant', False), (502, '', False)])
def test_renewal_errors(status, code, permanent):
    result = Obj(status_code=status, ok=status == 200, json=lambda: {'error': code})
    with pytest.raises(g['InvalidRenewal'] if permanent else ValueError):
        g['renewal_result'](result, 'offline-r', NOW)


def test_renewal_gates_survive_reload():
    doc = account()
    for minutes in (30, 120, 360, 1440, 1440):
        doc = g['renewal_write'](doc, None, False, NOW)
        due = NOW + minutes*60000
        doc = parse_auth(doc.to_json())
        assert not g['renewal_due'](BOOK, doc, due-1, True)
        assert g['renewal_due'](BOOK, doc, due)
    doc = g['renewal_write'](doc, {'accessToken': 'offline-b'}, False, NOW)
    assert not g['renewal_due'](BOOK, doc, NOW+21599999, True)
    assert g['renewal_due'](BOOK, doc, NOW+21600000)
    doc = g['renewal_write'](doc, None, True, NOW)
    assert not g['renewal_due'](BOOK, doc, NOW+10**10, True)


def test_login_during_renewal_wins():
    class Local(g['TraePolicy'], DaiyuPool):
        pass
    old, new = account(), account()
    new.raw['auth']['accessToken'] = 'offline-new'
    new = parse_auth(new.raw)
    pool = Local([old])
    pool.credit_book = BOOK
    def overlap(_):
        pool.poll_login(Obj(poll=lambda: {'status': 'success'}), lambda: [new])
        return dict(accessToken='offline-stale', refreshToken='offline-r', expiresAt=NOW)
    with patch.dict(g['TraePolicy']._do_refresh.__globals__, request_renewal=overlap), patch.object(store, 'save_account') as save:
        with pytest.raises(ValueError, match='replaced'):
            pool._do_refresh(old)
        save.assert_not_called()
        assert pool.documents[_key(old)] is new


def test_renewal_failure_is_persisted_and_throttled():
    class Local(g['TraePolicy'], DaiyuPool):
        pass
    doc = account()
    pool = Local([doc])
    pool.credit_book = BOOK
    send = Mock(side_effect=TimeoutError())
    with patch.dict(g['TraePolicy']._do_refresh.__globals__, request_renewal=send), patch.object(store, 'save_account') as save:
        with pytest.raises(ValueError):
            pool._do_refresh(doc)
        with pytest.raises(ValueError):
            pool._do_refresh(pool.documents[_key(doc)])
        assert send.call_count == save.call_count == 1
        assert save.call_args.args[0].raw['traeFailures'] == 1


def test_metadata_without_name_inference():
    item = dict(config_name='m', context_window_tokens=dict(dev=16, max=64), display_contact_config=json.dumps({
        'access': {'data': {'identity_list': [1]}}, 'multimodal': {'enable': True},
        'reasoning': {'enable': False}, 'consumption_rate': {'data': {'rate': 0}}}))
    data = {'data': {'list': [{'function': trae_client.AGENT_FUNCTION,
                               'models': [{'name': 'm', 'display_name': 'Marketing 0.12x', 'credit_multiplier': 0.12, 'supported_efforts': ['high']}, {'name': 'vision-thinking'}]}]}}
    with patch.object(trae_client, '_detail', side_effect=[[item], [], [], []]), \
            patch.object(trae_client.requests, 'get', side_effect=[Obj(ok=True, json=lambda: data), Obj(ok=False)]):
        m, unknown = g['trae_models']('offline', 'fixture')
        assert m['id'] == m['name'] == 'm' and 'credit_multiplier' not in m
        assert m['wbspy'] == dict(multimodal=True, supports_images=True, member_only=True, thinking=False,
            context_length=64, supported_efforts=['high'], function=trae_client.MAIN_FUNCTION)
        assert set(unknown['wbspy']) == {'function'} and g['trae_models']('offline', 'fixture') == []
    assert g['trae_metadata']({'credit_multiplier': float('nan'), 'thinking': 'false', 'max_input_tokens': 123}) == {}


class LocalPool(g['ModelPolicy'], g['TraePolicy'], Pool):
    def __init__(self):
        super().__init__('trae', 'trae', 'trae', 'trae')
        for doc in self.documents.values():
            doc.raw = {}
        self.load_models({}, self.documents.values())


def adapter(receipt):
    def send(body):
        a, b = socket.socketpair()
        with b:
            b.sendall(receipt)
        reader = a.makefile('rb')
        try:
            return g['native_response'](trae_native.NativeResponse)(a, reader)
        except BaseException:
            reader.close()
            a.close()
            raise
    return send


@pytest.mark.parametrize('receipt', [b'used:1:error\nerror:rejected\n', b'used:1:busy\n', b'used:1:cancelled\n',
    b'used:4:error\n', b'used:3:error\nerror:upstream\n', b''])
def test_no_reselection_on_terminal_or_unconfirmed(receipt):
    pool = LocalPool()
    for c in pool.clients.values():
        c.chat = adapter(receipt)
    with pytest.raises(UpstreamError):
        pool.send()
    assert len(pool.calls) == 1 and not pool.inflight and not pool.cooldowns.snapshot()


def test_trae_balance_across_accounts():
    pool = LocalPool()
    def rate(body):
        used = body['_daiyu_used']
        return adapter(f'used:{used+1}:error\nerror:rate\n'.encode())(body)
    for c in pool.clients.values():
        c.chat = rate
    with pytest.raises(UpstreamError):
        pool.send()
    assert len(pool.calls) == 3 and not pool.inflight


def test_no_replay_after_role_only_and_disconnect():
    pool = LocalPool()
    for c in pool.clients.values():
        c.chat = adapter(b'used:1:ok\ndata: {"choices":[{"delta":{"role":"assistant"}}]}\nerror:upstream\n')
    with pytest.raises(UpstreamError):
        pool.send()
    assert len(pool.calls) == 1 and not pool.inflight and not pool.cooldowns.snapshot()
    with pytest.raises(UpstreamError):
        pool.send(disconnected=lambda: True)
    assert len(pool.calls) == 1


@pytest.mark.parametrize('prefix,problem,expected', [
    ([], 401, '查询状态 · 未通过认证（HTTP 401）'),
    ([], 403, '查询状态 · 访问被拒（HTTP 403）'),
    ([], 503, '查询状态 · 服务异常（HTTP 503）'),
    ([], {'code': 200}, '查询状态 · 业务未通过 · 业务码 200（HTTP 200）'),
    ([], {'code': '1001', 'enable': False}, '查询状态 · 未通过认证 · 业务码 1001（HTTP 200）'),
    ([{'checked_in': False}], {'code': 9074}, '领取积分 · 请求过频 · 业务码 9074（HTTP 200）'),
    ([{'checked_in': False}], {'code': '9004'}, '领取积分 · 业务未通过 · 业务码 9004（HTTP 200）'),
    ([{'checked_in': False}], {'code': '123456'}, '领取积分 · 业务未通过（HTTP 200）'),
    ([{'checked_in': False}], {'code': 123456789}, '领取积分 · 业务未通过（HTTP 200）'),
    ([{'checked_in': False}], {'code': '9074\nprivate'}, '领取积分 · 业务未通过（HTTP 200）'),
    ([{'checked_in': False}, {'code': 0}], {'code': -2}, '复查到账 · 业务未通过 · 业务码 -2（HTTP 200）'),
    ([], {'checked_in': 0}, '查询状态 · 签到状态异常（HTTP 200）'),
    ([], 'invalid', '查询状态 · 响应解析失败（HTTP 200）'),
    ([{'checked_in': False}], 307, '领取积分 · 请求失败（HTTP 307）'),
    ([{'checked_in': False}], 429, '领取积分 · 请求过频（HTTP 429）'),
    ([{'checked_in': False}], {'code': 'not-public'}, '领取积分 · 业务未通过（HTTP 200）'),
    ([{'checked_in': False}], {'code': False}, '领取积分 · 业务码格式异常（HTTP 200）'),
    ([{'checked_in': False}], {}, '领取积分 · 缺少业务码（HTTP 200）'),
    ([{'checked_in': False}], 'timeout', '领取积分 · 网络超时'),
    ([{'checked_in': False}, {'code': '0'}], 'connection', '复查到账 · 连接失败'),
    ([{'checked_in': False}, {'code': 0}], {'checked_in': False}, '复查到账 · 仍显示未签到（HTTP 200）'),
    ([{'checked_in': False}, {'code': 0}], {}, '复查到账 · 签到状态异常（HTTP 200）'),
    ([{'checked_in': False}, {'code': 0}], 'unknown', '复查到账 · 执行异常'),
])
def test_checkin_stage_and_safe_http(prefix, problem, expected, monkeypatch):
    from wbspy import benefits, automation
    from requests.exceptions import Timeout, ConnectionError
    canary = 'private-fixture-do-not-retain'
    def reply(item):
        if item == 'timeout':
            return Timeout(canary)
        if item == 'connection':
            return ConnectionError(canary)
        if item == 'unknown':
            return RuntimeError(canary)
        body = Mock(side_effect=ValueError(canary))
        if isinstance(item, dict):
            body = Mock(return_value=dict(item, message=canary))
        return Obj(status_code=item if type(item) is int else 200, json=body)
    post = Mock(side_effect=[reply(item) for item in [*prefix, problem]])
    monkeypatch.setattr(TraeCheckin, '_post', g['checkin_post'])
    monkeypatch.setattr(benefits.requests, 'post', post)
    monkeypatch.setattr(benefits, '_json_or', g['check_parser'](benefits._json_or))
    result = g['trae_checkin'](TraeCheckin(account()))
    assert result == {'checkin': '失败：' + expected}
    assert automation._failed({'fixture': result}) == ['fixture']
    assert g['checkin_detail'](result['checkin']) == result['checkin']
    assert g['_check_http'].get() is None
    assert [call.args[0].rsplit('/', 1)[-1] for call in post.call_args_list] == ['status', 'claim', 'status'][:len(prefix)+1]


def test_installed_checkin_matches_pinned_ug_on_all_three_posts(monkeypatch):
    import re
    import uuid
    from wbspy import benefits
    from wbspy.credit_book import CreditBook
    # Roll back all hooks installed by the real guest entry point after this test.
    for obj, name in [(trae, 'poll'), (benefits, '_json_or'), (TraeCheckin, 'run'),
                      (TraeCheckin, '_post'), (trae_client, 'models'),
                      (trae_native, 'NativeResponse'), (CreditBook, 'due')]:
        monkeypatch.setattr(obj, name, getattr(obj, name))
    post = Mock(side_effect=[Obj(status_code=200, json=Mock(return_value=data)) for data in (
        dict(code=0, enable=True, checked_in=False, credits=15), dict(code=0),
        dict(code=0, enable=True, checked_in=True))])
    monkeypatch.setattr(trae_client.requests, 'post', post)
    g['install_trae_policy']()
    doc = account()
    client = TraeCheckin(doc)
    assert client.run() == {'checkin': '签到成功 +15 积分'}
    assert post.call_count == 3
    ids, traces = set(), set()
    for action, call in zip(('status', 'claim', 'status'), post.call_args_list):
        assert call.args == ('https://api.trae.cn/trae/api/v2/ug/checkin_credits/' + action,)
        kwargs = dict(call.kwargs)
        headers = dict(kwargs.pop('headers'))
        assert kwargs == dict(json={}, timeout=(10, 15), allow_redirects=False)
        ids.add(uuid.UUID(headers.pop('X-Request-Id')))
        trace = headers.pop('X-Tt-Trace-Id')
        assert re.fullmatch('00-[0-9a-f]{16}-01', trace)
        traces.add(trace)
        assert headers == {
            'Authorization': 'Cloud-IDE-JWT ' + doc.token,
            'Accept': '*/*', 'Content-Type': 'application/json',
            'User-Agent': 'VSCode 1.107.1 (TRAE SOLO CN)', 'X-Market-Client-Id': 'VSCode 1.107.1',
            'X-Market-User-Id': trae_client.market_user_id(doc.uid),
            'X-Device-Id': trae_client.device_id(doc.uid), 'Vscode-Sessionid': trae_client.session_id(doc.uid),
            'X-Lgw-Req-Sdk-Type': '3', 'Package-Type': 'stable_cn', 'X-Lscbd-Aid': '787976',
            'X-Lscbd-Platform': 'windows', 'App-Version': '0.1.45', 'X-User-Region': 'CN',
            'Sec-Fetch-Dest': 'empty', 'Sec-Fetch-Mode': 'no-cors', 'Sec-Fetch-Site': 'none',
        }
    assert len(ids) == len(traces) == 3
    with pytest.raises(ValueError):
        client._post('other')
    assert post.call_count == 3
    assert g['_check_http'].get() is None


def test_checkin_history_is_closed_and_backward_compatible(tmp_path):
    path = tmp_path / 'mock-history.json'
    good = '失败：领取积分 · 请求过频（HTTP 429）'
    rejected = '失败：领取积分 · 请求过频 · 业务码 9074（HTTP 200）'
    data = [('trae:fixture', rejected), ('trae:fixture', rejected.replace('9074', '1001')),
            ('trae:fixture', rejected.replace('9074', '123456')), ('trae:fixture', rejected + ' private'),
            ('trae:fixture', '失败：领取积分 · 业务未通过（HTTP 200）'), ('trae:fixture', good), ('trae:fixture', '失败：未确认本次领取'),
            ('trae:fixture', good + ' private'), ('trae:fixture', '失败：查询状态 · private'),
            ('trae:fixture', '失败：查询状态 · 连接失败（HTTP 999）'), ('other', good),
            ('trae:fixture', '今日已签'), ('trae:fixture', '签到成功 +5 积分')]
    rows = [dict(uid=uid, label='TRAE · 示例', summary={'checkin': text}) for uid, text in data]
    path.write_text(json.dumps([dict(results=rows, at=NOW, source=source)
                                for source in ('retry', 'scheduled', 'manual')]), encoding='utf-8')
    credits = object.__new__(g['Credits'])
    credits.api, credits.saved = Obj(HISTORY_PATH=path), None
    assert [row['detail'] for row in credits.recent()] == [
        '签到' + rejected, *(['签到失败'] * 3), '签到失败：领取积分 · 业务未通过（HTTP 200）',
        '签到' + good, '签到失败：旧记录未确认领取，未记录阶段', *(['签到失败'] * 4),
        '签到：今日已签', '签到：签到成功 +5 积分'] * 3


def test_daily_credit_book_samples_are_atomic_and_channel_scoped(tmp_path, monkeypatch):
    import datetime
    monkeypatch.setattr(store, 'ROOT', tmp_path)
    docs = [Obj(channel_id=cid, storage_scope=cid, uid=uid) for cid, uid in
            [('buddy', 'a'), ('buddy', 'b'), ('trae', 'a'), ('cline', 'c')]]
    providers = {d.channel_id: dict(unit='dollars' if d.channel_id == 'cline' else 'credits') for d in docs}
    book = g['daily_credit_book']()
    start = datetime.datetime(2026, 12, 31, 12).timestamp()
    with patch('time.time', return_value=start):
        for doc in docs:
            book.record(doc, dict(total=80, counters={'0': 20}))
        assert book.by_day(docs, providers) == {}
    with patch('time.time', return_value=start + 600):
        for doc, n in zip(docs, [22.1, 20.4, 23.25, 65]):
            book.record(doc, dict(total=60, counters={'0': n}))
            book.record(doc, dict(total=90, counters={'0': n}))
        book.configure('minimum', '50')
        book.record(docs[0], dict(total=5))
    expected = {'2026-12-31': {'buddy': 2.5, 'trae': 3.25}}
    assert book.by_day(docs, providers) == expected
    book = g['daily_credit_book']()
    assert book.by_day(docs, providers) == expected
    with patch('time.time', return_value=start + 1200):
        with patch.object(store, '_atomic_write', side_effect=OSError), pytest.raises(OSError):
            book.record(docs[0], dict(total=1, counters={'0': 23.1}))
        assert book.by_day(docs, providers) == expected
        book.record(docs[0], dict(total=1, counters={'0': 23.1}))
    assert book.by_day(docs, providers)['2026-12-31']['buddy'] == 3.5


def test_daily_credit_book_midnight_and_retention(tmp_path, monkeypatch):
    import datetime
    monkeypatch.setattr(store, 'ROOT', tmp_path)
    doc = Obj(channel_id='trae', storage_scope='trae', uid='test')
    providers = {'trae': dict(unit='credits')}
    book = g['daily_credit_book']()
    midnight = datetime.datetime(2027, 1, 1).timestamp()

    def sample(minutes, consumed):
        with patch('time.time', return_value=midnight + minutes * 60):
            book.record(doc, dict(total=80, consumed=consumed))
        return book.by_day([doc], providers)

    assert sample(-15, 48) == {}
    assert sample(-5, 50) == {'2026-12-31': {'trae': 2}}
    assert sample(5, 51) == {'2026-12-31': {'trae': 2}, '2027-01-01': {'trae': 1}}
    assert '2027-01-02' not in sample(1440, 100)
    assert sample(1450, 100)['2027-01-02'] == {'trae': 0}
    assert sample(9 * 1440, 150) == {}


def test_buddy_daily_meter_reasons_do_not_bill_balance_or_reset(tmp_path, monkeypatch):
    import datetime
    monkeypatch.setattr(store, 'ROOT', tmp_path)
    doc = Obj(channel_id='buddy', storage_scope='buddy', uid='a')
    book = g['daily_credit_book']()
    t = datetime.datetime(2027, 1, 2, 10).timestamp()
    for i, n in enumerate([537, 537, None, 25, 538]):
        with patch('time.time', return_value=t+i*60):
            book.record(doc, dict(total=777 + (100 if i == 1 else 0), counters={} if n is None else {'0': n}))
    book = g['daily_credit_book']()
    key = store.account_key(doc)
    row = book.accounts[key]
    assert row['daily'] == {'2027-01-02': 1}
    assert row['meter_stats'] == {'2027-01-02': dict(baseline=1, flat=1, missing=1, below_peak=1, increased=1)}
    with patch('time.time', return_value=t+600):
        with patch.object(store, '_atomic_write', side_effect=OSError), pytest.raises(OSError):
            book.record(doc, dict(total=5, counters={'0': 539}))
        assert book.accounts[key]['meter_stats']['2027-01-02']['increased'] == 1
    with patch('time.time', return_value=t+8*86400):
        book.record(doc, dict(total=1, counters={'0': 539}))
    assert book.accounts[key]['meter_stats'] == {'2027-01-10': {'increased': 1}}
    assert not book.accounts[key]['daily']
