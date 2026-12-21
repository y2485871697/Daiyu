"""Read-only source contracts for ownership of the two per-run runtime bindings."""
from pathlib import Path
import re
import unittest


MAIN = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'


def method(source, name):
    body = source.split(f'fun {name}(', 1)[1].split('\n    }', 1)[0]
    return ' '.join(re.sub(r'//[^\n]*', '', body).split())


class RunBindingCleanupContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.controller = (MAIN / 'ChatController.kt').read_text(encoding='utf-8')
        cls.send = method(cls.controller, 'sendPrepared')

    def assert_ordered(self, body, *steps):
        start = 0
        for step in steps:
            pos = body.find(step, start)
            self.assertGreaterEqual(pos, 0, f'Missing or out of order: {step}')
            start = pos + len(step)

    def test_partial_bind_and_every_pre_install_exit_share_sender_finally(self):
        self.assert_ordered(self.send,
            'val assistant=Message(',
            'var pendingBindingStore: SQLiteRuntimeStore? = null try { val prepared = try {',
            'val bindingStore = checkNotNull(runtimeStore) pendingBindingStore = bindingStore',
            'bindingStore.bindContextUsage(assistant,',
            'bindingStore.bindCompressionModel(assistant, preparedContext.frozen.summaryIdentity)',
            'val owned = ChatRunner(', 'runtimeStore=bindingStore,',
            'localProblem("运行准备失败")', 'childPreparation.isCurrent()',
            'if (providerBlock != null)', 'ImageAcceptanceBlock.TERMINAL_CONFIGURATION_STALE',
            'val mayCommit=synchronized(this)', 'token.cancellation.isCancelled', 'if (!mayCommit)',
            'val saved=try {', 'database.send(user,assistant,', 'token.persistenceUnconfirmed=',
            'imageAttempt?.accepted(saved)', 'val lifetime=RunResources(assistant,',
            'if(!installed)', 'database.save(assistant.copy(status=RunStatus.INTERRUPTED))')
        self.assertTrue(self.send.endswith(
            'return saved } finally { pendingBindingStore?.releaseRunBindings(assistant) }'))

    def test_only_first_slice_handoff_disarms_sender_before_notification(self):
        # A failed install still returns saved. Neither a receipt nor a later registry
        # lookup can tell the sender whether the run took ownership under the monitor.
        self.assert_ordered(self.send,
            'val installed=synchronized(this) {', 'closed ->', 'token.revoked ->',
            'token.cancellation.isCancelled ->', 'if (interruption != null)',
            'logAcceptedRunInterruption("install", interruption, token) false } else {',
            'check(mainRuns.putIfAbsent(conversationId, lifetime) == null)',
            'enqueueSlice(lifetime,allowStopped=true,firstAfterCommit=true) {',
            'owned.startSlice(assistant, firstHistory.take())',
            '} pendingBindingStore = null notifyChanged();true } } if(!installed)')
        self.assertEqual(self.send.count('pendingBindingStore'), 4)  # declare, arm, transfer, release
        self.assertIn('postSliceResult(lifetime, Result.failure(rejected), startRejected = true)',
                      method(self.controller, 'enqueueSlice'))
        self.assertIn('cleanupRun(lifetime)', method(self.controller, 'postSliceResult'))

    def test_no_cancel_or_close_release_and_normal_run_waits_for_drain(self):
        self.assertEqual(self.controller.count('releaseRunBindings('), 2)
        self.assert_ordered(method(self.controller, 'cleanupRun'),
            'if(!ownsCleanup(lifetime)) return', 'if(!lifetime.deviceCleanup.drained) return',
            'if (!lifetime.screenImagesCleaned)', 'drainingRuns.remove(lifetime.initial.runId)',
            'mainRuns.remove(lifetime.initial.conversationId)',
            'runtimeStore?.releaseRunBindings(lifetime.initial)')

    def test_late_release_checks_both_owners_even_after_store_close(self):
        store = (MAIN / 'storage/SQLiteRuntimeStore.kt').read_text(encoding='utf-8')
        release = method(store, 'releaseRunBindings')
        self.assertNotIn('available()', release)
        self.assert_ordered(release, 'synchronized(bindingsLock)',
            'owner.id == initial.id && owner.runId == initial.runId',
            'val id = initial.conversationId',
            'contextUsageBindings[id]?.let { if (matches(it.first)) contextUsageBindings.remove(id, it)',
            'if (compressionModels[id]?.owner?.let(::matches) == true) compressionModels.remove(id)')
