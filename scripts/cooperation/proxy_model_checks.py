"""Run with the locked pool's offline fixtures, not an installed provider."""
import asyncio
import json
import threading
from types import SimpleNamespace

import httpx
import runpy
import sys
from unittest.mock import patch

import pytest
from test_daiyu_pool import Pool, Response, RATE, UpstreamError

with patch.object(sys, 'argv', ['gateway', '18178', '18179']):
    guest = runpy.run_path('linux_gateway.py')
    policy = guest['ModelPolicy']


class LocalPool(policy, Pool):
    def change(self, op, *args):
        catalog = {'buddy': ['workbuddy:m'], 'trae': ['trae:m'], 'cline': ['cline:m']}
        self.set_model(op, json.dumps(args), catalog)

    def __init__(self, cfg, path=None, legacy=True):
        super().__init__('trae', 'buddy', 'cline')
        self.load_models(cfg, self.documents.values() if legacy else (), path)
        self.models()


def test_power_preserves_exclusions_after_restart(tmp_path):
    path = tmp_path / 'models.json'
    pool = LocalPool({}, path)
    pool.change('model', 'trae', 'trae:m', False)
    pool.change('model_power', 'm', False)
    pool = LocalPool({}, path)
    assert not pool.models()
    with pytest.raises(UpstreamError) as error:
        pool.send()
    assert error.value.code == 'model_disabled' and not pool.calls
    pool.change('model_power', 'm', True)
    assert [row['id'] for row in pool.models()] == ['m']
    assert pool.selected['cline'] == {'cline:m'} and not pool.selected['trae']
    doc, response = pool.send()
    response.close()
    assert doc.channel_id != 'trae' and ('trae', '0') not in pool.calls
    assert not pool.inflight


def test_excluded_route_is_not_a_retry_target():
    pool = LocalPool({})
    pool.change('model', 'buddy', 'workbuddy:m', False)
    for client in pool.clients.values():
        client.chat = lambda _: Response(RATE)
    with pytest.raises(UpstreamError):
        pool.send()
    assert sorted(pool.calls) == [('cline', '0'), ('trae', '0')]
    assert not pool.inflight


def test_close_between_reservation_and_dispatch():
    pool = LocalPool({})
    def close(doc, body):
        pool.change('model', doc.channel_id, pool._route_id(doc, 'm'), False)
        return body
    with pytest.raises(UpstreamError) as error:
        pool.send(inject=close)
    assert error.value.code == 'model_disabled' and not pool.calls and not pool.inflight


def test_new_routes_are_opt_in_even_after_restart(tmp_path):
    path = tmp_path / 'models.json'
    pool = LocalPool({}, path, legacy=False)
    assert not pool.models()
    with pytest.raises(UpstreamError) as error:
        pool.send()
    assert error.value.code == 'model_disabled' and not pool.calls
    pool.change('model', 'buddy', 'workbuddy:m', True)
    pool = LocalPool({}, path)
    for client in pool.clients.values():
        client.models = lambda: [{'id': 'm'}, {'id': 'new'}]
    pool.invalidate_model_cache()
    assert [row['id'] for row in pool.models()] == ['m']
    doc, response = pool.send()
    response.close()
    assert doc.channel_id == 'buddy'
    pool.change('model', 'buddy', 'workbuddy:m', False)
    assert not LocalPool({}, path).models()


def test_only_existing_accounts_migrate_and_empty_catalog_is_retryable(tmp_path):
    path = tmp_path / 'models.json'
    pool = LocalPool({}, legacy=False)
    old = pool.documents['buddy', '0']
    pool.load_models({'daiyu_closed': {'buddy': ['workbuddy:off']}, 'daiyu_paused_models': ['paused']}, [old], path)
    pool.clients['buddy', '0'].models = lambda: []
    pool.invalidate_model_cache()
    assert not pool.models() and pool.model_state['pending']
    pool.clients['buddy', '0'].models = lambda: [{'id': v} for v in ('m', 'off', 'paused')]
    pool.invalidate_model_cache()
    assert [row['id'] for row in pool.models()] == ['m']
    assert pool.selected == {'buddy': {'workbuddy:m', 'workbuddy:paused'}}
    assert not pool.model_state['pending'] and 'paused' in pool.paused
    pool = LocalPool({}, path)
    assert not pool._is_usable(pool.documents['trae', '0'], 'm')
    assert not pool._is_usable(old, 'off') and pool._is_usable(old, 'm')


