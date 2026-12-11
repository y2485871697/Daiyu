"""Keep backend, UI, and native-window completion distinct in regression fixtures."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
TESTS = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'

class RegressionCompletionBarriersContractTest(unittest.TestCase):
    def test_answer_admission_waits_for_initial_list_viewport_without_relaxing_deadline(self):
        source = (TESTS / 'ui/screens/chat/conversation/ReasoningWorkflowTest.kt').read_text()
        method = source.split('private fun verifyAnswerAdmission(', 1)[1]
        self.assertIn('onViewportReady = { viewportReady.set(it) }', method)
        list_actions = method.split('ChatMessageList(listOf(displayed), actions.copy(', 1)[1].split('turnExtras =', 1)[0]
        self.assertIn('onVisibleTextAdvance = { advances.incrementAndGet() }', list_actions)
        self.assertIn('onTerminalTextAdvance = { advances.incrementAndGet() }', list_actions)
        order = ('if (listEntry) ui.waitUntil(5_000)', 'ui.mainClock.advanceTimeByFrame()',
                 'awaitNativeWindowDraw(activity.window.decorView)', 'viewportReady.get()',
                 'mainThread { ready = true; done = terminal }', 'val admissionFrames',
                 'ui.waitUntil(5_000)', 'ui.mainClock.advanceTimeByFrame()',
                 'awaitNativeWindowDraw(activity.window.decorView)',
                 'firstVisible != null && advances.get() > 0')
        start = 0
        for token in order:
            start = method.index(token, start) + len(token)
        for oracle in ('No answer text may overlap the closing workflow',
                       'No body feedback during workflow exit',
                       'firstVisible!!.length in 1 until firstChunk.length',
                       'No fabricated visible feedback between received chunks',
                       'Appended received text must also type',
                       'viewport=${viewportReady.get()}', '${paintDump()}'):
            self.assertIn(oracle, method)
        self.assertNotIn('Thread.sleep', method)
        self.assertNotIn('ui.waitUntil(10_000)', method)

    def test_historical_video_send_waits_bounded_frames_and_restores_clock_before_receipt(self):
        source = (TESTS / 'ControllerVideoProductionEntryTest.kt').read_text()
        method = source.split('fun testMissingHistoricalVideoOriginalRejectsBeforeOpeningTheModel()', 1)[1].split('fun testProductionReceiptConsumerNeverOverwritesANewerEditor()', 1)[0]
        self.assertIn('override val requiresWindowDraw = true', source)
        order = ('val previousAutoAdvance = ui.mainClock.autoAdvance',
                 'ui.mainClock.autoAdvance = false', 'setDraft(text)',
                 'dismissIme()', 'awaitImeFrame(send, visible = false)',
                 'ui.waitUntil(5_000)', 'ui.mainClock.advanceTimeByFrame()',
                 'awaitNativeWindowDraw(activity.window.decorView)', 'send.isDisplayed()',
                 'ui.mainClock.advanceTimeByFrame()', 'awaitNodeTouchReady(send)',
                 'send.assertIsDisplayed().assertIsEnabled()',
                 'performSemanticsAction', 'send semantics action must be accepted',
                 'this send must be queued', '} finally {',
                 'ui.mainClock.autoAdvance = previousAutoAdvance', 'awaitTextSendResult(activity)',
                 'assertEquals(0, fixture.opens.get())', 'assertDraft(text)')
        positions = []
        start = 0
        for token in order:
            position = method.index(token, start)
            positions.append(position)
            start = position + len(token)
        self.assertEqual(sorted(positions), positions)
        for token in ('hasTestTag("chat-send") and isEnabled()',
                      'fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1',
                      'assertTrue("send semantics action must be accepted", click())',
                      'fixture.controller.textSendState())',
                      'assertEquals(2, ControllerVideoHistory(db).capture(conversation.id).rows.size)',
                      'fixture.controller.problem?.contains("视频原件") == true',
                      'val text = "  ordinary continuation, original whitespace  "'):
            self.assertIn(token, method)
        self.assertEqual(1, method.count('.performSemanticsAction('))
        self.assertEqual(1, method.count('awaitTextSendResult(activity)'))
        self.assertEqual(1, method.count('ui.mainClock.autoAdvance = previousAutoAdvance'))
        for forbidden in ('Thread.sleep', 'catch (', 'performTouchInput'):
            self.assertNotIn(forbidden, method)

    def test_cancelled_image_successor_waits_for_real_terminal_paint_before_editor_assertion(self):
        source = (TESTS / 'ImageChatHostActivityTest.kt').read_text()
        name = 'testCurrentPageCancelPreparationWinsBeforeCommitAndStaleAttemptCannotCancelNext'
        self.assertIn('override val requiresWindowDraw get() = name == "' + name + '"', source)
        method = source.split('fun ' + name + '()', 1)[1].split('fun testRealPickerOrderedImportUsesCatalogCapabilityAndHistoryRead()', 1)[0]
        order = ('!host().sending && calls.get() == 1 && controller.active == null',
                 'val conversation = controller.database.conversations().single()',
                 'val rows = controller.database.messages(conversation.id).map { it.second }',
                 'assertEquals(2, rows.size)',
                 'val replyId = rows.single { it.role == Message.ASSISTANT_ROLE }.id.value',
                 'val replyCopy = hasContentDescription("复制回答") and hasAnyAncestor(hasTestTag("chat-turn:$replyId"))',
                 'val previousAutoAdvance = ui.mainClock.autoAdvance',
                 'ui.mainClock.autoAdvance = false', 'ui.waitUntil(5_000)',
                 'ui.mainClock.advanceTimeByFrame()',
                 'awaitNativeWindowDraw(activity.window.decorView)',
                 'val copies = ui.onAllNodes(replyCopy, useUnmergedTree = true).fetchSemanticsNodes().size',
                 'val editors = ui.onAllNodesWithTag("chat-draft").fetchSemanticsNodes().size',
                 'copies == 1 && editors == 1',
                 'assertDraft("")',
                 '} finally {\n            ui.mainClock.autoAdvance = previousAutoAdvance',
                 'android.util.Log.i("ImageHostReadiness", terminalState)')
        positions = []
        start_at = 0
        for token in order:
            position = method.index(token, start_at)
            positions.append(position)
            start_at = position + len(token)
        self.assertEqual(sorted(positions), positions)
        for oracle in ('host().cancelPreparation(session, oldAttempt)',
                       'assertTrue(controller.database.conversations().isEmpty())',
                       'assertEquals(0, calls.get())',
                       'assertEquals(1, session.attachments.state.value.ready.size)',
                       'assertNull(host().cancelPreparation(session, oldAttempt))',
                       'assertFalse(checkNotNull(session.attempt).cancelled)',
                       'finally { release.countDown() }', 'finally { nextRelease.countDown() }'):
            self.assertIn(oracle, method)
        self.assertEqual(2, method.count('node("chat-send").performClick()'))
        for forbidden in ('Thread.sleep', 'performSemanticsAction', 'catch (',
                          'onAllNodesWithContentDescription("复制回答"', 'clockLag'):
            self.assertNotIn(forbidden, method)

    def test_deferred_delivery_counts_wait_for_the_actual_delayed_messages(self):
        for filename in ('TextSendTicketTest.kt', 'TextSendActivityTest.kt'):
            source = (TESTS / filename).read_text()
            released = source.split('delivery.release())' if filename == 'TextSendActivityTest.kt'
                                    else 'held = delivery.release()', 1)[1]
            wait = 'awaitControl("all deferred controller messages delivered") { delivery.deliveredCount == held }'
            self.assertIn(wait, released)
            assertion = 'assertEquals("all real deferred messages have now run on main", held, delivery.deliveredCount)' if filename == 'TextSendActivityTest.kt' else 'assertEquals(held, delivery.deliveredCount)'
            self.assertLess(released.index(wait), released.index(assertion))
        ticket = (TESTS / 'TextSendTicketTest.kt').read_text()
        for oracle in ('assertEquals(1, callbacks.get())', 'assertSame(accepted, result.get())',
                       'assertFalse(controller.cancelTextSend(ticket))',
                       'controller.acknowledgeTextSend(ticket)', 'assertEquals(2, rows.size)'):
            self.assertIn(oracle, ticket)
        gate = (TESTS / 'TextSendDeliveryGate.kt').read_text()
        self.assertIn('handler.enqueueHeld(msg, time)', gate)
        self.assertIn('if (deferred.remove(msg) != null) delivered++', gate)

    def test_workspace_alias_input_retains_canonical_output_and_exact_safety_oracles(self):
        text = (TESTS / 'ConversationWorkspacesActivityTest.kt').read_text()
        method = text.split('fun testAddSwitchRemoveAndReopenPreserveOtherConversationAndActualFiles()',1)[1].split('fun testRealActivity',1)[0]
        for name in ('first', 'second', 'third'):
            self.assertIn('ConversationWorkspaceBinding.Private(' + name + '.canonicalPath)', method)
            self.assertIn(name + '.path', method)
        for value in ('assertEquals("keep", marker.readText())', 'assertNull(fixture.database.workspaceBinding(other))',
                      'assertNull(fixture.database.workspaceBinding(null))', 'assertEquals(current, reopened.workspaceBinding(owner))',
                      'assertEquals(first.canonicalFile, frozen.resolved.hostDirectory)'):
            self.assertIn(value, method)
        self.assertIn('ConversationWorkspaceBinding.Private(first.path), updated.active', text)

    def test_retirement_waits_for_ui_before_final_exact_count_and_queue_assertions(self):
        text = (TESTS / 'ui/screens/settings/LinuxInstallClickTest.kt').read_text()
        method = text.split('private fun finishRetirement(',1)[1].split('fun testOneClick',1)[0]
        self.assertIn('ui.onAllNodesWithTag("linux-install-progress")', method)
        self.assertLess(method.index('prepared == null'), method.index('ui.onAllNodesWithTag("linux-install-progress")'))
        self.assertLess(method.index('ui.onAllNodesWithTag("linux-install-progress")'), method.index('assertEquals(expected, transactions.discarded.size)'))
        for value in ('assertFalse(dispatcher.pending)', 'node("linux-install-progress").assertDoesNotExist()', 'assertNoLegacyActions()'):
            self.assertIn(value, method)
        self.assertEqual(1, method.count('dispatcher.runNext()'))

    def test_stopped_assistant_save_waits_native_paint_and_unique_editor(self):
        source = (TESTS / 'MessageActionsActivityTest.kt').read_text()
        name = 'testStoppedAssistantSettlingRevalidatesTheUnchangedUserWithoutLosingItsEdit'
        self.assertIn('override val requiresWindowDraw get() = name == "' + name + '"', source)
        method = source.split('fun ' + name + '()', 1)[1].split('\n    fun ', 1)[0]
        order = ('fixture.session("regenerated edited answer", held = false)',
                 'val previousAutoAdvance = ui.mainClock.autoAdvance',
                 'ui.mainClock.autoAdvance = false',
                 'instrumentation.runOnMainSync { retainedControls(activity).onSend("keep my edited question") }',
                 'ui.waitUntil(5_000)', 'ui.mainClock.advanceTimeByFrame()',
                 'awaitNativeWindowDraw(activity.window.decorView)',
                 'ui.onAllNodesWithContentDescription("复制回答", useUnmergedTree = true).fetchSemanticsNodes().size == 1',
                 'ui.onAllNodesWithTag("chat-draft").fetchSemanticsNodes().size == 1',
                 '} finally { ui.mainClock.autoAdvance = previousAutoAdvance }',
                 'awaitControl("one explicit save after revalidation")')
        positions = [method.index(token) for token in order]
        self.assertEqual(sorted(positions), positions)
        for oracle in ('snapshot.revision != beforeRevision',
                       'assertEquals(2, state.composer.selectionStart); assertEquals(8, state.composer.selectionEnd)',
                       'assertSame(additions,', 'assertEquals(0, fixture.opens.get())',
                       '!fixture.controller.dataBusy && call("getInlineMessageEditor") == null && fixture.opens.get() == 1',
                       'assertEquals(user.id, rewritten.id)',
                       'assertEquals("separate ordinary draft", fixture.database.conversations().single { it.id == conversation.id }.draft)'):
            self.assertIn(oracle, method)

    def test_image_receipt_recovery_uses_bounded_manual_frames_before_real_ui_checks(self):
        source = (TESTS / 'ImageChatHostActivityTest.kt').read_text()
        method = source.split('fun testExistingConversationLostReceiptRecoveryThenUneditedPureImageUsesDurableNextOwner()', 1)[1].split('fun testNewChatCommitThenRecreationBeforeReceiptDoesNotReuseAcceptedOwner()', 1)[0]
        order = ('val previousAutoAdvance = ui.mainClock.autoAdvance',
                 'ui.mainClock.autoAdvance = false',
                 'activity = startMain(waitForVisualIdle = false)',
                 'replacement restored the exact recoverable image attempt',
                 'ui.onAllNodes(hasTestTag("image-host-recover") and isEnabled())',
                 'assertDraft("")',
                 'node("image-host-recover").assertIsDisplayed().assertIsEnabled().performClick()',
                 '!host().sending && !host().fenced',
                 'finishHost(waitForVisualIdle = false)',
                 'ui.mainClock.autoAdvance = previousAutoAdvance')
        positions = [method.index(token) for token in order]
        self.assertEqual(sorted(positions), positions)
        self.assertIn('ui.waitUntil(10_000) {\n                ui.mainClock.advanceTimeByFrame()', method)
        self.assertEqual(4, method.count('assertDraft("")'))
        self.assertEqual(2, method.count('ui.mainClock.autoAdvance = previousAutoAdvance'))
        self.assertIn('ui.mainClock.autoAdvance = previousAutoAdvance', method.split('} finally {', 1)[1])
        for token in ('assertEquals(originalRows, controller.database.messages(conversation.id))',
                      'assertEquals(1, calls.get()); assertEquals(0, recoveryFactories.get())',
                      'assertEquals(successor, saved.owner); assertEquals(1L, saved.generation)',
                      'assertEquals(frozen.revision, revisionField.getLong(activity))',
                      'assertEquals(newImage.id, (users.last().blocks.single() as MessageBlock.Image).reference.id)',
                      'assertEquals(2, documents.opens.get())', 'assertEquals(2L, host().session.generation)'):
            self.assertIn(token, method)
        for forbidden in ('Thread.sleep', 'performSemanticsAction', 'ImageSendReceipt.Accepted'):
            self.assertNotIn(forbidden, method)

    def test_restored_history_image_uses_manual_frames_through_real_settings_return(self):
        source = (TESTS / 'ImageChatHostActivityTest.kt').read_text()
        method = source.split('private fun checkRestoredHistoryImage()', 1)[1].split('fun testRealPageExitRevokesThumbnailRetainedWhileSidebarWasOpen()', 1)[0]
        self.assertIn('ui.mainClock.advanceTimeByFrame()\n                restoredImage.isDisplayed()', method)
        self.assertIn('restoredImage.assertIsDisplayed()', method)
        cold = method.split('val previousAutoAdvance = ui.mainClock.autoAdvance', 1)[1]
        order = ('ui.mainClock.autoAdvance = false',
                 'finishHost(waitForVisualIdle = false)',
                 'activity = startMain(waitForVisualIdle = false)',
                 'ready()', 'val sidebar = ui.onNode(hasContentDescription("打开侧边栏") and hasClickAction())',
                 'ui.onAllNodes(hasContentDescription("打开侧边栏") and hasClickAction())',
                 'sidebar.assertIsDisplayed().performClick()', 'val drawerSettings = ui.onNodeWithTag("drawer-dock-settings")',
                 'drawerSettings.isDisplayed()', 'stableFrames >= 2',
                 'awaitNodeTouchReady(drawerSettings)', 'drawerSettings.assertIsDisplayed().performClick()',
                 'settings route revoked the history loader',
                 'settings.assertIsDisplayed()', 'assertNull(host().historyLoader)',
                 'controlMain { activity.onBackPressedDispatcher.onBackPressed() }')
        positions = [cold.index(token) for token in order]
        self.assertEqual(sorted(positions), positions)
        self.assertIn('ui.mainClock.advanceTimeByFrame()\n                settings.isDisplayed()', cold)
        returned = cold.split('controlMain { activity.onBackPressedDispatcher.onBackPressed() }', 1)[1]
        self.assertLess(returned.index('ready()'), returned.index('assertEquals(1, calls.get())'))
        self.assertIn('assertEquals(1, documents.opens.get())', returned)
        cleanup = cold.split('} finally {', 1)[1]
        self.assertLess(cleanup.index('finishHost(waitForVisualIdle = false)'), cleanup.index('ui.mainClock.autoAdvance = previousAutoAdvance'))
        self.assertIn('} finally {\n                ui.mainClock.autoAdvance = previousAutoAdvance', cleanup)
        for forbidden in ('Thread.sleep', 'performSemanticsAction', 'catch (', 'mainThread {'):
            self.assertNotIn(forbidden, cold)

    def test_restored_drawer_advances_frames_until_displayed_and_stable_before_touch(self):
        source = (TESTS / 'ImageChatHostActivityTest.kt').read_text()
        method = source.split('val drawerSettings = ui.onNodeWithTag("drawer-dock-settings")', 1)[1].split('settings route revoked the history loader', 1)[0]
        for token in ('ui.waitUntil(10_000)', 'ui.mainClock.advanceTimeByFrame()',
                      'if (!drawerSettings.isDisplayed())', 'previousBounds = null',
                      'stableFrames = 0', 'drawerSettings.fetchSemanticsNode().boundsInRoot',
                      'stableFrames = if (bounds == previousBounds) stableFrames + 1 else 0',
                      'previousBounds = bounds', 'stableFrames >= 2'):
            self.assertIn(token, method)
        self.assertLess(method.index('ui.mainClock.advanceTimeByFrame()'), method.index('drawerSettings.isDisplayed()'))
        self.assertLess(method.index('stableFrames >= 2'), method.index('awaitNodeTouchReady(drawerSettings)'))
        self.assertLess(method.index('awaitNodeTouchReady(drawerSettings)'), method.index('drawerSettings.assertIsDisplayed().performClick()'))
        self.assertEqual(1, method.count('.performClick()'))
        for token in ('Thread.sleep', 'performSemanticsAction', 'catch ('):
            self.assertNotIn(token, method)

    def test_delivery_task_selection_keeps_real_state_and_oracles_inside_manual_scope(self):
        source = (TESTS / 'MainVirtualDisplayCallbackTest.kt').read_text()
        method = source.split('private fun selectDeliveryTasks(): Any = withCleanupUiFrames {', 1)[1].split('private fun openDeliveryApproval()', 1)[0]
        order = ('tapCleanupEntry()', 'val observe = awaitCleanupTouchReady("vd-cleanup-observe-tasks")',
                 'assertEquals(0, taskObservations.get())', 'assertEquals(0, handoffSends.get())',
                 'observe.assertIsEnabled().performClick()', 'ui.onAllNodesWithTag("vd-delivery-task-23")',
                 'val task23 = awaitCleanupTouchReady("vd-delivery-task-23")',
                 'cleanupNode("vd-delivery-task-12").assertIsOff()',
                 'cleanupNode("vd-delivery-task-23").assertIsOff()',
                 'cleanupNode("vd-cleanup-freeze-delivery").assertIsNotEnabled()',
                 'task23.performClick()', 'ui.onAllNodes(hasTestTag("vd-delivery-task-23") and isOn())',
                 'ui.onAllNodes(hasTestTag("vd-cleanup-freeze-delivery") and isEnabled())',
                 'cleanupNode("vd-cleanup-freeze-delivery").assertIsEnabled()',
                 'assertEquals(1, taskObservations.get())', 'assertEquals(0, cleanupSends.get())',
                 'mainThread { visit = invokeMain("getVirtualDisplayCleanupVisit") }', 'checkNotNull(visit)')
        positions = [method.index(token) for token in order]
        self.assertEqual(sorted(positions), positions)
        self.assertEqual(2, method.count('ui.waitUntil(5_000) {\n            ui.mainClock.advanceTimeByFrame()'))
        self.assertEqual(2, method.count('.performClick()'))
        self.assertEqual(2, method.count('assertEquals(0, handoffSends.get())'))
        for token in ('Thread.sleep', 'performSemanticsAction', 'catch (', 'autoAdvance =', 'awaitUniqueTag',
                      'awaitDialogTouchReady', 'awaitDialogEnter'):
            self.assertNotIn(token, method)

    def test_cleanup_frame_scope_restores_entry_clock_and_waits_actual_touch_target(self):
        source = (TESTS / 'MainVirtualDisplayCallbackTest.kt').read_text()
        scope = source.split('private fun <T> withCleanupUiFrames', 1)[1].split('private fun awaitCleanupTouchReady', 1)[0]
        for token in ('val previous = clock.autoAdvance', 'try {', 'clock.autoAdvance = false',
                      'return block()', '} finally {', 'clock.autoAdvance = previous'):
            self.assertIn(token, scope)
        self.assertNotIn('autoAdvance = true', scope)
        ready = source.split('private fun awaitCleanupTouchReady', 1)[1].split('private fun awaitCleanupGone', 1)[0]
        for token in ('check(!ui.mainClock.autoAdvance)', 'ui.waitUntil(5_000)',
                      'ui.mainClock.advanceTimeByFrame()', 'matches.size <= 1', 'matches.singleOrNull()',
                      'isEnabled().matches(current)', 'target.isDisplayed()', 'awaitNodeTouchReady(target)',
                      'target.assertIsDisplayed().assertIsEnabled()'):
            self.assertIn(token, ready)
        self.assertIn('override val requiresWindowDraw = true', source)
        self.assertNotIn('awaitDialogTouchReady', source)
        base = (TESTS / 'ComposeActivityTestCase.kt').read_text()
        self.assertIn('signals.isNotEmpty()', base)
        self.assertIn('awaitDialogEnter(target)\n        awaitNodeTouchReady(target)', base)

    def test_cleanup_callers_keep_freeze_close_and_stale_oracles_inside_manual_scope(self):
        source = (TESTS / 'MainVirtualDisplayCallbackTest.kt').read_text()
        approval = source.split('private fun openDeliveryApproval()', 1)[1].split('fun testRealMainSelectsOneOwnedTask', 1)[0]
        self.assertIn('= withCleanupUiFrames {', approval)
        self.assertLess(approval.index('selectDeliveryTasks()'), approval.index('awaitCleanupTouchReady("vd-cleanup-freeze-delivery").performClick()'))
        for name in ('testRealMainClosingSelectedDeliveryNeverSendsAndStaleSubmitCannotGrant',
                     'testRealMainCleanupCloseBeforeSubmitFencesOriginalCallbackWithoutWriteOrLeaseRelease'):
            method = source.split('fun ' + name + '()', 1)[1].split('\n    fun ', 1)[0]
            self.assertLess(method.index('withCleanupUiFrames {'), method.index('tapCleanupEntry()') if 'tapCleanupEntry()' in method else method.index('selectDeliveryTasks()'))
            self.assertLess(method.index('awaitCleanupTouchReady("vd-cleanup-close").performClick()'), method.index('awaitCleanupGone()'))
            for token in ('assertNull(invokeMain("getVirtualDisplayCleanupVisit"))',
                          'assertEquals(0, cleanupSends.get())', 'assertEquals(beforeObserve, observations.get())',
                          'assertSame(entry, fixture.controller.virtualDisplayEntry())', 'assertEquals(0, gate.availablePermits())'):
                self.assertIn(token, method)
        closed = source.split('private fun awaitCleanupGone()', 1)[1].split('private fun awaitEnabled', 1)[0]
        for token in ('ui.waitUntil(5_000)', 'ui.mainClock.advanceTimeByFrame()',
                      'invokeMain("getVirtualDisplayCleanupVisit") == null',
                      'cleanupNode("vd-cleanup-close").assertDoesNotExist()',
                      'cleanupNode("vd-cleanup-status").assertDoesNotExist()'):
            self.assertIn(token, closed)

    def test_second_image_cold_restore_and_pure_image_send_keep_bounded_manual_frames(self):
        source = (TESTS / 'ImageChatHostActivityTest.kt').read_text()
        method = source.split('fun testExistingConversationLostReceiptRecoveryThenUneditedPureImageUsesDurableNextOwner()', 1)[1].split('fun testNewChatCommitThenRecreationBeforeReceiptDoesNotReuseAcceptedOwner()', 1)[0]
        cold = method.split('successor controller ready', 1)[1].split('} finally {', 1)[0]
        order = ('ui.mainClock.autoAdvance = false', 'activity = startMain(waitForVisualIdle = false)',
                 'cold Activity restored the durable successor without an image-send fence',
                 'ui.onAllNodesWithTag("chat-draft")', 'assertDraft("")',
                 'pick(1); waitImages(1); setImageCapability()',
                 'ui.onAllNodes(hasTestTag("chat-send") and isEnabled())', 'node("chat-send").performClick()',
                 '!host().sending && controller.active == null && calls.get() == 2', 'assertFalse(host().fenced)')
        positions = [cold.index(token) for token in order]
        self.assertEqual(sorted(positions), positions)
        self.assertEqual(3, cold.count('ui.waitUntil(10_000) {\n                ui.mainClock.advanceTimeByFrame()'))
        self.assertNotIn('autoAdvance = previousAutoAdvance', cold)
        self.assertEqual(2, method.count('node("chat-send").performClick()'))
        self.assertEqual(2, method.count('pick(1); waitImages(1); setImageCapability()'))
        self.assertIn('ui.mainClock.advanceTimeByFrame()\n            controlMain { assertFalse(host().fenced) }\n            assertDraft("")', cold)

    def test_workspace_invalid_confirmation_reads_committed_draft_after_sheet_entry(self):
        source = (TESTS / 'WorkspaceNameDialogsActivityTest.kt').read_text()
        mount = source.split('private fun mount(', 1)[1].split('@OptIn', 1)[0]
        self.assertIn('awaitDialogEnter(node("prompt-input"))', mount)
        method = source.split('fun testInvalidNameRetainsDraftAndDismissalsNeverConfirm()', 1)[1].split('fun testRetainedRenameInput', 1)[0]
        order = ('mount(rename)', 'performTextReplacement("../invalid")',
                 'assertEditableText("../invalid")', 'dismissIme()',
                 'awaitDialogEnter(node("prompt-input"))', 'node("dialog-confirm").performClick()',
                 'node("prompt-input").assertTextContains("../invalid")',
                 'assertEquals(confirmsBefore, confirmations.get())',
                 'assertEquals(dismissalsBefore, dismissals.get())')
        cursor = 0
        for token in order:
            cursor = method.index(token, cursor) + len(token)
        for action in ('"cancel"', '"back"', '"outside"', '"confirm"'):
            self.assertIn(action, method)
        self.assertIn('assertEquals(0, fixture.opens.get())', method)

    def test_configuration_restore_waits_for_worker_receipt_before_exact_preference_assertions(self):
        source = (TESTS / 'BackupActivityTest.kt').read_text()
        method = source.split('fun testRealCompleteImportOffersConfigurationConfirmationWithoutApplying()', 1)[1].split('\n    fun ', 1)[0]
        order = ('assertEquals(before,modelPreferences().all)',
                 'node("dialog-confirm").assertTextEquals("确认恢复")',
                 'observedDataNotice.set(null)', 'restorePress(DialogInterface.BUTTON_POSITIVE)',
                 'awaitState { !controller.dataBusy && observedDataNotice.get() == "配置已恢复" }',
                 'assertEquals("https://imported.invalid",modelPreferences().getString("endpoint",null))')
        cursor = 0
        for token in order:
            cursor = method.index(token, cursor) + len(token)
        for token in ('assertEquals(before[name],modelPreferences().all[name])',
                      'assertTrue(modelPreferences().getBoolean("credential-rebind-required",false))',
                      'assertEquals(0,modelCalls.get())'):
            self.assertIn(token, method)

    def test_model_editor_uses_fresh_state_queries_after_single_click(self):
        text = (TESTS / 'LocalCatalogModelsActivityTest.kt').read_text()
        self.assertIn('private fun awaitEditorSwitch', text)
        self.assertIn('ui.onAllNodes(expected).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1', text)
        self.assertIn('hasAnyAncestor(hasTestTag("catalog-model-editor"))', text)
        method = text.split('fun testModelBadgesUseExplicitNamesAndKeepOnlyTheCurrentModelCheck()',1)[1]
        for tag, before, after in (('支持视觉', 'true', 'false'), ('搜索工具', 'false', 'true')):
            start = 'awaitEditorSwitch("settings-switch:' + tag + '", ' + before + ')'
            click = 'editorSwitch("settings-switch:' + tag + '").performClick()'
            finish = 'awaitEditorSwitch("settings-switch:' + tag + '", ' + after + ')'
            self.assertLess(method.index(start), method.index(click))
            self.assertLess(method.index(click), method.index(finish))
            self.assertEqual(1, method.count(click))
        for value in ('it.contextWindowOverride == 8000', 'it.visionOverride == false', 'it.requestOptions.openAiWebSearchEnabled', 'assertEquals(0, fixture.opens.get())'):
            self.assertIn(value, method)

    def test_protocol_save_awaits_detail_reopen_before_alias_selection(self):
        text = (TESTS / 'ResponsesSearchSettingsActivityTest.kt').read_text()
        method = text.split('fun testChatModelSearchPersistsWithoutChangingEndpointOrSending()',1)[1].split('fun testSaveError',1)[0]
        self.assertIn('saveModel()\n        awaitModelEditor()\n        editCurrentModelSearch(true, expandNative = false)', method)
        self.assertIn('assertEquals(before.endpoint, fixture.settings.load().endpoint)', method)
        self.assertIn('editCurrentModelSearch(false, expandNative = false)', method)

        for token in ('ProviderProtocol.CHAT_COMPLETIONS, current.protocol',
                      'assertTrue(current.requestOptions.openAiWebSearchEnabled)',
                      'assertFalse(current.requestOptions.nativeSearchEnabled(current.protocol, current.model, current.endpoint))',
                      'assertFalse(fixture.settings.loadForRun().requestOptions.openAiWebSearchEnabled)',
                      'openCurrentModelSearchEditor(expandNative = false)',
                      'node("catalog-model-search-expand").assertDoesNotExist()',
                      'node("settings-switch:原生搜索").assertDoesNotExist()',
                      'awaitModelSearchEditorClosed()', 'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, method)

    def test_sponsor_waits_for_entry_focus_and_native_dialog_removal(self):
        text = (TESTS / 'SettingsExternalLinksActivityTest.kt').read_text()
        self.assertIn('private fun awaitSponsorReady()', text)
        ready = text.split('private fun awaitSponsorReady()',1)[1].split('private fun awaitSponsorClosed()',1)[0]
        self.assertIn('awaitDialogEnter(node("sponsor-wechat"))', ready)
        self.assertIn('awaitNodeWindowFocus(node("sponsor-wechat"))', ready)
        closed = text.split('private fun awaitSponsorClosed()',1)[1].split('fun testSponsorSwitches',1)[0]
        self.assertIn('ui.onAllNodesWithTag("preview-dialog-viewport")', closed)
        self.assertIn('awaitNodeWindowFocus(node("page:APP 信息与更新"))', closed)
        method = text.split('fun testSponsorSwitchesOriginalQrsAndClosesWithoutOpeningPayment()',1)[1].split('fun testPausedOrRetiredSponsorCallback',1)[0]
        self.assertEqual(3, method.count('awaitSponsorReady()'))
        self.assertEqual(3, method.count('awaitSponsorClosed()'))
        self.assertEqual(1, method.count('sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)'))
        self.assertEqual(2, method.count('node("preview-dialog-scrim").assertHasClickAction().performSemanticsAction(SemanticsActions.OnClick) { click -> assertTrue(click()) }'))
        for value in ('ui.onNodeWithContentDescription("关闭").assertDoesNotExist()',
                      'assertEquals(before, fixture.database.exportBackup())', 'assertDraft("sponsor unsent")'):
            self.assertIn(value, method)

    def test_sponsor_system_back_requires_stable_native_window_before_single_delivery(self):
        text = (TESTS / 'SettingsExternalLinksActivityTest.kt').read_text()
        method = text.split('fun testSponsorSwitchesOriginalQrsAndClosesWithoutOpeningPayment()', 1)[1].split('fun testPausedOrRetiredSponsorCallback', 1)[0]
        reopened = method.split('entry("赞助").performClick()', 1)[1].split('entry("赞助").performClick()', 1)[0]
        order = ['awaitSponsorReady()', 'node("sponsor-wechat").assertIsSelected()',
                 'dismissIme()',
                 'awaitDialogImeFrame(node("sponsor-wechat"), visible = false)',
                 'instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)', 'awaitSponsorClosed()']
        for before, after in zip(order, order[1:]):
            self.assertIn(before, reopened)
            self.assertIn(after, reopened)
            self.assertLess(reopened.index(before), reopened.index(after))
        self.assertEqual(1, method.count('sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)'))
        self.assertEqual(1, method.count('dismissIme()'))
        self.assertEqual(1, method.count('awaitDialogImeFrame(node("sponsor-wechat"), visible = false)'))
        self.assertNotIn('awaitImeFrame(node("sponsor-wechat"), visible = false)', method)
        for oracle in ('assertEquals(before, fixture.database.exportBackup())',
                       'assertEquals(settings, fixture.settings.loadForEditing().settings)',
                       'assertEquals(0, fixture.opens.get())', 'assertDraft("sponsor unsent")'):
            self.assertIn(oracle, method)
        self.assertNotIn('Thread.sleep', method)

    def test_assistant_back_waits_for_settled_sheet_and_native_ime_before_single_back(self):
        text = (TESTS / 'AssistantNavigationActivityTest.kt').read_text()
        method = text.split('private fun back(system: Boolean)', 1)[1].split('fun testHeaderAndSystemBack', 1)[0]
        order = ['awaitNodeWindowFocus(current)', 'awaitDialogEnter(current)', 'dismissIme()',
                 'awaitDialogImeFrame(current, visible = false)', 'if (system)',
                 'instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)']
        for before, after in zip(order, order[1:]):
            self.assertLess(method.index(before), method.index(after))
        self.assertEqual(1, method.count('sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)'))
        self.assertIn('ui.onNodeWithContentDescription("返回").performClick()', method)
        for oracle in ('assertEquals(profile, fixture.controller.assistantStore.read(profile.id))',
                       'assertEquals(selected, fixture.controller.assistantStore.selectedId.value)',
                       'assertEquals(before, fixture.database.exportBackup())', 'assertEquals(0, fixture.opens.get())',
                       'ui.onNodeWithText("Unsaved name").assertDoesNotExist()'):
            self.assertIn(oracle, text)

    def test_assistant_actions_reacquire_lazy_item_after_key_scroll_and_native_touch_fence(self):
        source = (TESTS / 'AssistantNavigationActivityTest.kt').read_text()
        helper = source.split('private fun actions(id: String)', 1)[1].split('private fun edit()', 1)[0]
        order = ('val list = node("assistant-list")', 'awaitDialogTouchReady(list)',
                 'list.performScrollToKey(id)', 'ui.mainClock.advanceTimeByFrame()',
                 'ui.waitForIdle()', 'val item = node("assistant-item-$id")',
                 'awaitNodeTouchReady(item)', 'item.performTouchInput { longClick() }',
                 'awaitUniqueTag("assistant-action-edit")')
        self.assertEqual(sorted(helper.index(token) for token in order),
                         [helper.index(token) for token in order])
        self.assertNotIn('scrollToDescendant', helper)
        method = source.split('fun testNewAssistantCancelAndOutsideKeepCreatedDefaultsWithoutSavingDraft()', 1)[1].split('    fun ', 1)[0]
        for token in ('listOf(false, true)', 'listOf("cancel", "header", "system", "outside")',
                      'assertEquals(created, store.read(created.id))', 'actions(created.id)',
                      'node("assistant-edit-name").assertTextEquals(created.name)',
                      'assertEquals(bindings, fixture.database.conversations().associate',
                      'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, method)

    def test_assistant_edit_waits_for_the_actions_sheet_before_one_real_touch(self):
        source = (TESTS / 'AssistantNavigationActivityTest.kt').read_text()
        helper = source.split('private fun edit()', 1)[1].split('private fun back(', 1)[0]
        order = ('val action = node("assistant-action-edit")',
                 'awaitDialogTouchReady(action)', 'action.performClick()',
                 'awaitUniqueTag("assistant-editor")',
                 'ui.onNodeWithContentDescription("关闭").assertDoesNotExist()',
                 'ui.onNodeWithTag("assistant-action-edit").assertDoesNotExist()')
        self.assertEqual([helper.index(token) for token in order],
                         sorted(helper.index(token) for token in order))
        self.assertEqual(1, helper.count('.performClick()'))
        for forbidden in ('performSemanticsAction', 'Thread.sleep', 'catch (', 'repeat('):
            self.assertNotIn(forbidden, helper)
        method = source.split('fun testHeaderAndSystemBackReturnThroughActionsAndListWithoutSaving()', 1)[1].split('    fun ', 1)[0]
        for oracle in ('for (fromSettings in listOf(true, false))',
                       'for (system in listOf(false, true))',
                       'ui.onNodeWithText("Unsaved name").assertDoesNotExist()',
                       'assertEquals(profile, fixture.controller.assistantStore.read(profile.id))',
                       'assertEquals(selected, fixture.controller.assistantStore.selectedId.value)',
                       'assertEquals(before, fixture.database.exportBackup())',
                       'assertEquals(0, fixture.opens.get())'):
            self.assertIn(oracle, method)

    def test_empty_projection_cannot_replace_the_first_pending_body(self):
        text = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        self.assertIn('val hasDisplayBody = projection?.sources?.any { it.isNotBlank() } == true', text)
        self.assertIn('val contentReady = hasNoBodyText || (projection?.sources == sources &&', text)
        self.assertIn('onContentDisplayed(hasDisplayBody || contentReady)', text)
        self.assertIn('val generationComplete = (turn.status != RunStatus.RUNNING || requestComplete) && ordered.pending.isEmpty() && contentReady', text)
        test = (TESTS / 'ui/screens/chat/conversation/MessageMarkdownTest.kt').read_text()
        method = test.split('fun testEmptyProjectionDoesNotCountAsPreviouslyDisplayedBody()', 1)[1].split('fun testColdPendingTurnReplacement', 1)[0]
        for oracle in ('MarkdownProjection(listOf(""),', 'entered.count == 0L',
                       'ui.onNodeWithTag("markdown-pending", useUnmergedTree = true).assertDoesNotExist()',
                       'ui.onNodeWithContentDescription("复制回答", useUnmergedTree = true).assertDoesNotExist()',
                       'release.countDown()', 'body("empty-to-body", "First body.").assertIsDisplayed()'):
            self.assertIn(oracle, method)

    def test_retained_callbacks_capture_inspector_metadata_not_detached_nodes(self):
        text = (TESTS / 'ComposeActivityTestCase.kt').read_text()
        helper = text.split('protected fun retainedClickCallback(', 1)[1].split('protected fun retainedClick(', 1)[0]
        for value in ('getModifierInfo()', 'InspectableValue', 'it.inspectableElements',
                      '.single { it.name == "onClick" }.value'):
            self.assertIn(value, helper)
        for forbidden in ('SemanticsActions.OnClick', 'getDeclaredField', 'isAccessible', 'runCatching'):
            self.assertNotIn(forbidden, helper)
        assistant = (TESTS / 'AssistantNavigationActivityTest.kt').read_text()
        self.assertIn('val staleCreate = retainedClickCallback(newButton)', assistant)
        self.assertIn('mainThread { staleCreate() }', assistant)
        bulk = (TESTS / 'ModelBulkSelectionActivityTest.kt').read_text()
        self.assertIn('val oldSettings = retainedClickCallback(reveal("local-model-rename:bulk-first"))', bulk)
        self.assertIn('mainThread { oldSettings() }', bulk)
        linux = (TESTS / 'ui/screens/settings/LinuxSettingsScreenTest.kt').read_text()
        for name in ('oldSwitch', 'oldBeforeFiles'):
            self.assertIn('val ' + name + ' = retainedClickCallback(', linux)
            self.assertIn('mainThread { ' + name + '() }', linux)

    def test_retained_chat_identity_starts_after_terminal_ink_and_native_capture(self):
        text = (TESTS / 'ui/navigation/PageRetainedContentActivityTest.kt').read_text()
        body = text.split('private fun assertRealChatReturn(', 1)[1].split('fun testRealChatIdlePauseResume', 1)[0]
        tokens = ['val answer = ui.onNodeWithText("Retained formatted answer")',
                  'ui.onAllNodes(hasContentDescription("复制回答") and',
                  'hasAnyAncestor(hasTestTag("chat-turn:retained-answer")), useUnmergedTree = true)',
                  'terminalClearanceReleased.get()',
                  'val baselinePixels = captureScreenNode(',
                  'val originalMessage = answer.fetchSemanticsNode().id', 'route = "settings"',
                  'assertEquals(originalMessage, answer.fetchSemanticsNode().id)',
                  'assertEquals(originalBounds, answer.fetchSemanticsNode().boundsInRoot)',
                  'assertSame(originalMessagesIdentity, messagesIdentity)', 'assertEquals(0, disposals)']
        cursor = 0
        for token in tokens:
            position = body.index(token, cursor)
            cursor = position + len(token)
        self.assertIn('ui.mainClock.advanceTimeByFrame()', body)
        self.assertIn('SideEffect { terminalClearanceReleased.set(clearance == null) }', body)
        self.assertNotIn('markdown-pending', body)
        baseline = body.split('val baselineView =', 1)[1].split('val baselinePixels =', 1)[0]
        order = ('ui.mainClock.autoAdvance = false', 'ui.waitUntil(5_000)',
                 'ui.mainClock.advanceTimeByFrame()', 'ui.waitForIdle()',
                 'awaitNativeWindowDraw(baselineView)', 'terminalClearanceReleased.get()',
                 'finally { ui.mainClock.autoAdvance = baselineAutoAdvance }')
        self.assertEqual(sorted(baseline.index(token) for token in order),
                         [baseline.index(token) for token in order])
        self.assertIn('returnFrames.forEachIndexed', body)
        self.assertIn('originalSize, frame.size', body)

    def test_long_append_drives_bounded_real_draws_before_the_original_geometry_deadline(self):
        source = (TESTS / 'ui/screens/chat/conversation/ChatMessageSpacingTest.kt').read_text()
        helper = source.split('private fun awaitAppendedTailPaint(', 1)[1].split('    fun testSameItem', 1)[0]
        for token in ('markdownBlocksLength(app.daiyu.android.MarkdownParser.parse(receivedText))',
                      'ui.mainClock.autoAdvance = false', 'expectedLength - previousLength + 30',
                      'ui.mainClock.advanceTimeByFrame()', 'awaitNativeWindowDraw(nativeView)',
                      'paintSlots.sampleInk("tail")', 'painted in previous..expectedLength',
                      'assertTrue("A long append must actually traverse an intermediate painted frontier", intermediate)',
                      'finally { ui.mainClock.autoAdvance = wasAdvancing }'):
            self.assertIn(token, helper)
        order = ('ui.mainClock.autoAdvance = false', 'instrumentation.runOnMainSync { publish() }',
                 'ui.mainClock.advanceTimeByFrame()', 'awaitNativeWindowDraw(nativeView)', 'paintSlots.sampleInk("tail")')
        self.assertEqual([helper.index(token) for token in order], sorted(helper.index(token) for token in order))
        method = source.split('fun testSameItemStreamingGrowthFollowsUntilTouchAndExplicitBottomRestoresIt()', 1)[1].split('    fun ', 1)[0]
        self.assertLess(method.index('awaitAppendedTailPaint(first.finalText, receivedText) {'),
                        method.index('first.copy(finalText = receivedText)'))
        self.assertLess(method.index('first.copy(finalText = receivedText)'),
                        method.index('assertCompactTail("流式增高末尾")'))
        for token in ('ui.waitUntil(5_000)', 'performTouchInput { click(center) }',
                      'ChatScrollRequest(2)', 'assertCompactTail("触摸后末尾")'):
            self.assertIn(token, method)

    def test_formal_failure_fixtures_keep_real_touch_save_and_native_draw_boundaries(self):
        history = (TESTS / 'ActivityTest.kt').read_text()
        for token in ('node("chat-composer-surface").fetchSemanticsNode().boundsInRoot.top',
                      'minOf(listBounds.bottom, composerTop) - listBounds.top',
                      'swipeDown(startY = touchHeight * 0.4f, endY = touchHeight * 0.8f)',
                      'assertTrue("the history gesture must detach from the live tail", afterDrag.touchEpoch > beforeDrag.touchEpoch && !afterDrag.following)'):
            self.assertIn(token, history)
        editor = (TESTS / 'ui/screens/settings/CatalogModelEditorLayoutTest.kt').read_text()
        for name, expected in (('firstSave', '131072'), ('secondSave', '1500000')):
            begin = editor.index(f'val {name} = saves + 1')
            end = editor.index(f'assertEquals("{expected}", checkNotNull(saved).contextWindow)', begin)
            self.assertIn(f'ui.waitUntil(5_000) {{ saves == {name} }}', editor[begin:end])
        switches = (TESTS / 'ui/screens/settings/SettingsSwitchOffStateTest.kt').read_text()
        self.assertIn('override val requiresWindowDraw = true', switches)
        self.assertIn('distance(pixels[thumbX, y], thumb) < .035f', switches)
        local = (TESTS / 'LocalCatalogModelsActivityTest.kt').read_text()
        body = local.split('fun testInvalidRenameAndCancelledDeletionNeverMutateTheCatalog()', 1)[1].split('    fun ', 1)[0]
        for token in ('awaitDialogEnter(node("catalog-model-editor"))',
                      'awaitNodeTouchReady(node("local-model-delete:extra-local"))',
                      'awaitNodeTouchReady(node("dialog-cancel"))',
                      'ui.onAllNodesWithText("删除这个本地模型？")',
                      'assertEquals(before, fixture.settings.localModelCatalogSnapshot())',
                      'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, body)

    def test_history_touch_checks_bounded_body_progress_not_only_outer_list_range(self):
        source = (TESTS / 'ActivityTest.kt').read_text()
        case = source.split('fun testStreamingFollowStopsOnTouchAndEarlierHistory()', 1)[1].split('fun testVideoLifecycleBinding', 1)[0]
        for token in ('row.getBoolean("follow_bottom")', 'row.getLong("touch_epoch")',
                      'row.getBoolean("tail_bounded")', 'row.getDouble("tail_viewport_offset_px")',
                      'row.getDouble("tail_inner_scroll_px")', 'afterDrag.touchEpoch > beforeDrag.touchEpoch',
                      'afterDrag.innerScroll < beforeDrag.innerScroll - 1.0',
                      'else assertFalse("the unbounded list must leave its scroll end", atScrollEnd())',
                      'it.maxOffset > tapped.maxOffset + 1.0',
                      'kotlin.math.abs(it.viewportOffset - tapped.viewportOffset) <= 1.0',
                      'row.getDouble("tail_max_offset_px")',
                      'kotlin.math.abs(it.innerScroll - tapped.innerScroll) <= 1.0',
                      'tapped.innerScroll, afterTap.innerScroll, 1.0',
                      'else assertFalse("new text must not pull the unbounded list to the end", atScrollEnd())'):
            self.assertIn(token, case)
        reading_tap = case.split('val readableBottom =', 1)[1].split('val beforeTap =', 1)[0]
        self.assertIn('it - bounds.topLeft', reading_tap)
        self.assertIn('list.children.map { it.boundsInRoot.intersect(readable) }', reading_tap)
        self.assertNotIn('list.positionInRoot', reading_tap)
        for token in ('composer.boundsInRoot.top', 'awaitNativeWindowDraw(listView)',
                      'messages.performTouchInput { down(point) }',
                      'finally { messages.performTouchInput { up() } }',
                      'it.touchEpoch > beforeTap.touchEpoch && !it.following'):
            self.assertIn(token, case)
        self.assertEqual(5, case.count('ui.waitUntil(5_000)'))
        self.assertIn('finally { ui.mainClock.autoAdvance = tapAutoAdvance }', case)
        self.assertNotIn('touchedRange.value() < touchedRange.maxValue()', case)

    def test_stream_history_anchor_waits_for_native_geometry_and_excludes_empty_rows(self):
        text = (TESTS / 'ActivityTest.kt').read_text()
        body = text.split('fun testStreamingFollowStopsOnTouchAndEarlierHistory()', 1)[1].split('fun testVideoLifecycleBinding', 1)[0]
        tokens = ['dismissIme()', 'awaitImeFrame(messages, visible = false)',
                  'append("initial streaming revision published"', 'messages.performScrollToKey(anchorTurn.listKey)',
                  'awaitNodeTouchReady(messages)', 'val tag = "chat-turn:${anchorTurn.id}"',
                  'awaitNodeTouchReady(node(tag))', 'val anchor = node(tag).fetchSemanticsNode()',
                  'val top = anchor.positionInRoot.y', 'append("post-swipe streaming revision published"',
                  'assertEquals("touch stops streaming follow", top, node(tag).fetchSemanticsNode().positionInRoot.y, 1f)']
        cursor = 0
        for token in tokens:
            position = body.index(token, cursor)
            cursor = position + len(token)
        for token in ('assertTrue(state.indexedPrefixSize > 0)',
                      'assertEquals(owner.id, shown().last().second.id)',
                      'choiceList.performScrollToIndex(optionIndex)',
                      'ui.waitUntil(5_000) { located.isDisplayed() }'):
            self.assertIn(token, body)
        self.assertNotIn('messages.performScrollToKey(anchorTurn.id)', body)
        self.assertNotIn('messages.performScrollToKey(anchorKey)', body)
        for token in ('state.turns.filterIsInstance<ChatTurnUi.User>()',
                      'it.id.startsWith("su-")', 'anchorTurn = historyUsers[4]',
                      'assertEquals(conversation.id.value, state.conversationKey)',
                      'anchor.positionInRoot.y >= anchorViewport.top',
                      'anchor.positionInRoot.y + anchor.size.height <= anchorViewport.bottom',
                      'activity.getExternalFilesDir(null)',
                      'awaitNodeTouchReady(node(tag))', 'val anchor = node(tag).fetchSemanticsNode()',
                      'ChatGeometryTrace.observe', 'if (frames.size == 64) frames.removeFirst()',
                      'visual-diagnostics/stream-history-anchor/frames.jsonl', 'throw failure', 'observation.close()'):
            self.assertIn(token, body)


    def test_frozen_raster_compares_every_application_pixel_not_the_system_clock(self):
        text = (TESTS / 'ui/screens/chat/conversation/DoubaoCallOverlayTest.kt').read_text()
        body = text.split('fun testRasterReallyFreezesAnimatedChildrenNotOnlyState()', 1)[1].split('fun testClosingPicture', 1)[0]
        for token in ('mount(safeDrawingFixture = true)',
                      'val surface = ui.onNodeWithTag("test-call-screenshot-container")',
                      'SystemClock.sleep(1_100L)', 'ui.mainClock.advanceTimeBy(180L)',
                      'for (y in 0 until first.height) for (x in 0 until first.width)',
                      'first[x, y], second[x, y]'):
            self.assertIn(token, body)
        self.assertEqual(2, body.count('captureScreenNode(surface)'))
        self.assertNotIn('captureScreenNode(ui.onRoot())', body)

    def test_raw_terminal_keys_use_the_live_compose_input_connection_and_exact_bytes(self):
        text = (TESTS / 'terminal/TerminalScreenTest.kt').read_text()
        body = text.split('fun testRawKeysAndControlUseOriginalSendAndDisableAfterUnknown()', 1)[1].split('fun testComposingTextMustCommitBeforeShortcutCanSend()', 1)[0]
        for token in ('show(interceptInput = true)', 'ui.waitUntil(5_000) { inputRequest.get() != null }',
                      'val connection = checkNotNull(inputRequest.get())', '.createInputConnection(',
                      'assertTrue(connection.commitText("z", 1))', 'finally { connection.endBatchEdit() }',
                      'node("terminal-key:Tab").assertIsNotEnabled()',
                      'node("terminal-direct-input").assertIsNotEnabled()',
                      'assertTrue(created.isEmpty()); assertEquals(0, closes)'):
            self.assertIn(token, body)
        for key in ('Esc', 'Tab', '←', '↑', '↓', '→', 'Ctrl'):
            self.assertIn(f'node("terminal-key:{key}").assertIsEnabled().performClick()', body)
        self.assertNotIn('activity.currentFocus', body)

    def test_question_arrival_dismisses_only_verified_system_education_before_first_live_draw(self):
        text = (TESTS / 'ui/screens/chat/conversation/WorkflowDisclosureDirectionTest.kt').read_text()
        body = text.split('private fun verifyQuestionArrival(', 1)[1]
        order = ['testTag("question-arrival-composer").pointerInput(Unit)',
                 'while (true) awaitPointerEvent().changes.forEach { it.consume() }',
                 'dismissDesktopEducationTooltip(instrumentation, ui, ui.onNodeWithTag("question-arrival-composer"))',
                 'val arrivalHost =', 'ui.mainClock.autoAdvance = false',
                 'ui.runOnUiThread { presented = true }', 'repeat(160) { frame ->',
                 'captureScreenNode(ui.onNodeWithTag("question-arrival-root"), advanceAnimationClock = false)',
                 'colored > pixels.width / 2']
        cursor = 0
        for token in order:
            position = body.index(token, cursor)
            cursor = position + len(token)
        self.assertEqual(1, body.count('dismissDesktopEducationTooltip('))
        for token in ('320f * density', '420f * density',
                      'first.top!! >= rootTop && first.top!! + 3f * density < safe',
                      '(p.red - (1f - opacity)) / opacity > .8f',
                      '(p.blue - (1f - opacity)) / opacity > .8f',
                      '(p.green - (1f - opacity)) / opacity < .3f',
                      'assertEquals("Physical follow must still finish at the original safe edge", safeBottom, tailBottom, 2f)',
                      'Arrival must not submit'):
            self.assertIn(token, body)
        helper = (TESTS / 'DesktopEducationTooltip.kt').read_text()
        for token in ('TYPE_SYSTEM', 'owner == "com.android.systemui"',
                      'Tap handle to access menu and display options',
                      'automation.windows.none { it.id == windowId } && educationWindows().isEmpty()',
                      'flags = originalFlags'):
            self.assertIn(token, helper)
        for forbidden in ('Thread.sleep', 'pressBack', 'KEYCODE_BACK', 'catch ('):
            self.assertNotIn(forbidden, body)

if __name__ == '__main__':
    unittest.main()
