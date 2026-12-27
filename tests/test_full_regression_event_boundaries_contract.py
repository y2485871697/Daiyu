"""检查 Android 回归用例中事件完成条件的源码。"""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'

class FullRegressionEventBoundariesContractTest(unittest.TestCase):
    def test_corrupt_history_fails_at_context_before_video_without_losing_draft_or_rows(self):
        controller = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ChatController.kt').read_text()
        send = controller.split('val preparedContext = try {', 1)[1]
        self.assertLess(send.index('coordinator.prepare(frozen)'),
                        send.index('checkNotNull(preparedContext.physicalHistory)'))
        case = (ANDROID / 'ControllerLifecycleTest.kt').read_text().split(
            'fun testCredentialHistoryAndTransactionFailuresPreserveDraftWithoutModelOpen()', 1)[1].split('    fun ', 1)[0]
        for token in ('assertEquals("上下文或摘要准备失败",f.controller.problem)',
                      'assertEquals("history read failure",f.db.conversations().single().draft)',
                      'assertEquals("keep composer",f.db.draft())', 'assertNull(f.controller.active)',
                      'assertEquals(1,f.calls.get())',
                      'SELECT blocks FROM messages WHERE conversation_id=?', 'arrayOf(c.id.value)',
                      'assertEquals(2,rows.count)', 'assertEquals("not-json",rows.getString(0))'):
            self.assertIn(token, case)
        self.assertNotIn('assertEquals("原视频来源无法确认",f.controller.problem)', case)

    def test_catalog_units_and_tone_geometry_wait_for_native_window_readiness(self):
        catalog = (ANDROID / 'LocalCatalogModelsActivityTest.kt').read_text()
        units = catalog.split('fun testContextUnitsPersistExactMillionTokensAndReopenInM()', 1)[1].split('    fun ', 1)[0]
        picker = catalog.split('private fun selectContextUnit(', 1)[1].split('\n    fun ', 1)[0]
        cursor = 0
        for step in ('val unit = node("catalog-model-context-unit")', 'awaitDialogTouchReady(unit)',
                     'assertTextEquals(from).performClick()', 'awaitUniqueTag("chat-selection-sheet")',
                     'awaitDialogTouchReady(node("chat-selection-sheet"))',
                     'hasText(label) and hasAnyAncestor(hasTestTag("chat-selection-sheet"))',
                     'option(from).assertIsSelected()', 'option(to).assertIsNotSelected()',
                     'scrollToVisible().assertIsDisplayed().performClick()',
                     'node("chat-selection-sheet").assertDoesNotExist()', 'awaitNodeWindowFocus(unit)',
                     'unit.assertTextEquals(to)'):
            cursor = picker.index(step, cursor) + len(step)
        saved = units.index('awaitControl("million-token window saved")')
        self.assertLess(units.index('ui.mainClock.advanceTimeByFrame()'), saved)
        self.assertLess(units.index('ui.onAllNodesWithTag("catalog-model-editor").fetchSemanticsNodes().isEmpty()'), saved)
        self.assertIn('node("settings-field:上下文窗口").assertEditableText("1.5")', units)
        self.assertIn('node("dialog-confirm").assertIsEnabled().performClick()', units)

        self.assertLess(units.index('selectContextUnit("K", "M")'), saved)
        self.assertLess(saved, units.index('selectContextUnit("M", "K")'))
        for token in ('contextWindowOverride == 1500000', 'assertEditableText("1500")',
                      'assertEquals(settings, fixture.settings.load())', 'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, units)
        tone = (ANDROID / 'PickerEmptyStateActivityTest.kt').read_text().split(
            'fun testToneEmptyAndSearchFeedbackShareTheRemainingRegion()', 1)[1].split('    fun ', 1)[0]
        self.assertLess(tone.index('awaitDialogTouchReady(searchNode)'), tone.index('val search ='))
        for token in ('assertEquals(search.top, filteredSearch.top, 0f)',
                      'assertEquals(region.bottom, filteredRegion.bottom, 0f)',
                      'assertCentered("没有找到匹配的音色", "voice-tone-content")'):
            self.assertIn(token, tone)

    def test_follow_window_fixture_respects_system_bar_without_relaxing_pixel_oracles(self):
        source = (ANDROID / 'ui/screens/chat/conversation/ChatStreamingOcclusionTest.kt').read_text()
        case = source.split('fun testFollowingDocumentWindowReachesSafeBottomWithoutMovingBody()', 1)[1].split('    fun ', 1)[0]
        self.assertIn('Box(Modifier.safeDrawingPadding())', case)
        for token in ('height = with(d) { 360.dp.roundToPx() }', '60.dp.roundToPx()', '11.dp.roundToPx()',
                      'for (y in listOf(1, edge - 2))', 'pixels[x, edge + 2]',
                      '0f, color.green, .01f', '0f, color.blue, .01f',
                      'Moving the clip must not move the document'):
            self.assertIn(token, case)

    def test_background_haptics_retains_state_evidence_within_existing_row_budget(self):
        source = (ANDROID / 'ProductionBodyHapticsTest.kt').read_text()
        case = source.split('fun testReplyCompletedInBackgroundResumesPaintTicksWithoutReopeningTheModel()', 1)[1].split('    fun ', 1)[0]
        for token in ('"reply_text_draw" -> draws', '"reply_presentation", "reply_reveal_source", "reply_body_state" -> states',
                      '"background_reply_handoff", "reply_drain_frame", "reply_pending_leaf" -> handoffs',
                      'if (trace.size == (if (trace === handoffs) 32 else 48)) trace.removeFirst()',
                      '(states + handoffs + draws).joinToString',
                      'HapticTrace.observe', 'hapticObservation.close()',
                      'times.size >= beforeResume + 2', '1, fixture.opens.get()',
                      'assertEquals("Settled history remains silent", settled, times.size)'):
            self.assertIn(token, case)
        self.assertNotIn('if (trace.size == 160)', case)

    def test_background_preserves_reply_admission_until_route_ownership_changes(self):
        chat = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        self.assertNotIn('admissionWasVisible', chat)
        self.assertNotIn('if (receipt.hidden) replyPlayback?.control?.finish()', chat)
        screen = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatScreen.kt').read_text()
        self.assertIn('if (reply?.reasoningStopped == true) presentation.stopAtVisible()', screen)
        self.assertIn('rows.any { it.listKey == previousKey }) presentation.finish()', screen)
        self.assertIn('readBackgroundReply = suppliedActions.readBackgroundReply', screen)
        self.assertIn('onBackgroundTextAdvance = suppliedActions.onBackgroundTextAdvance', screen)
        case = (ANDROID / 'ProductionBodyHapticsTest.kt').read_text().split(
            'fun testReplyCompletedInBackgroundResumesPaintTicksWithoutReopeningTheModel()', 1)[1].split('    fun ', 1)[0]
        for token in ('original.moveTaskToBack(true)', 'Lifecycle.State.CREATED',
                      'assertEquals("Background completion must not deliver paint ticks", backgroundTicks, times.size)',
                      'ui.waitUntil(10_000) {\n                ui.mainClock.advanceTimeByFrame()\n                times.size >= beforeResume + 2\n            }'):
            self.assertIn(token, case)

    def test_paint_resume_fixture_excludes_opted_in_network_haptics(self):
        case = (ANDROID / 'ProductionBodyHapticsTest.kt').read_text().split(
            'fun testReplyCompletedInBackgroundResumesPaintTicksWithoutReopeningTheModel()', 1)[1].split('    fun ', 1)[0]
        setting = 'assertTrue(store.write(store.read().copy(background = false)))'
        self.assertLess(case.index(setting), case.index('val session = fixture.session'))
        for token in ('assertFalse(store.read().backgroundOn)', 'assertTrue(store.read().generationOn)',
                      'original.moveTaskToBack(true)', 'Lifecycle.State.CREATED',
                      'assertEquals("Background completion must not deliver paint ticks", backgroundTicks, times.size)',
                      'ui.waitUntil(10_000) {\n                ui.mainClock.advanceTimeByFrame()\n                times.size >= beforeResume + 2\n            }',
                      '1, fixture.opens.get()', 'assertEquals("Settled history remains silent", settled, times.size)'):
            self.assertIn(token, case)
        engine_tests = (ROOT / 'core-domain/src/test/kotlin/app/daiyu/android/domain/haptics/HapticEngineTest.kt').read_text()
        self.assertIn('fun visibleThinkingNeverScansNetworkTextAndCannotReplayItInBackground()', engine_tests)
        self.assertIn('fun backgroundSwitchDoesNotBlockHiddenForegroundAndDoesBlockStoppedApp()', engine_tests)

    def test_background_resume_drives_pending_paint_without_waiting_for_global_idle(self):
        case = (ANDROID / 'ProductionBodyHapticsTest.kt').read_text().split(
            'fun testReplyCompletedInBackgroundResumesPaintTicksWithoutReopeningTheModel()', 1)[1].split('    fun ', 1)[0]
        self.assertLess(case.index('val originalAutoAdvance = ui.mainClock.autoAdvance'), case.index('try {'))
        self.assertLess(case.index('ui.mainClock.autoAdvance = false'), case.index('instrumentation.targetContext.startActivity'))
        for deadline, condition in ((5_000, 'original.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED'),
                                    (10_000, 'times.size >= beforeResume + 2')):
            self.assertIn(f'ui.waitUntil({deadline:,}) {{'.replace(',', '_') +
                          '\n                ui.mainClock.advanceTimeByFrame()\n                ' + condition, case)
        drain = case.split('assertEquals("Resuming reveal must not open another request", 1, fixture.opens.get())', 1)[1]
        self.assertLess(drain.index('ui.mainClock.autoAdvance = originalAutoAdvance'), drain.index('ui.waitUntil(20_000)'))
        self.assertIn('ui.onAllNodesWithTag("chat-send").fetchSemanticsNodes().size == 1', drain)
        cleanup = case.rsplit('finally {', 1)[1]
        self.assertIn('ui.mainClock.autoAdvance = originalAutoAdvance', cleanup)
        self.assertIn('observation.close()', cleanup)
        self.assertIn('hapticObservation.close()', cleanup)
        self.assertNotIn('Thread.sleep', case)

    def test_ink_integral_roundoff_does_not_admit_ghost_glyphs(self):
        chat = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
        source = (chat / 'MarkdownInk.kt').read_text()
        step = source.split('private fun step(', 1)[1].split('internal val LocalMarkdownInk', 1)[0]
        for token in ('seconds.coerceIn(0.0, .05)', 'coerceIn(36.0, 240.0)',
                      'kotlin.math.round(cursor)', 'Math.ulp(cursor) * 4'):
            self.assertIn(token, step)
        tests = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownRevealTest.kt').read_text()
        case = tests.split('fun integralInkFramesDoNotAdmitAFloatingPointGhostGlyph()', 1)[1].split('    @Test', 1)[0]
        for token in ('repeat(50)', 'assertEquals(192.0, ink.position, 0.0)',
                      'assertEquals(192, ink.layoutEnd', 'assertEquals(192.24, ink.position',
                      'assertEquals(193, ink.layoutEnd'):
            self.assertIn(token, case)

    def test_terminal_pixel_fixture_keeps_duration_resume_and_strict_oracle(self):
        source = (ANDROID / 'ui/screens/chat/conversation/ChatStreamingOcclusionTest.kt').read_text()
        plain = source.split('fun testTerminalPacedTextKeepsItsActualPaintedEndNearComposer()', 1)[1].split('    fun ', 1)[0]
        self.assertIn('.repeat(40)', plain)
        tool = source.split('private fun verifyTerminalPacedToolAnswer(', 1)[1].split('private fun verifyTerminalPacedText(', 1)[0]
        self.assertIn('"$full\\n\\n$full"', tool)
        tail = source.split('private fun verifyTerminalPacedText(', 1)[1]
        for token in ('pendingFrames > 120 && growthFrames > 120', 'prefix != expectedFull',
                      'typingPending()', 'mismatches.size < 32', 'saveDiagnostic(referenceImage,',
                      '0, differences)', 'gapProblems.isEmpty()', 'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, tail)

    def test_active_drain_fences_both_samples_without_raising_the_speed_cap(self):
        source = (ANDROID / 'ui/screens/chat/conversation/ReasoningWorkflowTest.kt').read_text()
        drain = source.split('private fun awaitActiveDrain(', 1)[1].split('private fun assertDisclosure', 1)[0]
        self.assertLess(drain.index('ui.waitForIdle()'), drain.index('var previous = shown()'))
        ink = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownInk.kt').read_text()
        clock = ink.split('LaunchedEffect(ink, admission, busy, paused)', 1)[1].split('return ink', 1)[0]
        self.assertIn('ink.advance(currentText, currentBounds, admission.value, (now - before) / 1e9)', clock)
        self.assertIn('before = now', clock)
        self.assertNotIn('snapshotFlow', clock)
        self.assertNotIn('reanchoring', clock)
        unit = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownAdmissionCompositionTest.kt').read_text()
        for token in ('blockedInkFramesNeverBecomeCatchupTimeAfterPaint', 'listOf(1, 2, 3, 60)',
                      '3.84, cursor.position - before', 'Frames without a new draw cannot spend ink'):
            self.assertIn(token, unit)

        frame = drain.split('val previousTime = ui.mainClock.currentTime', 1)[1]
        self.assertLess(frame.index('ui.waitForIdle()'), frame.index('awaitNativeWindowDraw'))
        for token in ('frameSeconds * 240.0', 'current.length - previous.length !in 0..maxGlyphs',
                      'throw AssertionError', 'take(65_536)', 'currentFeedback - previousFeedback in 0..maxFeedback'):
            self.assertIn(token, frame)
        self.assertNotIn('Thread.sleep', drain)
        self.assertNotIn('maxGlyphs * 2', drain)

    def test_editor_long_press_waits_for_visible_ime_before_original_back(self):
        case = (ANDROID / 'ConversationWorkspaceActivityTest.kt').read_text().split(
            'fun testEditorUpwardDragOpensButLongPressAndVoiceKeepTheirGestures()', 1)[1].split('    fun ', 1)[0]
        shown = 'awaitImeFrame(node("chat-draft"), true)'
        back = 'instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)'
        hidden = 'awaitImeFrame(node("chat-draft"), false)'
        self.assertLess(case.index('node("chat-draft").performTouchInput { longClick() }'), case.index(shown))
        self.assertLess(case.index(shown), case.index(back))
        self.assertLess(case.index(back), case.index(hidden))
        self.assertLess(case.index(hidden), case.index('node("chat-voice").performTouchInput { longClick() }'))
        for token in ('node("chat-draft").assertIsFocused()', 'awaitHostWindowFocus(activity)',
                      'down(center); moveBy(Offset(0f, -px(64))); advanceEventTime(80)',
                      'assertEquals(0, opens)', 'node("chat-draft").performTouchInput { up() }',
                      'awaitUniqueTag("chat-voice-mode-menu")',
                      'assertEquals(1, opens); assertEquals(1, voiceLongPresses)'):
            self.assertIn(token, case)

    def test_terminal_mode_waits_for_async_output_without_changing_exact_oracles(self):
        case = (ANDROID / 'terminal/TerminalScreenTest.kt').read_text().split(
            'fun testModeMovesToolbarAndDoesNotChangeDraftOutputOrLifecycle()', 1)[1].split('    fun test', 1)[0]
        self.assertEqual(3, case.count('assertRetainedOutputReady()'))
        for token in ('ui.waitUntil(5_000)', 'ui.mainClock.advanceTimeByFrame()',
                      'hasTestTag("terminal-output") and hasText("retained output")',
                      '.assertTextEquals("retained output")', '.assertTextEquals("draft not sent")',
                      'toolbar.top >= output.bottom', 'rawToolbar.bottom <= raw.top',
                      'assertEquals(0, closes); assertTrue(sent.isEmpty())'):
            self.assertIn(token, case)

    def test_mcp_cancel_and_back_observe_form_removal_before_unsaved_oracles(self):
        case = (ANDROID / 'McpSettingsScreenTest.kt').read_text().split(
            'fun testEmptyCardAndBothAddEntrypointsKeepHorizontalThemedActionsWithoutSaving()', 1)[1].split('    fun test', 1)[0]
        action = 'else mainThread { activity.onBackPressedDispatcher.onBackPressed() }'
        removed = 'ui.waitUntil(5_000) { ui.onAllNodesWithTag("mcp-settings-form").fetchSemanticsNodes().isEmpty() }'
        self.assertLess(case.index(action), case.index(removed))
        self.assertLess(case.index(removed), case.index('node("mcp-settings-form").assertDoesNotExist()'))
        for token in ('cancel.scrollToVisible().performClick()', 'for (dark in listOf(false, true))',
                      'left.right <= right.left', 'left.width - right.width', 'left.height - right.height',
                      'captureScreenNode(save).toPixelMap()', 'assertTrue(store.snapshot().servers.isEmpty())',
                      'assertTrue(McpSettingsStore(context) { key }.snapshot().servers.isEmpty())',
                      'assertTrue(owner.current())', 'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, case)

    def test_model_search_fixture_registers_catalog_before_activity_launch(self):
        source = (ANDROID / 'ResponsesSearchSettingsActivityTest.kt').read_text()
        fixture = source.split('override fun createFixture()', 1)[1].split('private fun awaitLocalCatalogReady()', 1)[0]
        self.assertIn('RunControlFixture(instrumentation.targetContext,', fixture)
        self.assertIn('initialSettings = app.daiyu.android.storage.ModelSettings(', fixture)
        self.assertIn('"https://api.openai.com/v1", "gpt-4o-search-preview"', fixture)
        self.assertIn('it.settings.modelCatalogSnapshot()', fixture)
        for token in ('loadForRun().requestOptions.openAiWebSearchEnabled',
                      'assertFalse(fixture.settings.load().requestOptions.openAiWebSearchEnabled)',
                      'assertDraft("search settings unsent")'):
            self.assertIn(token, source)

    def test_oauth_success_checks_the_complete_label_and_registration_boundary(self):
        source = (ANDROID / 'ProviderOAuthCreationActivityTest.kt').read_text()
        self.assertIn('.assertTextEquals("重新登录 OpenAI")', source)
        self.assertIn('awaitLoginButton("重新登录 OpenAI", hits)', source)
        self.assertIn('assertEquals(before, fixture.controller.providers.snapshot())', source)

    def test_long_press_releases_the_same_chat_root_without_losing_pointer_oracle(self):
        source = (ANDROID / 'RunControlActivityTest.kt').read_text()
        test = source.split('fun testOtherConversationCannotControlOwnerAndLongClickStopsWithoutPause()', 1)[1].split('fun testGestureOwnerCannotRetargetNextRunBeforeRelease()', 1)[0]
        self.assertIn('isRoot() and hasAnyDescendant(hasTestTag("chat-draft"))', test)
        self.assertIn('performTouchInput { down(center) }', test)
        self.assertIn('root.performTouchInput { up() }', test)
        self.assertIn('session.cancelled.await(5, TimeUnit.SECONDS)', test)
        self.assertIn('assertEquals(RunStatus.STOPPED, saved.status)', test)

    def test_video_result_waits_for_exactly_one_picker_launch(self):
        source = (ANDROID / 'ui/screens/chat/attachments/VideoAttachmentsUiTest.kt').read_text()
        test = source.split('fun testCompactComposerBlockedVideoNeverSendsCaptionAndSingleClickFreezesText()', 1)[1].split('private fun pick(', 1)[0]
        self.assertIn('ui.waitUntil(5_000)', test)
        self.assertIn('node("video_attachments_confirmation").assertDoesNotExist()', test)
        self.assertLess(test.index('picker.launches.size == 1'), test.index('picker.result(picker.launches.single())'))
        self.assertIn('ui.mainClock.advanceTimeByFrame()', test)
        self.assertIn('assertEquals("first exact text", handed?.text)', test)
        self.assertIn('assertEquals("first exact text", frozenEditor?.text)', test)

    def test_first_text_video_menu_advances_compose_before_native_picker_waits(self):
        source = (ANDROID / 'TextSendActivityTest.kt').read_text()
        test = source.split('fun testFirstTextAcceptanceKeepsVideoMenuLiveAcrossRealPickerCancellation()', 1)[1].split('fun testCommittedReceiptKeepsPreparingControlUntilUiConsumesIt()', 1)[0]
        launch = 'ui.waitUntil(5_000) { launches.get() == index + 1 }'
        leave = 'awaitControl("actual picker pauses or stops the chat Activity") {'
        self.assertLess(test.index('node("chat-attachment:ATTACH_VIDEO")'), test.index(launch))
        self.assertLess(test.index(launch), test.index(leave))
        waiting = test.split(leave, 1)[1].split('}', 1)[0]
        self.assertIn('!activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)', waiting)
        self.assertNotIn('Lifecycle.State.STARTED', waiting)
        back = 'instrumentation.uiAutomation.performGlobalAction('
        focus = 'awaitHomeWindowSettled()'
        self.assertLess(test.index(leave), test.index(focus))
        self.assertLess(test.index(focus), test.index(back))
        self.assertLess(test.index(back), test.index('awaitControl("actual picker returns to the same chat")'))
        self.assertEqual(2, test.count(back))
        self.assertEqual(2, test.count('AccessibilityService.GLOBAL_ACTION_BACK'))
        self.assertNotIn('sendKeyDownUpSync', test)
        self.assertNotIn('awaitControl("video GET_CONTENT launch")', test)
        for token in ('return null', 'repeat(2)', 'getVideoPickEntry',
                      'assertEquals(2, launches.get())', 'assertDraft(caption)'):
            self.assertIn(token, test)

    def test_ordinary_gui_fallback_observes_real_model_entry(self):
        source = (ANDROID / 'GuiMainActivityTest.kt').read_text()
        test = source.split('fun testInvalidFullParametersNeverReserveOrSaveAndOrdinarySendRemainsOrdinary()', 1)[1].split('fun testDisabledServiceRejects', 1)[0]
        for token in ('assertTrue(it())', 'ordinary.entered.count == 0L && fixture.opens.get() == 1',
                      'awaitTextSendResult(activity)', 'assertNull(fixture.controller.guiEntry())',
                      'assertTrue(fixture.database.conversations().isEmpty())'):
            self.assertIn(token, test)

    def test_timeline_samples_each_actual_line_without_relaxing_pixel_geometry(self):
        source = (ANDROID / 'ui/screens/chat/conversation/ChatTimelineDividerTest.kt').read_text()
        for token in ('minOf(maxWidth, 360.dp)', 'Modifier.fillMaxWidth().statusBarsPadding()', 'listOf("left", "right")',
                      'timeline-line-$side:contrast', 'lineBounds.center.x - rowBounds.left',
                      '.5.dp.roundToPx()', 'stripe.size', 'stripe.any { distance(it, expected) < .035f }',
                      'distance(previous, background) + .04f'):
            self.assertIn(token, source)
        self.assertNotIn('pixels.width - 1 - inset', source)

    def test_collaboration_reference_and_subject_share_native_ime_hidden_viewport(self):
        source = (ANDROID / 'CollaborationEmptyStateTest.kt').read_text()
        reference = source.split('private fun assistantHeight(', 1)[1].split('private fun rawBounds(', 1)[0]
        subject = source.split('private fun assertSpaciousWithBottomFooter(', 1)[1].split('private fun assertPrimaryFooterWithoutCross(', 1)[0]
        for body in (reference, subject):
            for token in ('awaitNodeWindowFocus(', 'dismissIme(view)', 'visible = false',
                          'awaitStableWindowFrame(view)', 'viewport(view)'):
                self.assertIn(token, body)
        self.assertIn('return bounds.height', reference)
        self.assertIn('assistantViewport = window', reference)
        self.assertIn('assistantViewport, window)', subject)
        self.assertIn('expectedHeight, surface.height, 2f', subject)
        self.assertIn('16f * density, surface.bottom - footer.bottom, 1.5f', subject)
        self.assertIn('assertEquals(before, prefs.all)', source)
        self.assertNotIn('return 520', reference)
        self.assertNotIn('return 368', reference)

    def test_voice_local_rename_waits_for_dialog_exit_and_native_page_before_reveal(self):
        source = (ANDROID / 'VoiceQuotaSelectionActivityTest.kt').read_text()
        test = source.split('fun testLegacyPendingNameCanBeRenamedLocallyWithoutCredentialsOrRequests()', 1)[1].split('    fun ', 1)[0]
        ordered = ('ui.onNodeWithText("保存名称").scrollToVisible().assertIsEnabled().performClick()',
                   'resources.voices.state.value.any { it.id == "S_available" && it.name == "少女" }',
                   'ui.onAllNodesWithTag("settings-field:声音名称").fetchSemanticsNodes().isEmpty()',
                   'awaitNodeTouchReady(node("page:豆包语音"))',
                   'reveal("voice-menu:S_available", "豆包语音")',
                   'ui.onNode(hasText("少女") and isSelectable()).assertIsDisplayed()')
        positions = [test.index(token) for token in ordered]
        self.assertEqual(sorted(positions), positions)
        for token in ('assertEquals(0, requests.get())', 'assertEquals(0, plays.get())',
                      'assertEquals(0, fixture.opens.get())', 'assertEquals(2, voice.status)',
                      'assertFalse(voice.uncertain)', 'error("No request on restart")',
                      'restarted.load(); assertEquals("少女", restarted.state.value.single { it.id == "S_available" }.name)',
                      'assertEquals(beforePreferences,'):
            self.assertIn(token, test)
        for forbidden in ('Thread.sleep', 'SystemClock.sleep', 'runCatching', 'catch ('):
            self.assertNotIn(forbidden, test)

if __name__ == '__main__':
    unittest.main()
