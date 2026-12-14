"""Keep confirmation evidence independent of high-frequency runtime diagnostics."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'


class RegenerationTraceContract(unittest.TestCase):
    def test_export_is_opt_in_bounded_and_clearable(self):
        source = (SRC / 'diagnostics/RuntimeDiagnostics.kt').read_text()
        write = source.split('fun regenerationEvent(code: Code)', 1)[1].split('fun exportRegeneration()', 1)[0]
        for condition in ('if (!enabled) return', 'generation.get() != epoch',
                          'regenerationEvents.size == REGENERATION_LIMIT', 'regenerationEvents.removeFirst()'):
            self.assertLess(write.index(condition), write.index('regenerationEvents.addLast('))
        self.assertLess(write.index('regenerationEvents.addLast('), write.index('event(Stage.UI_DISPATCH'))
        self.assertIn('regenerationEvents.clear()', source.split('fun clear() = lock.withLock', 1)[1])
        export = source.split('fun exportRegeneration()', 1)[1].split('fun exportChildTasks()', 1)[0]
        self.assertIn('JSONObject().put("time_ms", it.time).put("code", it.code.name)', export)
        self.assertEqual(2, export.count('.put('))
        store = (SRC / 'diagnostics/DiagnosticLogStore.kt').read_text()
        self.assertIn('.put("regeneration_trace", RuntimeDiagnostics.exportRegeneration())', store)

    def test_confirmation_and_stale_binding_are_distinguishable(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        confirm = activity.split('private fun confirmPrompt(expected:', 1)[1].split('private fun openSettingsFromPage', 1)[0]
        self.assertLess(confirm.index('REGEN_CONFIRM_CLICK'), confirm.index('prompt = null; expected.action()'))
        self.assertIn('REGEN_CONFIRM_IGNORED', confirm)
        dispatch = activity.split('onRegenerate = regenerate@{', 1)[1].split('}, onSpeak =', 1)[0]
        self.assertLess(dispatch.index('REGEN_CONFIRM_DISPATCH'), dispatch.index('messageCallbacks.onConfirmRegenerate('))
        host = (SRC / 'ControllerMessageActions.kt').read_text()
        stale = host.split('if ((binding !== token && !sameConfirmation) || !isCurrent()) {', 1)[1].split('return', 1)[0]
        for reason in ('REGEN_OWNER_INVALIDATED', 'REGEN_BINDING_REPLACED', 'REGEN_CURRENT_CHECK_FAILED'):
            self.assertIn(reason, stale)
        self.assertNotIn('controller.messageAction(', stale)

    def test_cut_and_send_outcome_logged_before_receipt_fence(self):
        source = (SRC / 'ChatController.kt').read_text().split('internal fun messageAction(', 1)[1]
        stages = ['REGEN_WORKER_STARTED', 'REGEN_CUT_STARTED', 'messageActionStore.commitRegenerationCut(revision)',
                  'REGEN_CUT_COMMITTED', 'REGEN_SEND_STARTED', 'sendPrepared(token, owner',
                  'REGEN_SEND_ACCEPTED', 'REGEN_NOT_SENT', 'REGEN_SEND_UNKNOWN', 'complete(result)']
        offsets = [source.index(stage) for stage in stages]
        self.assertEqual(sorted(offsets), offsets)
