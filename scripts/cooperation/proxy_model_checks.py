"""Run with the locked pool's offline fixtures, not an installed provider."""
import json
import runpy
import sys
from unittest.mock import patch

import pytest
from test_daiyu_pool import Pool, Response, RATE, UpstreamError

with patch.object(sys, 'argv', ['gateway', '18178', '18179']):
    policy = runpy.run_path('linux_gateway.py')['ModelPolicy']


class LocalPool(policy, Pool):
    def change(self, op, *args):
        catalog = {'buddy': ['workbuddy:m'], 'trae': ['trae:m'], 'cline': ['cline:m']}
        self.set_model(op, json.dumps(args), catalog, self.cfg.copy, self.cfg.update)

    def __init__(self, cfg):
        super().__init__('trae', 'buddy', 'cline')
        self.cfg = cfg
        self.load_models(cfg)


def test_power_preserves_exclusions_after_restart():
    cfg = {}
    pool = LocalPool(cfg)
    pool.change('model', 'trae', 'trae:m', False)
    pool.change('model_power', 'm', False)
    pool = LocalPool(json.loads(json.dumps(cfg)))
    assert not pool.models()
    with pytest.raises(UpstreamError) as error:
        pool.send()
    assert error.value.code == 'model_disabled' and not pool.calls
    pool.change('model_power', 'm', True)
    assert {row['id'] for row in pool.models()} == {'workbuddy:m', 'cline:m'}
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
