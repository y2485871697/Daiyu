"""Keep candidate fixtures aligned with the live controls and persistence boundaries."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'
MAIN = ROOT / 'app/src/main/kotlin/app/daiyu/android'


class CandidateCurrentFixtureContractTests(unittest.TestCase):
    def test_terminal_clearance_release_survives_its_own_layout_disposal(self):
        source = (MAIN / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        viewport = source.split('if (turn is ChatTurnUi.Assistant && viewportState != null)', 1)[1].split('else Column(turnModifier)', 1)[0]
        self.assertIn('val revision = viewportState.receipt.revision', viewport)
        self.assertIn('var releasedClearanceTurn by remember(viewportState) {', viewport)
        self.assertIn('mutableStateOf<ChatTurnUi.Assistant?>(null, revision)', viewport)
        self.assertIn('terminalRevealSettled && !revision.equivalent(releasedClearanceTurn, turn)', viewport)
        self.assertIn('turn.status != RunStatus.RUNNING && revealSettled(turn)', viewport)
        self.assertIn('releasedClearanceTurn = turn', viewport)
        self.assertIn('turn.status == RunStatus.RUNNING || !revision.equivalent(releasedClearanceTurn, turn)', viewport)
        preserve = viewport.split('preserveTextClearance =', 1)[1].split('documentFollow =', 1)[0]
        self.assertNotIn('revealSettled(', preserve)

    def test_first_node_grows_but_an_arrived_connector_releases_the_full_row(self):
        source = (MAIN / 'ui/screens/chat/conversation/WorkflowTimelineLayout.kt').read_text()
        self.assertIn('line?.incoming != null && entrance?.arrived == true', source)
        self.assertIn('(entrance?.progress?.value ?: 0f).coerceIn(0f, 1f)', source)
        device = (DEVICE / 'ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        self.assertIn('val visualScope = WorkflowVisualScope(baseline)', device)
        self.assertIn('LocalWorkflowVisualScope provides visualScope', device)
        self.assertIn('displayed.length < reasoning.text.length && reasoning.text.startsWith(displayed)', device)
        unit = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/AssistantWorkflowCompositionTest.kt').read_text()
        for token in ('firstWorkflowNodeReservesInkWithItsOwnEntrance',
                      'connectedWorkflowNodeReservesCompleteInkAsSoonAsItsEntranceArrives',
                      'entrance.progress.snapTo(.5f)', 'assertEquals(94, layout.extent(200, 12, 17f, 27f))',
                      'WorkflowLineMotion(incoming = WorkflowLinePart(incoming, 0, 1))',
                      'assertEquals(17, layout.extent(200, 12, 17f, 27f))'):
            self.assertIn(token, unit)

    def test_physical_editor_inset_can_correct_a_still_animating_disclosure(self):
        source = (MAIN / 'ui/screens/chat/conversation/WorkflowDisclosureMotion.kt').read_text()
        self.assertIn('anchoredSafeBottom = viewport.bounds()?.bottom', source)
        self.assertIn('!refreshGeometry && !safeBottomChanged', source)
        self.assertIn('!animationIdle', source)
        self.assertIn('!(anchorRequester ?: this).animationIdle && safe.bottom == anchoredSafeBottom', source)
        self.assertIn('workflowDisclosureCardClearance(turnClearance, cardBottom, safe.bottom)', source)

    def test_native_search_fixture_has_a_supported_model_before_controller_creation(self):
        fixture = (DEVICE / 'RunControlFixture.kt').read_text()
        self.assertLess(fixture.index('settings.save(initialSettings)'), fixture.index('controller=ChatController('))
        search = (DEVICE / 'ResponsesSearchSettingsActivityTest.kt').read_text()
        for token in ('initialSettings = app.daiyu.android.storage.ModelSettings(',
                      '"https://api.openai.com/v1", "gpt-4o-search-preview"',
                      'awaitModelSearchEditorClosed()', 'assertEquals(0, fixture.opens.get())',
                      'assertEquals(before.endpoint, fixture.settings.load().endpoint)'):
            self.assertIn(token, search)

    def test_preparation_callbacks_bind_by_name_after_initial_settings_was_added(self):
        for name in ('ChatSubmissionActivityTest.kt', 'ControllerBrowserSendTest.kt',
                     'ControllerTerminalSendTest.kt', 'TextSendActivityTest.kt', 'TextSendTicketTest.kt'):
            with self.subTest(source=name):
                self.assertIn('beforeModel = {', (DEVICE / name).read_text())
        job = (DEVICE / 'ControllerTerminalJobSendTest.kt').read_text()
        self.assertIn('RunControlFixture(instrumentation.targetContext)', job)
        self.assertNotIn('RunControlFixture(instrumentation.targetContext) {}', job)
        fixture = (DEVICE / 'RunControlFixture.kt').read_text()
        self.assertIn('initialSettings: ModelSettings = ModelSettings(', fixture)
        self.assertIn('beforeModel()', fixture)

    def test_all_checks_compile_device_sources_without_building_apks(self):
        workflow = (ROOT / '.github/workflows/build.yml').read_text()
        step = workflow.split('      - name: 全量设备测试源码预检（不打包、不启动模拟器）', 1)[1].split('      - name:', 1)[0]
        for token in ("inputs.check_scope == 'all'", "inputs.check_scope == 'unit'",
                      './gradlew.bat', './gradlew', ':app:compileDebugAndroidTestKotlin',
                      '-I scripts/cooperation/checks_only.init.gradle'):
            self.assertIn(token, step)
        for forbidden in (':app:assemble', ':app:package', ':app:install', ':app:connected'):
            self.assertNotIn(forbidden, step)

    def test_retained_cache_choice_does_not_call_a_detached_haptic_modifier(self):
        source = (MAIN / 'ui/screens/settings/ProviderSettingsComponents.kt').read_text()
        for token in ('val select: () -> Unit =', 'visit == menuVisit && expanded && currentEnabled',
                      'lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)',
                      'this[RetainedProviderChoice] = select', 'onClick = select'):
            self.assertIn(token, source)
        device = (DEVICE / 'RequestBodyFieldsActivityTest.kt').read_text()
        body = device.split('fun testPausedCacheChoiceCannotChangeTheDraftOrSaveAfterReopening()', 1)[1]
        self.assertIn('.config[app.daiyu.android.ui.screens.settings.RetainedProviderChoice]', body)
        self.assertNotIn('.config[SemanticsActions.OnClick].action', body)
        for token in ('realPauseResume(activity, atPause =', 'assertEquals(initial, draft)',
                      'assertNull(saved); assertEquals(0, saveCount)',
                      'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, body)

    def test_preset_commits_preserve_neighbors_not_the_old_target_snapshot(self):
        source = (DEVICE / 'SubAgentSettingsProfileSheetTest.kt').read_text()
        for method, expected in (
            ('testSettingsMenuDeleteCancelPreservesAllAndConfirmRemovesOnlyTarget', 'before.copy(profiles = listOf(neighbor))'),
            ('testSettingsRenameCancelThenConfirmPersistsOnlyTheSelectedProfile', 'expected'),
            ('testSettingsAddAndDirectEditsPersistOnlyTheSelectedPresetInDarkTheme', 'expected'),
        ):
            body = source.split('fun ' + method + '()', 1)[1].split('\n    fun ', 1)[0]
            self.assertIn('if (it.id == owner.value) it.copy(config = ' + expected + '.group()) else it', body)
            self.assertIn('assertEquals(otherBefore, repository.snapshot(otherOwner))', body)
            self.assertIn('assertEquals(conversationBefore, repository.snapshot(conversation))', body)
        self.assertIn('SemanticsProperties.Selected', source)

    def test_skill_removal_targets_the_shared_native_delete_confirmation(self):
        source = (DEVICE / 'SkillInstallScreenTest.kt').read_text()
        self.assertIn('ready("dialog-confirm")', source)
        self.assertNotIn('"skills-confirm-remove"', source)
        dialog = (MAIN / 'ui/components/DaiyuDeleteConfirmDialog.kt').read_text()
        self.assertIn('testTag("dialog-confirm").then(confirmModifier)', dialog)
        production = (MAIN / 'ui/screens/settings/SkillManagementScreen.kt').read_text()
        self.assertIn('confirmModifier = Modifier.testTag("skills-confirm-remove")', production)
        self.assertIn('config[RetainedSkillRemovalCancel]', source)
        self.assertIn('mainThread { oldCancel() }', source)
        self.assertIn('assertTrue(skills.user.list().isEmpty())', source)

    def test_cas_checks_the_current_complete_schema_without_changing_cas_behavior(self):
        source = (DEVICE / 'assistants/AssistantProfileCasDatabaseTest.kt').read_text()
        self.assertIn('"enabled_skill_ids", "position", "auto_memory_write_enabled"', source)
        self.assertNotIn('assertEquals(9,', source)
        for token in ('stale { first.compareAndSet(original,', 'stale { first.compareAndSet(saved,',
                      'assertNull(restored.read(original.id))', 'assertEquals(1, winners.get())'):
            self.assertIn(token, source)

    def test_terminal_reasoning_feedback_includes_its_first_presentation_only(self):
        source = (MAIN / 'ui/screens/chat/conversation/ReportedReasoningCard.kt').read_text()
        for token in ('(displayThinking || display.firstPresentation)',
                      'observedLive || display.firstPresentation, display.waitingForReveal, manualExpansion',
                      '!paused && !stopped && parentExpanded && !manuallyCollapsed'):
            self.assertIn(token, source)
        source = (DEVICE / 'ui/screens/chat/conversation/ReportedReasoningTypingTest.kt').read_text()
        for token in ('LocalInspectionTables provides probe.inspectionTables',
                      'IdentityHashMap<CompositionData, Boolean>()', 'inspectionTables.toList()',
                      'baseline-await-committed-drawn'):
            self.assertIn(token, source)

    def test_resumed_suffixes_drain_with_real_frames_and_keep_original_bounds(self):
        for path, budget, final in (
            ('RunControlActivityTest.kt', '400 * 4 + 24', '400, resumed'),
            ('ui/screens/chat/conversation/ChatResumeScrollTest.kt',
             '(text.length + suffix.length) * 4 + 24', 'text.length + suffix.length, painted'),
        ):
            source = (DEVICE / path).read_text()
            self.assertIn('for (frame in 0 until ' + budget + ')', source)
            self.assertIn('awaitNativeWindowDraw(', source)
            self.assertIn(final, source)
        run = (DEVICE / 'RunControlActivityTest.kt').read_text()
        self.assertIn('shown in resumed..400', run)
        resume = (DEVICE / 'ui/screens/chat/conversation/ChatResumeScrollTest.kt').read_text()
        self.assertIn('next in painted..(text.length + suffix.length)', resume)
        self.assertIn('row.positionInRoot.y + row.size.height - safeBottom', resume)
        self.assertIn('28f * activity.resources.displayMetrics.density', resume)
        self.assertIn('Growing history must remain scrollable to its new last line', resume)
        self.assertNotIn('performScrollToIndex(1,', resume)
        self.assertIn('assertTrue("Offscreen suffix must remain paced rather than jump to its end", sawIntermediate)', resume)

    def test_receipt_rows_reopen_the_current_outer_disclosure_before_each_final_status(self):
        source = (DEVICE / 'ToolReceiptPauseActivityTest.kt').read_text()
        section = source.split('for ((index, label) in listOf("成功", "失败").withIndex())', 1)[1]
        self.assertLess(section.index('val finalHeader'), section.index('ui.waitUntil(5_000)'))
        self.assertIn('StateDescription] == "已折叠"', section)
        self.assertIn('startsWith("$label ·")', section)
        for token in ('unexecuted = steps()[2]', 'WorkStepState.NOT_EXECUTED, unexecuted.state',
                      'assertTrue(unexecuted.awaitingDispatch)', 'assertFalse(unexecuted.isVisibleInWorkflow)',
                      '"tool-step-header:receipt-2").assertDoesNotExist()'):
            self.assertIn(token, section)
        self.assertIn('assertEquals(0, fixture.opens.get())', source)

    def test_history_body_returns_to_a_visible_row_before_its_first_live_prefix(self):
        source = (DEVICE / 'ui/screens/chat/conversation/StreamingScrollTest.kt').read_text()
        section = source.split('navigation = ChatScrollRequest(3)', 1)[1]
        self.assertLess(section.index('liveRow.isDisplayed()'), section.index('body = prefix'))
        self.assertIn('ticks.get() > 0', section)
        self.assertLess(section.index('captureScreenNode(liveRow)'), section.index('ticks.get() > 0'))
        self.assertIn('assertEquals("Scrolling before output is silent", 0, ticks.get())', source)
        self.assertIn('navigation = ChatScrollRequest(4, listKey = history.first().listKey, followBottom = false)', source)
        self.assertIn('navigation = ChatScrollRequest(5, listKey = tail.listKey, followBottom = false)', source)
        self.assertIn('ticks.get() >= beforeDetached + 3', section)
        self.assertIn('assertEquals("Returning must not vibrate for the offscreen prefix", completed, ticks.get())', section)
        self.assertIn('failure.addSuppressed(AssertionError(paintProbe.sample("history-body")))', section)

    def test_gui_navigation_starts_exactly_one_real_task_before_leaving_chat(self):
        source = (DEVICE / 'GuiSettingsActivityTest.kt').read_text()
        self.assertIn('import androidx.compose.ui.semantics.SemanticsActions', source)
        section = source.split('fun testEnteringGuiSettingsDoesNotPauseStopOrReplaceAnActiveRun()', 1)[1].split('fun testPublicSystemSettings', 1)[0]
        order = ('performSemanticsAction(SemanticsActions.OnClick)', 'click()',
                 'fixture.controller.textSendState()', 'awaitTextSendResult(activity)',
                 'ui.waitUntil(5_000) { session.entered.count == 0L }',
                 'val owner =', 'enterRetainedGuiSettings()')
        positions = [section.index(token) for token in order]
        self.assertEqual(sorted(positions), positions)
        self.assertEqual(1, section.count('performSemanticsAction('))
        for token in ('assertNull(fixture.controller.guiEntry())',
                      'assertEquals(owner.id, fixture.controller.active?.id)',
                      'assertFalse(fixture.controller.runState(owner)!!.pauseRequested)',
                      'assertEquals(1L, session.cancelled.count)', 'assertEquals(1, fixture.opens.get())',
                      'assertDraft("保留追加草稿")', 'finally { session.release.countDown() }'):
            self.assertIn(token, section)
        self.assertNotIn('session.entered.await(', section)

    def test_lazy_assistant_item_is_the_full_extent_not_a_cached_column_wrapper(self):
        source = (MAIN / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        container = source.split('internal fun StreamingTailContainer(', 1)[1].split('internal data class ChatListReadingPosition', 1)[0]
        self.assertIn('Layout(modifier = modifier.then(state)', container)
        self.assertRegex(container, r'val contentHeight = state.contentHeight\s+layout\(viewport\.width, contentHeight\)')
        row = source.split('val turnModifier = Modifier.testTag("chat-turn:${turn.id}")', 1)[1].split('tailCompressions.forEach', 1)[0]
        self.assertIn('if (turn is ChatTurnUi.Assistant && viewportState != null) {', row)
        self.assertIn('StreamingTailContainer(viewportState,', row)
        self.assertRegex(row, r'modifier = turnModifier,\s*rowStartVisible = \{\s*'
                              r'val layout = listState\.layoutInfo\s*'
                              r'layout\.visibleItemsInfo\.lastOrNull \{ it\.key == turn\.listKey \}\s*'
                              r'\?\.let \{ it\.offset >= visibleTop\(layout\) \} == true\s*\},\s*'
                              r'relayTopEdge = \{ relayTailTopEdge\(turn\.listKey, viewportState, it\) \}, '
                              r'content = turnContent\)\s*\} else Column\(turnModifier\)')
        self.assertIn('else Column(turnModifier) { turnContent() }', row)
        self.assertNotIn('Column(turnModifier) {\n', row)

    def test_retained_body_disposal_freezes_receipt_sampling_without_resetting_layout_pauses(self):
        source = (MAIN / 'ui/screens/chat/conversation/MarkdownTyping.kt').read_text()
        self.assertIn('if (retainedLane == null) motion.pause(it) else motion.detach(it)', source)
        model = (MAIN / 'ui/screens/chat/conversation/MarkdownReveal.kt').read_text()
        detached = model.split('fun detach(expected:', 1)[1].split('fun finish(', 1)[0]
        for token in ('target !== expected', 'pause(expected)', 'receiptPaused = true', 'receiptNanos = 0L'):
            self.assertIn(token, detached)
        unit = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownRevealTest.kt').read_text()
        self.assertIn('disposedLiveRowDoesNotSampleItsUnobservedOffscreenIntervalAsReceiptRate', unit)
        self.assertIn('assertEquals(remount(0L), remount(60_000_000_000L))', unit)
        self.assertIn('layoutPauseDoesNotResetRawReceiptIntervals', unit)

    def test_disclosure_anchor_flushes_a_new_inner_extent_before_sampling_the_physical_edge(self):
        source = (MAIN / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        binding = source.split('correctAnchor = { itemKey, remaining ->', 1)[1].split('            },', 1)[0]
        self.assertIn('correctDisclosureAnchor(listMotion, clearanceLayout, viewport, itemKey, remaining,', binding)
        self.assertIn('nestedStates[itemKey] === viewport && viewport?.migrating != true', binding)
        motion = (MAIN / 'ui/screens/chat/conversation/ChatAnchorMotion.kt').read_text()
        body = motion.split('fun correctDisclosureAnchor(', 1)[1]
        section, dispatch = body.split('val delta = remaining()', 1)
        self.assertIn('if (abs(delta) > .5f && stillOwned()) consumed = listMotion.dispatchRawDelta(delta)', dispatch)
        self.assertIn('finally {\n        clearanceLayout.correcting = false', dispatch)
        self.assertIn('measuredItem.size != viewport.contentHeight', section)
        self.assertLess(section.index('Snapshot.sendApplyNotifications()'), section.rindex('forceRemeasure()'))
        self.assertLess(section.index('viewport.remeasurement?.forceRemeasure()'),
                        section.rindex('clearanceLayout.remeasurement?.forceRemeasure()'))
        self.assertIn('listMotion.requestScrollToItem(listMotion.firstVisibleItemIndex, listMotion.firstVisibleItemScrollOffset)', section)
        self.assertLess(section.index('requestScrollToItem('), section.rindex('clearanceLayout.remeasurement?.forceRemeasure()'))
        self.assertEqual(3, section.count('forceRemeasure()'))

    def test_delete_cancel_is_language_independent_and_keeps_retained_callback_coverage(self):
        source = (DEVICE / 'SkillInstallScreenTest.kt').read_text()
        for name in ('testRemovalConfirmationCancelAndReopenPersistThroughRealScreen',
                     'testProductMenuDescriptionAndRetainedRemovalCancel'):
            section = source.split('fun ' + name + '()', 1)[1].split('\n    fun ', 1)[0]
            self.assertIn('node("dialog-cancel")', section)
            self.assertNotIn('onNodeWithText("取消")', section)
        self.assertIn('mainThread { oldCancel() }', source)

    def test_list_feedback_fixture_arms_live_output_but_not_completed_history(self):
        source = (DEVICE / 'ui/screens/chat/conversation/ReasoningWorkflowTest.kt').read_text()
        section = source.split('private fun verifyAnswerAdmission(', 1)[1].split('\n    fun ', 1)[0]
        self.assertIn('initiallyLive = !history', section)
        self.assertIn('SideEffect { playback.control.updateFeedback(displayed) }', section)
        self.assertIn('timeline = reconnects, replyPlayback = playback', section)
        self.assertIn('ReplyCharacterTicks.BURST * ReplyCharacterTicks.PERIOD', section)
        self.assertIn('No fabricated visible feedback between received chunks', section)
        self.assertIn('painted >= firstChunk.length', section)
        self.assertIn('paintSlots.sampleInk("body")', section)
        drain = source.split('private fun awaitActiveDrain(', 1)[1].split('\n    private fun ', 1)[0]
        self.assertIn('feedbackTime - previousFeedbackTime', drain)
        self.assertIn('/ ReplyCharacterTicks.PERIOD', drain)
        self.assertIn('val remaining = expected.length - previous.length', drain)
        self.assertIn('val maxFrames = remaining * 4 + 24', drain)
        self.assertIn('repeat(maxFrames)', drain)
        self.assertIn('throw ComposeTimeoutException("Active drain exhausted', drain)
        self.assertIn('awaitActiveDrain(answer, readShown, { advances.get() })', section)
        # Interleaved prose now waits for workflow exit; the following tool gets a separate card.
        self.assertIn('verifyAnswerAdmission(mixed = false, terminal = true, interleaved = true)', source)
        self.assertIn('verifyAnswerAdmission(mixed = true, terminal = false, interleaved = true)', source)
        self.assertIn('(if (ready && interleaved) listOf(tool("t2")) else emptyList())', section)
        self.assertIn('No answer text may overlap the closing workflow', section)
        self.assertIn('firstVisible!!.length in 1 until firstChunk.length', section)
        self.assertIn('headers.assertCountEquals(if (mixed && interleaved) 2 else 1)', section)
        interleaved = source.split('fun testInterleavedProseWaitsForTheRequestBoundaryAndWorkflowExit()', 1)[1].split('\n    fun ', 1)[0]
        self.assertIn('source.blocks + tool("after")', interleaved)
        self.assertRegex(interleaved, r'ui\.waitUntil\(5_000\) \{\s*ui\.mainClock\.advanceTimeByFrame\(\)\s*'
                                      r'awaitNativeWindowDraw\(activity\.window\.decorView\)')
        self.assertIn('if (!body.isDisplayed()) headers.assertCountEquals(1)', interleaved)
        self.assertIn('body.isDisplayed() && headers.fetchSemanticsNodes().size == 2', interleaved)
        self.assertIn('textBounds.bottom <= cards.last().boundsInRoot.top', interleaved)
        self.assertIn('History must remain a silent baseline until its completion callback', section)

    def test_static_reasoning_probe_requires_full_reveal_without_a_live_motor(self):
        source = (DEVICE / 'ui/screens/chat/conversation/ReportedReasoningTypingTest.kt').read_text()
        section = source.split('fun reasoningFrontier(source: String)', 1)[1].split('private fun revealSummary', 1)[0]
        for token in ('filterIsInstance<ReplyTypingLane>().none',
                      'Static reasoning must not retain an active typing motor',
                      'lane.motion.visible(target) < target.total || lane.inks.values.any { it.hasRemaining }',
                      'check(!scanTruncated)', 'filterIsInstance<MarkdownReveal>().single',
                      'target.total to reveal.limit("r")'):
            self.assertIn(token, section)

    def test_nested_disclosure_keeps_strict_geometry_and_forces_its_actual_outer_extent(self):
        source = (MAIN / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        viewport = source.split('internal class StreamingTailViewport(', 1)[1].split('@Composable', 1)[0]
        self.assertIn(': ChatTailTransfer(initiallyBounded), RemeasurementModifier', viewport)
        self.assertIn('override fun onRemeasurementAvailable(remeasurement: Remeasurement)', viewport)
        self.assertIn('Layout(modifier = modifier.then(state)', source)
        device = (DEVICE / 'ui/screens/chat/conversation/WorkflowDisclosureDirectionTest.kt').read_text()
        section = device.split('fun testNestedWorkflowAndToolMoveTheirReadingWindowInsteadOfClippingTheIdentity()', 1)[1].split('\n    fun ', 1)[0]
        for token in ('bottom() <= safeBottom + 1f', 'kotlin.math.abs(compensation) <= 14f * density + 1f',
                      'Identity retains its complete tagged height in every frame',
                      'pixel.red > .9f && pixel.blue > .9f && pixel.green < .1f'):
            self.assertIn(token, section)

    def test_manual_voice_slot_uses_real_pointer_focus_before_editing_and_ime_assertion(self):
        source = (DEVICE / 'VoiceSettingsStructureActivityTest.kt').read_text()
        section = source.split('val manualSlot = reveal("settings-field:名额 ID", "用录音制作声音")', 1)[1]
        tokens = ('awaitNodeTouchReady(manualSlot)', 'manualSlot.performTouchInput { click(center) }',
                  'manualSlot.performClick()',
                  'awaitImeFrame(node("settings-field:名额 ID"), visible = true)',
                  'manualSlot.performTextReplacement("invalid")')
        positions = [section.index(token) for token in tokens]
        self.assertEqual(sorted(positions), positions)

    def test_question_marker_preserves_color_thresholds_after_inverting_real_entrance_alpha(self):
        source = (DEVICE / 'ui/screens/chat/conversation/WorkflowDisclosureDirectionTest.kt').read_text()
        section = source.split('private fun verifyQuestionArrival(', 1)[1]
        for token in ('getOrNull(ReplyEntranceProgress)?.invoke() ?: 1f', 'opacity == 0f',
                      '(p.red - (1f - opacity)) / opacity > .8f',
                      '(p.blue - (1f - opacity)) / opacity > .8f',
                      '(p.green - (1f - opacity)) / opacity < .3f',
                      'colored > pixels.width / 2', 'first.top!!, top!!, 1f'):
            self.assertIn(token, section)