def test_authenticated_public_catalog_and_real_asgi_routing():
    from wbspy.gateway import create_app
    pool = LocalPool({}, legacy=False)
    for client in pool.clients.values():
        client.models = lambda: [{'id': 'm', 'name': 'Marketing', 'credit_multiplier': 1.5,
                                  'wbspy': {'context_length': 8192}}, {'id': 'lab:v1'}]
    pool.invalidate_model_cache()
    pool.change('model', 'buddy', 'workbuddy:m', True)
    pool.change('model', 'trae', 'trae:m', True)
    pool.set_model('model', json.dumps(['trae', 'trae:lab:v1', True]), {'trae': ['trae:lab:v1']})
    async def check():
        with patch('wbspy.gateway.LEDGER.record'), patch('wbspy.gateway.load_config', return_value={}):
            app = guest['local_gateway'](create_app(pool, api_key='test'), {'buddy', 'trae'}, 'test', lambda *_: None, pool)
            async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url='http://test') as c:
                assert (await c.get('/v1/models')).status_code == 401
                c.headers['Authorization'] = 'Bearer test'
                rows = (await c.get('/v1/models')).json()['data']
                assert sorted((r['id'], r['name']) for r in rows) == [('lab:v1', 'lab:v1'), ('m', 'm')]
                m = next(r for r in rows if r['id'] == 'm')
                assert 'credit_multiplier' not in m and m['context_length'] == 8192 and 'input' not in m
                for mid in ('m', 'workbuddy:m', 'lab:v1'):
                    r = await c.post('/v1/chat/completions', json={'model': mid, 'messages': [{'role': 'user', 'content': 'hi'}]})
                    assert r.status_code == 200
                assert pool.calls[-1][0] == 'trae'
                pool.change('model_power', 'm', False)
                assert [r['id'] for r in (await c.get('/v1/models')).json()['data']] == ['lab:v1']
    asyncio.run(check())


def test_public_catalog_exposes_only_selected_deepseek_without_rate():
    pool = LocalPool({}, legacy=False)
    mid = 'deepseek-v4.1-flash'
    raw = 'trae:' + mid
    for client in pool.clients.values():
        client.models = lambda: [dict(id=mid, name='DeepSeek-V4.1-Flash 0.12x', credit_multiplier=0.12,
                                      wbspy=dict(credit_multiplier=0.12, consumption_rate={'rate': 0.12},
                                                 display_name='DeepSeek-V4.1-Flash 0.12x', context_length=8192)),
                                 dict(id='deepseek-v4.1-pro')]
    pool.invalidate_model_cache()
    pool.set_model('model', json.dumps(['trae', raw, True]), {'trae': [raw]})
    async def check():
        app = guest['local_gateway'](None, {'buddy', 'trae'}, 'test', lambda *_: None, pool)
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url='http://test') as c:
            r = await c.get('/v1/models', headers={'Authorization': 'Bearer test'})
            assert r.status_code == 200
            row, = r.json()['data']
            assert row['id'] == row['name'] == mid and row['context_length'] == 8192
            assert not any(x in r.text for x in ('trae:', '0.12', 'credit_multiplier', 'consumption_rate', 'display_name'))
    asyncio.run(check())


def test_trae_only_manual_and_scheduled_with_same_uid_as_buddy(tmp_path, monkeypatch):
    from wbspy import automation as api, benefits, store
    from unittest.mock import Mock
    def doc(cid, ready=True):
        return SimpleNamespace(channel_id=cid, nickname='示例', uid='same', raw={}, api_ready=ready,
                               capabilities={'checkin'}, label=lambda: '示例（国内版, same…）')
    trae, buddy, blocked = doc('trae'), doc('buddy'), doc('trae')
    blocked.raw['traeReauth'] = True
    docs = [trae, doc('trae', False), blocked, doc('workbuddy'), doc('cline')]
    docs.extend(doc(cid) for cid in ('qoder', 'qodercn', 'zcode'))
    monkeypatch.setattr(store, 'load_accounts', lambda: docs)
    monkeypatch.setattr(store, 'load_config', lambda: {'automation': {'enabled': True}})
    monkeypatch.setattr(api, 'load_config', store.load_config)
    monkeypatch.setattr(api, 'HISTORY_PATH', tmp_path / 'history.json')
    monkeypatch.setattr(api, 'run_once', lambda d, log: {'checkin': '今日已签'})
    monkeypatch.setattr(api, '_eligible', api._eligible)
    monkeypatch.setattr(api, 'checkin_sweep', lambda docs, log: {d.uid: '今日已签' for d in docs})
    monkeypatch.setattr(benefits.TraeCheckin, 'run', guest['trae_checkin'])
    post = Mock(side_effect=[{'checked_in': True}, {'checked_in': False}, {'code': 0}, {'checked_in': True}, {'checked_in': True}])
    monkeypatch.setattr(benefits.TraeCheckin, '_post', post)
    credits = guest['Credits']()
    snap = credits.snapshot(docs)
    assert snap['count'] == snap['checkins']['trae'] == 1
    credits.action('credits_run', '')
    credits.manual.join(5)
    assert post.call_count == 1 and not credits.busy()
    assert credits.recent()[0]['detail'] == '签到：今日已签'
    docs.append(buddy)
    stop = threading.Event()
    assert api._dispatch(docs, api._day(), credits.report, stop) == 0
    assert post.call_count == 4
    rows = credits.snapshot(docs)
    assert rows['count'] == 2 and rows['checkins']['trae'] == rows['checkins']['buddy'] == 1
    assert any('TRAE · 示例' in row['title'] and '签到成功' in row['detail'] for row in rows['history'])
    assert 'same' not in str(rows['history'])
    api._dispatch(docs, api._day(), credits.report, stop, interval=True)
    assert post.call_count == 5


