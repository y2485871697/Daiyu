from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'
CHAT = APP / 'ui/screens/chat/conversation'


class ChatSubmissionPreviewContractTest(unittest.TestCase):
    def test_append_success_is_silent_but_failure_feedback_and_receipt_cleanup_remain(self):
        main = (APP / 'MainActivity.kt').read_text()
        settlement = main.split('private fun settleSupplementReceipt()', 1)[1].split('private fun supplementMediaBlocked', 1)[0]
        admission = main.split('private fun submitSupplement(', 1)[1].split('private fun currentControlOwner()', 1)[0]
        self.assertIn('is SupplementAdmission.Accepted -> Unit', settlement)
        self.assertNotIn('追加内容已保存，将在当前任务的安全边界继续', main)
        self.assertNotIn('追加已排队，等待当前提问处理', main)
        self.assertIn('is SupplementAdmission.Rejected -> toast("追加未受理")', settlement)
        self.assertIn('is SupplementAdmission.Unconfirmed -> toast("追加结果未确认")', settlement)
        self.assertLess(settlement.index('updateDraft("")'), settlement.index('supplementDraft.finish('))
        self.assertIn('if (draft.isNotEmpty()) return', settlement)
        self.assertIn('controller.queueSupplement(owner, ticket.messageId, text, images, videos, ::settle)', admission)
        self.assertIn('retainedDraft.receiveQueued(ticket.messageId, queued)', admission)
        self.assertIn('supplementDraft.queuedReceipt?.let', settlement)
        self.assertIn('ticket.editor == current', settlement)
        self.assertIn('supplementDraft.finishQueued(ticket)', settlement)
        self.assertNotIn('window.decorView.postDelayed(', admission)
        self.assertIn('等待接入引导', (CHAT / 'ChatComposer.kt').read_text())

    def test_local_preflight_error_uses_request_divider_without_faking_a_reply(self):
        controller = (APP / 'ChatController.kt').read_text()
        finish = controller.split('private fun publishLocalSendFailure(', 1)[1].split('private fun releasePreparation(', 1)[0]
        self.assertIn('preparation !== token', finish)
        self.assertIn('token.admittedUserId != null', finish)
        self.assertIn('recordLocalSendFailure(token.conversationOwner,', finish)
        self.assertIn('publishLocalSendFailure(token)', finish)
        context = controller.split('val preparedContext = try {', 1)[1].split('ImageSendMilestone.CONTEXT_READY', 1)[0]
        self.assertIn('localProblem(when (failure)', context)
        self.assertIn('"上下文准备已取消"', context)
        self.assertIn('localSendFailure = controller.localSendFailure(selected?.id)', (APP / 'MainActivity.kt').read_text())
        ui = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('ChatFailureDivider(visibleLocalSendFailure.id, visibleLocalSendFailure.details)', ui)
        self.assertIn('ChatFailureDivider(turn.listKey, turn.error)', ui)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatSubmissionActivityTest.kt').read_text()
        self.assertIn('testContextCancellationUsesRequestFailureDividerWithoutAReplyOrReconnect', test)
        self.assertIn('ui.onNodeWithText("请求失败").assertIsDisplayed().performClick()', test)

    def test_preview_is_screen_projection_not_authoritative_rows(self):
        screen = (CHAT / 'ChatScreen.kt').read_text()
        self.assertIn('submissionTurns(state.turns, state.submissionPreview)', screen)
        self.assertIn('ChatMessageList(displayedTurns, actions', screen)
        preview = (CHAT / 'ChatSubmissionPreview.kt').read_text()
        self.assertIn('ChatTurnUi.User(preview.key, text, pending = true, editMedia = preview.editMedia,', preview)
        self.assertIn('turns.take(assistantIndex) + pending + turns.drop(assistantIndex)', preview)
        self.assertIn('turns.take(index)', preview)
        for forbidden in ('database', 'Message(', 'RunStatus.COMPLETED', 'executor', 'controller'):
            self.assertNotIn(forbidden, preview)

    def test_preview_is_retired_by_exact_receipt_not_text_equality(self):
        preview = (CHAT / 'ChatSubmissionPreview.kt').read_text()
        self.assertIn('val settledId = preview.settledUserId ?: preview.settledAssistantId', preview)
        self.assertIn('settledId != null && turns.containsSubmissionId(settledId)', preview)
        self.assertIn('is StreamingTurns -> containsRowId(id)', preview)
        self.assertIn('drafts.any { it.id == id } || stream.containsRowId(id)', preview)
        self.assertIn('else -> any { it.id == id }', preview)
        stream = (CHAT / 'StreamingTurns.kt').read_text()
        self.assertIn('tail.any { it.id == id } || id in history.rowIds', stream)
        self.assertIn('rows.mapTo(hashSetOf()) { it.id }', stream)
        self.assertNotIn('it.text ==', preview)
        main = (APP / 'MainActivity.kt').read_text()
        self.assertIn('settledAssistantId = assistant.id.value', main)
        self.assertIn('pending.editorOwner', main)
        self.assertIn('preview.first == selected?.id', main)

    def test_pending_user_is_not_an_action_target(self):
        source = (CHAT / 'ChatMessageList.kt').read_text().split('internal fun UserTurn(', 1)[1].split('internal fun AssistantTurn(', 1)[0]
        self.assertNotIn('onLongClick', source)
        self.assertNotIn('UserTurnMenu', source)
        self.assertNotIn('internal fun UserTurnMenu(', (CHAT / 'ChatMenus.kt').read_text())
        body = (CHAT / 'ChatMessageList.kt').read_text().split('private fun UserMessageBody(', 1)[1].split('@Composable', 1)[0]
        self.assertIn('SelectionContainer {', body)
        self.assertIn('if (actions.editingMessageKey != turn.listKey) MessageActionBar(', source)
        self.assertIn('messageActionsEnabled = !turn.pending', source)
        self.assertIn('branchEnabled = !turn.pending', source)
        self.assertIn('Modifier.testTag("chat-send-preview")', source)
        main = (APP / 'MainActivity.kt').read_text()
        copy = main.split('private fun copyMessage(id: String)', 1)[1].split('private fun cycleChatGptSpeed', 1)[0]
        self.assertIn('submissionTurns(chatState.turns, chatState.submissionPreview).filterIsInstance<ChatTurnUi.User>()', copy)
        self.assertIn('.firstOrNull { it.pending && it.listKey == id }', copy)
        self.assertLess(copy.index('chatState.submissionPreview'), copy.index('val turns = chatState.turns'))
        self.assertNotIn('正在准备发送', source)

    def test_normal_preparation_uses_existing_composer_control_not_extra_status_or_footer(self):
        main = (APP / 'MainActivity.kt').read_text()
        self.assertNotIn('正在准备上下文并核实发送结果', main)
        self.assertNotIn('text = "取消发送准备"', main)
        self.assertIn('val renderedTextSend = pendingTextSend', main)
        self.assertIn('onCancelSend = { renderedTextSend?.let(::cancelPendingTextSend) }', main)
        projection = main.split('preparingSendKey = pendingTextSend?.takeIf', 1)[1].split('editorGeneration =', 1)[0]
        self.assertIn('it.ticket === pending.ticket', projection)
        self.assertIn('?.ticket?.previewKey', projection)
        self.assertNotIn('it.result', projection)
        self.assertIn('progressText = when {', main)
        composer = (CHAT / 'ChatComposer.kt').read_text()
        self.assertIn('if (regenerating) actions.onPauseRegeneration()', composer)
        self.assertIn('else if (preparingSend) actions.onCancelSend()', composer)
        self.assertNotIn('key(state.preparingSendKey ?: state.controlOwnerKey)', composer)
        self.assertIn('return pointerInput(Unit)', composer)
        self.assertIn('if (!enabledAtDown) return@awaitEachGesture', composer)
        self.assertIn('val press = ComposerControlPress(latest)', composer)
        self.assertIn('val pressedActions = press.actions', composer)
        self.assertIn('pressedActions.onControlRelease()', composer)
        self.assertIn('view.post { if (pressed.value === press) pressed.value = null }', composer)
        self.assertIn('if (submitting || mediaSubmitting) Modifier else Modifier.controlGesture', composer)
        self.assertIn('preparingSend -> "取消发送"', composer)
        self.assertIn('!submitting && state.mainContextCompressing', composer)

    def test_pending_draft_is_only_hidden_for_its_exact_editor_and_ticket(self):
        main = (APP / 'MainActivity.kt').read_text()
        pending = main.split('val hideTextSubmission =', 1)[1].split('val regeneration =', 1)[0]
        for guard in ('inlineMessageEditor == null',
                      'pending.editorOwner == ChatController.TextSendOwner(selected?.id, editorGeneration, draftRevision)',
                      'pending.text == draft', 'controller.textSendState()?.ticket === pending.ticket'):
            self.assertIn(guard, pending)
        self.assertIn('val hideSubmittedDraft = hideTextSubmission || regeneration?.editedText != null', main)
        self.assertIn('else if (hideSubmittedDraft) "" else inlineMessageEditor?.text ?: draft', main)
        self.assertIn('selectionStart = if (successor?.text != null) selectionStart else if (hideSubmittedDraft || successor != null) 0', main)
        self.assertIn('selectionEnd = if (successor?.text != null) selectionEnd else if (hideSubmittedDraft || successor != null) 0', main)
        self.assertNotIn('draft =', pending)
        composer = (CHAT / 'ChatComposer.kt').read_text()
        self.assertIn('preparingSend -> ChatPreviewIcons.Pause', composer)
        self.assertNotIn('preparingSend -> app.daiyu.android.ui.icons.DaiyuIcons.Stop', composer)
        self.assertIn('preparingSend -> "取消发送"', composer)

    def test_unconsumed_receipt_has_real_activity_and_palette_regressions(self):
        activity = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/TextSendActivityTest.kt').read_text()
        for oracle in ('testCommittedReceiptKeepsPreparingControlUntilUiConsumesIt',
                       'testRejectedReceiptKeepsPreparingControlUntilUiConsumesIt',
                       'TextSendDeliveryGate(fixture.controller)', 'invokeHost(activity, "publishChat", false, null, false)',
                       'assertEquals(submission.ticket.previewKey, projected.composer.preparingSendKey)',
                       'assertSame(submission.ticket, checkNotNull(fixture.controller.textSendState()).ticket)'):
            self.assertIn(oracle, activity)
        chrome = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatChromeActivityTest.kt').read_text()
        self.assertIn('testPreparingCancelUsesTheExistingActivePaletteInBothThemes', chrome)
        self.assertIn('colors.appendContent.compositeOver(fill)', chrome)
        self.assertIn('colors.appendContainer.compositeOver(behind)', chrome)

    def test_regeneration_preview_is_admission_scoped_and_rolls_back(self):
        controller = (APP / 'ChatController.kt').read_text()
        action = controller.split('internal fun messageAction(', 1)[1].split('internal fun skillManagement()', 1)[0]
        self.assertLess(action.index('if (!messageMutationsAvailable(target.conversationId))'), action.index('regenerationPreviews[target.conversationId] = preview'))
        self.assertIn('val actionExecutor = if (stableBranch) messageBranchExecutor else executor', action)
        self.assertLess(action.index('regenerationPreviews[target.conversationId] = preview'), action.index('actionExecutor.execute'))
        self.assertIn('acceptedAssistantId = token.admittedVoiceOwner?.id?.value', action)
        self.assertIn('preview.key == revisionPreparation?.revisionKey', action)
        self.assertIn('RegenerationSendOutcome.ACCEPTED && acceptedAssistantId != null', action)
        self.assertIn('regenerationPreviews[conversation] = preview.copy(assistantId = acceptedAssistantId,', action)
        self.assertIn('userId = revisionPreparation?.admittedUserId)', action)
        self.assertIn('editedText = replacementText.takeIf { action == MessageAction.SAVE_EDIT }', action)

    def test_real_activity_tests_hold_before_commit_and_keep_zero_open_oracle(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ChatSubmissionActivityTest.kt').read_text()
        for oracle in ('preparing.await(5, TimeUnit.SECONDS)', 'assertEquals(original.dropLast(1), fixture.database.messages(conversation.id))',
                       'assertEquals(0, fixture.opens.get())', 'assertNull(fixture.controller.active)',
                       'testRegenerationKeepsDurableCutOnRejectedSend',
                       'testAcceptedRegenerationReplacesPreviewOnlyAfterExactNewReplyIsPublished'):
            self.assertIn(oracle, source)


    def test_send_motion_is_owned_outside_the_dual_page_host_and_actions_share_its_clock(self):
        main = (APP / 'MainActivity.kt').read_text()
        motion = (CHAT / 'UserMessageEntrance.kt').read_text()
        screen = (CHAT / 'ChatScreen.kt').read_text()
        rows = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertLess(main.index('val pageUserMessageEntrance ='), main.index('conversation.ChatPageHost('))
        self.assertIn('suppliedUserMessageEntrance = pageUserMessageEntrance', main)
        self.assertIn('val userMessageEntrance = suppliedUserMessageEntrance ?:', screen)
        self.assertNotIn('Animatable(if (request.claim()', motion)
        self.assertLess(motion.index('if (!active)'), motion.index('if (request.claim())'))
        self.assertLess(motion.rindex('snapshotFlow { request.revisionReady && (!awaitPlacement || motion.positioned) }.first { it }'), motion.index('if (request.claim())'))
        self.assertEqual(2, motion.count('snapshotFlow { request.revisionReady && (!awaitPlacement || motion.positioned) }.first { it }'))
        self.assertIn('withTimeoutOrNull(240)', motion)
        self.assertIn('item.offset >= visibleBottom', rows)
        self.assertIn('alpha = userMessageActionEntranceAlpha(entering.progress.value)', rows)
        self.assertIn('interactionEnabled = actionsAvailable', rows)

    def test_sidebar_blocks_actions_but_not_the_visible_user_bubble(self):
        main = (APP / 'MainActivity.kt').read_text()
        entrance = main.split('val pageUserMessageEntrance =', 1)[1].split('conversation.ChatPageHost(', 1)[0]
        self.assertIn('pageState.userMessageEntrance, routeActive, awaitPlacement = true', entrance)
        self.assertIn('messageActionsCovered = !chatRouteSelected || sidebarVisible', main)

    def test_send_first_paint_waits_for_current_tail_geometry_and_reserves_the_reply_gap(self):
        main = (APP / 'MainActivity.kt').read_text()
        send = main.split('private fun sendDraft(', 1)[1].split('private fun cancelPendingTextSend(', 1)[0]
        self.assertIn('publishChat(rowsChanged = false, scrollRequest =', send)
        self.assertIn('if (queued) ChatScrollRequest(++scrollSerial) else chatState.scrollRequest', send)
        self.assertNotIn('jumpToBottom()', send)
        rows = (CHAT / 'ChatMessageList.kt').read_text()
        for token in ('internal val ChatTurnSpacing = 26.dp', 'val pendingReplyGap =',
                      'lastUser.matchesKey(it.key) || lastUser.matchesKey(it.messageId)',
                      'composerBottomInset + tailClearance + pendingReplyGap',
                      'Arrangement.spacedBy(ChatTurnSpacing)',
                      'initialPositionPending || currentEntrance?.request?.claimed == false',
                      'followBottom && listState.canScrollForward -> "tail_not_aligned"',
                      'item.offset + item.size > visibleBottom - currentFollowClearancePx + 1 -> "row_below_clearance"',
                      'entrance.updatePlacement(listState, positioned)'):
            self.assertIn(token, rows)
        motion = (CHAT / 'UserMessageEntrance.kt').read_text()
        self.assertIn('else if (placementOwner === owner)', motion)
        after_ime = motion.split('withTimeoutOrNull(240)', 1)[1]
        self.assertLess(after_ime.index('snapshotFlow { request.revisionReady && (!awaitPlacement || motion.positioned) }.first { it }'), after_ime.index('if (request.claim())'))

    def test_detached_partial_bubble_does_not_wait_for_bottom_clearance(self):
        rows = (CHAT / 'ChatMessageList.kt').read_text()
        placement = rows.split('fun entrancePlacement(entrance: UserMessageEntranceMotion): String {', 1)[1].split(
            'LaunchedEffect(userMessageEntrance, listState)', 1)[0]
        # The top of a queued message can be on screen while its bottom is under the composer.
        # An offscreen row must still wait, even when following is disabled.
        guards = [line.strip() for line in placement.splitlines() if '-> "' in line]
        self.assertEqual(guards[-4:], [
            'item.size <= 0 || item.offset >= visibleBottom || item.offset + item.size <= visibleTop(layout) -> "row_outside_viewport"',
            'followBottom && listState.canScrollForward -> "tail_not_aligned"',
            'followBottom && item.offset + item.size > visibleBottom - currentFollowClearancePx + 1 -> "row_below_clearance"',
            'else -> "ready"',
        ])

    def test_media_only_send_and_encoded_mapper_keys_cannot_stall_entrance(self):
        preview = (CHAT / 'ChatSubmissionPreview.kt').read_text()
        rows = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('val text = preview.text.orEmpty()', preview)
        self.assertNotIn('preview.text ?: return turns', preview)
        readiness = rows.split('fun entrancePlacement(entrance: UserMessageEntranceMotion): String {', 1)[1].split(
            'LaunchedEffect(userMessageEntrance, listState)', 1)[0]
        for token in ('currentTurns.getOrNull(item.index - currentHistoryPrefix) as? ChatTurnUi.User',
                      'row.matchesKey(entrance.request.key) || row.matchesKey(entrance.request.messageId)',
                      'item.key == row.listKey'):
            self.assertIn(token, readiness)
        self.assertNotIn('item.key == entrance.request.messageId', readiness)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/UserMessageMediaEntranceTest.kt').read_text()
        for token in ('ChatTurnMapper.map(', 'MessageBlock.Image(image)', 'MessageVideoUi(videoOwner, reference)',
                      'ChatSubmissionPreview(ticket.key)', 'ticket.messageId = durable.id',
                      'mapped media must not remain transparent', 'real thumbnail pixels must paint',
                      'advanceAnimationClock = false', 'message-video-play:1'):
            self.assertIn(token, device)

    def test_retained_chat_page_refreshes_only_ime_geometry_during_the_handoff(self):
        host = (CHAT / 'ChatPageHost.kt').read_text()
        self.assertIn('motionInsets: WindowInsets = WindowInsets.ime', host)
        self.assertIn('val imeBottom = motionInsets.getBottom(density)', host)
        self.assertIn('active && parentAuthorized && frame.imeBottom != imeBottom', host)
        self.assertIn('frame.imeBottom = imeBottom', host)
        self.assertLess(host.index('if (drawn) {'), host.index('val imeBottom ='))
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/UserMessageEntranceTest.kt').read_text()
        for oracle in ('testRetainedPagePaintKeepsFollowingImeUntilTheCandidateIsCommitted',
                       'testShortSendFirstPaintAndFastAcceptedReplyKeepTheFinalTailGap',
                       'testMultilineSendKeepsTheTailGapWhenAcceptanceArrivesAfterTheEntrance',
                       'testZeroDurationSendFromEarlierHistoryIsPlacedBeforeItsFirstPaint',
                       'testAnOldPageCannotRevokeTheNewPagesPlacement',
                       'cached paint must follow the same IME position, not just layout',
                       'the first visible frame must contain real bubble paint',
                       'accepted-preview', 'durable-history'):
            self.assertIn(oracle, device)

if __name__ == "__main__":
    unittest.main()
