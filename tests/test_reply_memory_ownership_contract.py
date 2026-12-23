"""Read-only source contracts for reply receipts and long-lived Compose effects."""
from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'


class ReplyMemoryOwnershipContractTest(unittest.TestCase):
    def test_background_receipt_only_records_presence(self):
        control = (CHAT / 'ReplyPresentationControl.kt').read_text()
        self.assertIn('private var backgroundControlReceipt by mutableStateOf<Boolean?>(null)', control)
        self.assertIn('terminalDrawReceipt == null && backgroundControlReceipt == null', control)
        live = control.split('fun observeLive(', 1)[1].split('fun hasObservedLive', 1)[0]
        self.assertIn('backgroundControlReceipt = null', live.split('if (runtimeOwnsRun) {', 1)[1])
        detached = control.split('fun releaseDetachedControls(', 1)[1].split('fun settleBackgroundBody(', 1)[0]
        self.assertIn('if (!canReleaseDetachedControls(turn)) return', detached)
        self.assertIn('backgroundControlReceipt = true', detached)
        background = control.split('fun settleBackgroundBody(', 1)[1].split('fun traceSwitchBody(', 1)[0]
        self.assertIn('settledTurn = turn', background)
        self.assertIn('if (pendingLanes.isEmpty() && !hasUnspentInk()) backgroundControlReceipt = true', background)
        self.assertNotIn('terminalDrawReceipt =', detached + background)

        # Neither the draw receipt nor settlement can be reduced to presence.
        for field in ('terminalDrawReceipt', 'settledTurn'):
            self.assertIn(f'private var {field} by mutableStateOf<ChatTurnUi.Assistant?>(null, revision)', control)
            self.assertIn(f'revision.equivalent({field}, turn)', control)

    def test_retirement_is_committed_history_only_and_cannot_mutate_mounted_playback(self):
        screen = (CHAT / 'ChatScreen.kt').read_text()
        gate = screen.split('val releaseHistory = ', 1)[1].split('val conversationKey =', 1)[0]
        for guard in ('presentationActive && ownsInput && state.historyReady', 'runtimePhase == ComposerPhase.IDLE',
                      'state.submissionPreview == null && revisionExit == null', 'presentation.hasTerminalDrawReceipt(reply)',
                      'else if (releaseHistory)', 'priorPresentation?.get()'):
            self.assertIn(guard, gate)
        self.assertLess(gate.index('SideEffect {'), gate.index('presentationRetention?.releaseToHistory('))
        self.assertIn('retained?.let { java.lang.ref.WeakReference(it) }', screen)
        control = (CHAT / 'ReplyPresentationControl.kt').read_text()
        handoff = control.split('fun releaseToHistory(', 1)[1].split('fun retain(conversation:', 1)[0]
        for guard in ('!showing.hasTerminalDrawReceipt(turn)', 'retained !== restoredFrom', 'retained.stopped',
                      'retained.pauseRequested', '!showing.finished', 'showing.hasObservedLive()', 'Entry(entry.row, null)'):
            self.assertIn(guard, handoff)
        for mutation in ('finish()', 'lanes.clear()', 'confirmTerminalDraw(', 'reportPending(', 'setSettled('):
            self.assertNotIn(mutation, handoff)

    def test_binding_projects_metadata_before_the_remembered_effect(self):
        screen = (CHAT / 'ChatScreen.kt').read_text()
        before, effect = screen.split('DisposableEffect(presentation) {', 1)
        for projection in ('val bindingStatus = reply?.status?.name', 'val bindingHistoryReady = state.historyReady',
                           'val bindingRetentionId = presentationRetention?.diagnosticId'):
            self.assertIn(projection, before)
        effect = effect.split('    SideEffect {', 1)[0]
        self.assertNotRegex(effect, r'\b(?:state|reply|presentationRetention|reopenedRunningReply)\??\.')
        trace = effect.split('fun traceBinding(', 1)[1].split('traceBinding("mount")', 1)[0]
        for field in ('"status_at_mount" to bindingStatus', '"history_ready_at_mount" to bindingHistoryReady',
                      '"reply" to bindingReplyId', '"scope" to bindingScopeId', '"retention" to bindingRetentionId'):
            self.assertIn(field, trace)
        self.assertNotIn('presentation.', trace)
        self.assertIn('traceBinding("unmount")', effect)
        self.assertIn('submittedSuccessor.value', effect)

    def test_ink_disposers_keep_the_original_publication_not_the_reveal(self):
        ink = (CHAT / 'MarkdownInk.kt').read_text().split('internal fun rememberPartInk(', 1)[1]
        setup, feedback = ink.split('DisposableEffect(ink, paused, publication, id)', 1)
        self.assertIn('val publication = reveal.publication', setup)
        feedback = feedback.split('val following =', 1)[0]
        self.assertNotIn('reveal', feedback)
        self.assertIn('publication.bodyInkIds.add(id)', feedback)
        self.assertIn('ticks.close(); ink.onGlyphDrawn = null; publication.bodyInkIds.remove(id)', feedback)
        pending = ink.split('DisposableEffect(ink, control)', 1)[1].split('LaunchedEffect(', 1)[0]
        self.assertNotIn('reveal', pending)
        self.assertIn('publication.inkPending(ink, false); control?.reportPending(ink, false)', pending)


if __name__ == '__main__':
    unittest.main()
