"""Wiring invariants only. Socket lifetime and real KSU replacements need device checks."""
from pathlib import Path
import re
import unittest


ROOT = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/terminal'


class KsuWitnessRejoinContract(unittest.TestCase):
    def setUp(self):
        self.src = (ROOT / 'KsuWitness.kt').read_text(encoding='utf-8')
        self.prepare = self.src.split('fun prepare(', 1)[1].split('internal fun accept(', 1)[0]
        self.finish, self.compare = self.src.split('fun finish(', 1)[1].split('fun equivalent(', 1)

    def test_failed_join_releases_only_its_own_reservation(self):
        self.assertNotIn('attempted', self.src)
        self.assertIn('pending != null || session != null', self.prepare)
        cleanup = self.finish.split('finally {', 1)[1]
        self.assertLess(cleanup.index('if (pending === join)'), cleanup.index('pending = null'))
        self.assertIn('join.close()', cleanup)
        self.assertNotIn('boundary = null', cleanup)
        self.assertNotIn('prepare(', self.finish + self.compare)
        self.assertNotIn('ProcessBuilder', self.src)

    def test_new_socket_cannot_certify_replacement(self):
        self.assertIn('helper == installed && observed.size == snapshot.size', self.src)
        self.assertIn('observed.indices.all', self.src)
        self.assertLess(self.prepare.index('!previous.matches(snapshot, helper)'),
                        self.prepare.index('LocalServerSocket('))
        self.assertLess(self.finish.index('!pins.confirms(join.pin, hash)'), self.finish.index('session = Session('))
        self.assertEqual(self.src.count('.latest = now'), 1)
        self.assertLess(self.compare.index('check(current.pins.record(old, now, hash))'),
                        self.compare.index('current.owner.latest = now'))
        self.assertIn('session !== current || boundary !== current.owner', self.compare)
        self.assertIn('modeEpoch !== epoch', self.prepare)

    def test_no_poll_of_an_inflight_reply_or_lock_inversion(self):
        body = self.src.split('private fun retireIfDisconnected', 1)[1].split('internal class Join', 1)[0]
        self.assertLess(body.index('synchronized(current)'), body.index('idle(current.socket)'))
        self.assertLess(self.prepare.index('retireIfDisconnected(it)'), self.prepare.index('synchronized(lock)'))
        self.assertIn('Os.poll(arrayOf(fd), 0)', self.src)
        self.assertIn('if (session === current)', body)

    def test_negative_frames_are_closed_and_never_accepted(self):
        reader = (ROOT / 'native/daiyu_ksu_witness.h').read_text(encoding='utf-8')
        self.assertEqual(set(re.findall(r'fail (\d+)', reader)),
                         set(re.findall(r'"E(\d+)" to Phase', self.src)))
        self.assertIn('readerFailures[line]?.let(mark)\n                return null', self.src)
        self.assertIn('check(peer.peerCredentials.uid == 0)', self.src)
        registry = (ROOT / 'TerminalRegistry.kt').read_text(encoding='utf-8')
        self.assertLess(registry.index('receipt.put("ksu_witness"'), registry.index('result.remove("ksu_witness")'))
