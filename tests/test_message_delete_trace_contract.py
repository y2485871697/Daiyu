"""Verify that diagnostics follow the existing delete gates rather than granting new actions."""
from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'


class DeleteTraceContract(unittest.TestCase):
    def test_down_is_observational_and_disabled_reasons_are_distinct(self):
        ui = APP / 'ui/screens/chat/conversation'
        trace = (ui / 'MessageDeleteTrace.kt').read_text()
        self.assertIn('if (!RuntimeDiagnostics.enabled) this', trace)
        self.assertIn('awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)', trace)
        for forbidden in ('.consume(', 'onClick', '.position', 'onDeleteTurn('):
            self.assertNotIn(forbidden, trace)
        bar = (ui / 'MessageActionBar.kt').read_text()
        for reason in ('INTERACTION_DISABLED', 'COVERED', 'ROW_DISABLED', 'MUTATION_DISABLED', 'ENABLED'):
            self.assertIn('DeleteStep.DOWN_' + reason, bar)

    def test_only_the_message_prompt_records_confirmation(self):
        main = (APP / 'MainActivity.kt').read_text()
        self.assertIn('if (current.messageDeletion) Modifier.traceDeleteDown(DeleteStep.CONFIRM_DOWN) else Modifier', main)
        self.assertIn('expected.messageDeletion) messageDelete(DeleteStep.DISMISSED)', main)
        self.assertIn('expected.messageDeletion) messageDelete(DeleteStep.CONFIRM_IGNORED)', main)
        host = (APP / 'ControllerMessageActions.kt').read_text()
        stale = host.split('if ((binding !== token && !sameConfirmation) || !isCurrent()) {', 1)[1].split('return', 1)[0]
        for code in ('BINDING_SAME_SNAPSHOT', 'BINDING_CHANGED', 'OWNER_INVALIDATED', 'CURRENT_CHECK_FAILED'):
            self.assertIn('DeleteStep.' + code, stale)
        self.assertNotIn('controller.messageAction(', stale)
        self.assertIn('val sameConfirmation = confirmedRegeneration && regeneration &&', host)

    def test_worker_outcome_precedes_receipt_filter(self):
        action = (APP / 'ChatController.kt').read_text().split('MessageAction.DELETE_TURN -> {', 1)[1]
        stages = ['DeleteStep.VALIDATING', 'messageActionStore.validate(target)', 'DeleteStep.VALIDATED',
                  'DeleteStep.WRITE_STARTED', 'messageActionStore.deleteTurn(target)', 'DeleteStep.COMMITTED',
                  'DeleteStep.REJECTED', 'DeleteStep.UNKNOWN', 'complete(result)']
        offsets = [action.index(stage) for stage in stages]
        self.assertEqual(sorted(offsets), offsets)