def test_checkin_catalog_does_not_schedule_desktop_only_flows():
    docs = [SimpleNamespace(channel_id=cid, capabilities={'checkin'}, api_ready=True, raw={})
            for cid in ('qoder', 'qodercn', 'zcode')]
    assert set(guest['credit_channels']()) == {'buddy', 'trae'}
    assert guest['credit_accounts'](docs) == []


def test_only_cold_start_polls_then_resets_timer(monkeypatch, tmp_path):
    from wbspy import automation as api, store
    import time
    from unittest.mock import Mock
    # Use the locked interval loop; replace only the clock and network-facing work.
    cfg = {'automation': {'enabled': True, 'mode': 'interval', 'interval_minutes': 180}}
    monkeypatch.setattr(api, 'load_config', lambda: cfg)
    monkeypatch.setattr(store, 'load_config', lambda: cfg)
    monkeypatch.setattr(store, 'load_accounts', lambda: [])
    monkeypatch.setattr(api, 'HISTORY_PATH', tmp_path / 'history.json')
    monkeypatch.setattr(api, '_dispatch', Mock(return_value=0))
    clock = time.mktime((2026, 12, 31, 9, 0, 0, 0, 0, -1))
    monkeypatch.setattr(time, 'time', lambda: clock)
    # strftime without a tuple reads the system clock, not the mocked time.time.
    strftime = time.strftime
    monkeypatch.setattr(time, 'strftime', lambda fmt, when=None:
                        strftime(fmt, time.localtime(clock) if when is None else when))
    credits = guest['Credits'].__new__(guest['Credits'])
    credits.api, credits.store = api, store
    credits.next_at, credits.notice = '12-31 10:30', ''
    credits.worker = credits.manual = None
    stop = Mock()
    stop.is_set.side_effect = [False, False, True]
    stop.wait.return_value = True
    credits.poll(stop, cold=True)
    api._dispatch.assert_called_once_with([], '2026-12-31', credits.report, stop, interval=True)
    stop.wait.assert_called_once_with(180 * 60)
    assert credits.next_at == '12-31 12:00'
    clock += 3600
    for _ in range(3):
        assert credits.snapshot([])['next'] == '12-31 12:00'
    stop.reset_mock()
    credits.poll(stop, cold=False)
    stop.wait.assert_called_once_with(180 * 60)
    assert api._dispatch.call_count == 1
    assert credits.next_at == '12-31 13:00'
    monkeypatch.setattr(api, '_load_day', lambda day: (None, {'pending': ['a'], 'retry_at': clock + 300}))
    stop.reset_mock()
    credits.poll(stop, cold=False)
    stop.wait.assert_called_once_with(300)
    assert credits.next_at == '12-31 10:05'


def test_usage_day_counts_responses_not_stream_finalizers():
    usage = guest['usage_day']
    stat = dict(requests=108, prompt_tokens=9050000, completion_tokens=0)
    detail = dict(streams=111, channels={'buddy': [74, 148], 'trae': [37, 111]})
    count, row = usage(detail, stat, {'buddy': 0, 'trae': 158.6}, {'buddy', 'trae'})
    assert count == sum(row['channels'].values()) == row['stream'] == 111
    assert row['tokens'] == 9050000 and row['credits'] == {'buddy': 0, 'trae': 158.6}
    assert row['latency'] == {'buddy': 2, 'trae': 3}
    for finished in (0, 108, 116):
        count, row = usage(dict(detail, streams=90), dict(requests=finished), {}, {'buddy', 'trae'})
        assert count == 111 and count - row['stream'] == 21
    assert usage(5, dict(requests=12), {}, {})[0] == 12
    assert usage(0, {}, {}, {})[0] == 0
    assert usage(dict(streams=7, channels={'buddy': [2, 4]}), dict(requests=10), {}, {'buddy'})[0] == 10
