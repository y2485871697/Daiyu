"""New user admission waits for the exact drawn response; tools retain request serialization."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DOMAIN = ROOT / 'core-domain/src/main/kotlin/app/daiyu/android/domain'
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'
CHAT = APP / 'ui/screens/chat/conversation'


class ReplyAdmissionGateContractTest(unittest.TestCase):
    def test_wait_is_cancellable_and_receipts_are_versioned_not_recovery_authority(self):
        gate = (DOMAIN / 'runtime/ReplyAdmissionGate.kt').read_text()
        for token in ('target?.revision != expected', 'sources == snapshotSources(value)', 'sources.none { row ->',
                      'surface !== owner', 'completed = true', 'waiters.add(thread)',
                      'thread.isInterrupted', 'LockSupport.parkNanos(250_000_000L)',
                      'waiters.remove(thread)', 'it.copy(result = null)'):
            self.assertIn(token, gate)
        self.assertNotIn('LockSupport.park()', gate)
        self.assertNotIn('SQLite', gate)
        tests = (ROOT / 'core-domain/src/test/kotlin/app/daiyu/android/domain/ReplyAdmissionGateTest.kt').read_text()
        for method in ('receiptsBindExactSourceAndRevisionNotStatusOrToolResult',
                       'surfaceSwitchBackgroundAndOldOwnerDetachNeverRearmOrReleaseNewReceipt',
                       'cancellationIsObservedEvenWithoutNotificationAndEmptyRepliesDoNotWait',
                       'aReceiptWakesTheWaiterAndWithdrawalDoesNotNeedAReceipt'):
            self.assertIn(method, tests)

    def test_only_user_admission_waits_and_request_continuation_supersedes_old_receipt(self):
        runner = (DOMAIN / 'ChatRunner.kt').read_text()
        self.assertIn('val hadPending = admitSteering && synchronized(terminalLock)', runner)
        self.assertIn('requireWorkflowClosure(current)', runner)
        self.assertIn('options.replyAdmission?.awaitReady(initial.conversationId', runner)
        self.assertIn('needed = { synchronized(terminalLock) { pendingSupplements.isNotEmpty() } }', runner)
        self.assertIn('options.replyAdmission?.publish(current)', runner)
        self.assertIn('options.replyAdmission?.supersede()', runner)
        self.assertIn('awaitPause(admitSteering = true)', runner)
        self.assertIn('options.replyAdmission?.wake()', runner.split('fun stop()', 1)[1].split('fun pause()', 1)[0])
        controller = (APP / 'ChatController.kt').read_text()
        wait = controller.index('replyAdmission.awaitReady(it, cancelled = { preparationCancelled(token) })')
        self.assertIn('if (preparationCancelled(token)) return null', controller[wait:wait + 250])
        # The retired virtual-display sender is no longer a separate admission path.
        owners = {
            'sendText': 'conversation?.id',
            'sendGui': 'entry.editor.conversationId',
            'sendTerminalJob': 'owner.conversationId',
            'sendTerminal': 'owner.conversationId',
            'sendMcp': 'owner.conversationId',
            'sendBrowser': 'owner.conversationId',
        }
        assignment = 'pendingTextState = TextSendState('
        self.assertEqual(len(owners), controller.count(assignment))
        for method, owner in owners.items():
            with self.subTest(method=method):
                body = controller.split(f'internal fun {method}(', 1)[1].split('\n    }', 1)[0]
                self.assertEqual(1, body.count(assignment))
                state = body.split(assignment, 1)[1].split(')\n', 1)[0]
                self.assertIn(f'waitingForPresentation = {owner}?.let(replyAdmission::pending) == true', state)
                self.assertEqual(method == 'sendText', 'survivesActivityDestroy = !voiceConversation' in state)
        mcp = controller.split('internal fun sendMcp(', 1)[1].split('try { executor.execute', 1)[0]
        self.assertIn('owner.conversationId?.let(replyAdmission::pending)', mcp)
        self.assertNotIn('= conversation?.id', mcp)
        runtime = ROOT / 'core-domain/src/test/kotlin/app/daiyu/android/domain'
        self.assertIn('queuedUserWaitsForExactDisplayReceiptBeforeCommitOrNextOpen',
                      (runtime / 'RunnerSupplementAdmissionTest.kt').read_text())
        self.assertIn('cancellingLastQueuedUserWhileDisplayWaitsDoesNotHoldTheRun',
                      (runtime / 'RunnerSupplementAdmissionTest.kt').read_text())
        self.assertIn('toolContinuationDoesNotWaitForDisplayWithoutQueuedUser',
                      (runtime / 'ChatRunnerContinuationTest.kt').read_text())

    def test_child_receipt_alone_invalidates_section_and_reconnect_aggregates(self):
        for name, expected in (
            ('ChatMessageList.kt', 'sections.indices.all { drawn[it] == receiptSources[it] }'),
            ('ReconnectedAssistantTurn.kt', 'parts.parts.all { terminalDrawn[it.turn.listKey] == it }'),
        ):
            text = (CHAT / name).read_text()
            if name == 'ChatMessageList.kt':
                self.assertIn('previous !== section && previous == section', text)
                self.assertIn('val receiptSources = sectionReceiptSources(sections)', text)
                self.assertIn('sourceWorkflow = section', text)
                self.assertIn('receipts[index] !== receiptSources[index]', text)
            start = text.index('    val allReady =')
            if name == 'ChatMessageList.kt':
                call = 'ReplyReceiptSlot(callbacks, allReady, allDisplayed, allSettled, allDrawn, allBackgroundSectionsLaidOut)'
                aggregated = text[start:text.index(call, start)]
                slot = text.split('internal fun ReplyReceiptSlot(', 1)[1].split('DisposableEffect(callbacks)', 1)[0]
                self.assertIn('val current = callbacks.value', slot)
                published = slot.split('    SideEffect {', 1)[1].split('    }', 1)[0]
                self.assertIn('current.onResumeSectionsLaidOut(allBackgroundSectionsLaidOut)', published)
                # Placement may acknowledge only the captured layout after measurement.
                # Ready/displayed/settled/drawn must still be read in composition.
                placement = ('if (reopenedLayout != null && allBackgroundSectionsLaidOut) '
                             'SideEffect { reopenedLayout.confirmPlacement() }')
                self.assertTrue(aggregated.rstrip().endswith(placement))
                self.assertIn('val allBackgroundSectionsLaidOut =', aggregated)
                self.assertNotIn('SideEffect {', aggregated.rstrip().removesuffix(placement))
            else:
                effect = text.index('    SideEffect {', start)
                aggregated = text[start:effect]
                published = text[effect:].split('    }', 1)[0]
            self.assertIn(expected, aggregated)
            for aggregate, callback in (
                ('allReady', 'onContentReady'), ('allDisplayed', 'onContentDisplayed'),
                ('allSettled', 'onRevealSettled'), ('allDrawn', 'onTerminalDrawn'),
            ):
                self.assertIn(f'val {aggregate} =', aggregated)
                self.assertIn(f'{callback}({aggregate})', published)
            self.assertNotIn('.all {', published)

    def test_surface_and_draw_receipt_are_connected_to_current_source(self):
        main = (APP / 'MainActivity.kt').read_text()
        for token in ('controller.replyAdmission.surface(this@MainActivity, visibleConversation)',
                      'controller.replyAdmission.detach(this)', 'shown.any { target.matches(it.second) }',
                      'editorGeneration == renderedEditorGeneration', 'controller.replyAdmission.complete(revision)'):
            self.assertIn(token, main)
        screen = (CHAT / 'ChatScreen.kt').read_text()
        self.assertIn('onReplyAdmissionReady = { revision -> latest.value.onReplyAdmissionReady(revision) }', screen)
        self.assertIn('if (state.composer.preparingSendKey != null) presentation.pause(false)', screen)
        self.assertIn('controller.replyAdmission.displayTarget()', main)
        self.assertIn('workflowClosingKeys = if (replyTarget?.closeWorkflow == true)', main)
        listing = (CHAT / 'ChatMessageList.kt').read_text()
        for token in ('!projectionReady(it) || !revealSettled(it)',
                      'val receipt = replyDraw.value', 'admissionFrame() == receipt) chatView.post',
                      'replyDraw.value === receipt && admissionFrame() == receipt',
                      'actions.onReplyAdmissionReady(receipt.revision)', 'reveal.bodyInkComplete()'):
            self.assertIn(token, listing)
        receipt = listing.split('if (replyDraw.value === receipt && admissionFrame() == receipt)', 1)[1].split('actions.onReplyAdmissionReady(receipt.revision)', 1)[0]
        self.assertNotIn('.finish()', receipt)
        self.assertNotIn('admissionWasVisible', listing)
        control = (CHAT / 'ReplyPresentationControl.kt').read_text()
        self.assertIn('!revision.equivalent(settledTurn, turn) || pendingLanes.isNotEmpty() || hasUnspentInk()', control)
        self.assertIn('terminalDrawReceipt = turn', control.split('fun confirmTerminalDraw', 1)[1])
        self.assertNotIn('terminalDrawReceipt = turn', control.split('fun setSettled', 1)[1].split('fun confirmTerminalDraw', 1)[0])
        self.assertIn('revealSettled && workflowSettled.value', listing)
        self.assertIn('playback?.control?.confirmTerminalDraw(turn)', listing)
        reconnect = (CHAT / 'ReconnectedAssistantTurn.kt').read_text()
        self.assertIn('parts.parts.all { terminalDrawn[it.turn.listKey] == it }', reconnect)
        self.assertIn('!hasTerminalDrawReceipt(turn) &&', control)
        self.assertIn('if (reply?.reasoningStopped == true) presentation.stopAtVisible()', screen)
        self.assertIn('rows.any { it.listKey == previousKey }) presentation.finish()', screen)
        boundary = listing.split('val ordered = remember(WorkflowSnapshotKey(sourceWorkflow), requestComplete)', 1)[1].split('val bodySources', 1)[0]
        self.assertIn('sourceWorkflow.withResolvedTerminalCards().admitAnswerTail(requestComplete)', boundary)
        self.assertNotIn('running = false', boundary)
        for token in ('val hasNoBodyText = bodySources.isEmpty()',
                      'val textSettled = if (hasNoBodyText) true',
                      '(!requestComplete || workflowSettled.value)',
                      'running = work.running && !requestComplete',
                      'narration.reveal.settled && narration.reveal.bodyInkComplete()'):
            self.assertIn(token, listing)
        handoff = listing.split('onDisclosureHandoffReady = { ready ->', 1)[1].split('onExpandedChange =', 1)[0]
        self.assertIn('onWorkflowSettled(workflowTextSettled && (!requireWorkflowClose || ready))', handoff)
        self.assertNotIn('fullyClosed = ready', handoff)
        runtime = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/MessageMarkdownTest.kt').read_text()
        for token in ('testRequestDisplayAdmissionWaitsForCurrentParsePauseAndNativeFinalDraw',
                      'testRequestDisplayReceiptWaitsForOpenWorkflowNarrationWithoutCollapsing',
                      'testQueuedUserReceiptWaitsUntilOldWorkCardHasActuallyClosedWithoutAnswer',
                      'control.pause(true)', 'control.pause(false)', 'assertEquals(listOf(2L), receipts.map { it.first })',
                      'assertTrue(receipts.single().second > beforeFinalDraw)'):
            self.assertIn(token, runtime)
