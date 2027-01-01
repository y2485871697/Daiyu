"""All independent chat disclosures share the per-turn direction and anchor policy."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'


def _terminal_handoff(source):
    binding = source.split('val tailHandoff = remember(', 1)[1].split('\n    }', 1)[0]
    binding = binding.split('object : ChatTailHandoff<StreamingTailViewport>(listMotion, handoffPointer) {', 1)[1]
    handoff = (CHAT / 'ChatTailHandoff.kt').read_text()
    terminal = handoff.split('suspend fun settleTerminal(', 1)[1].split('\n    }', 1)[0]
    return binding, handoff, terminal


class WorkflowDisclosureCoverageTests(unittest.TestCase):
    def test_nested_disclosures_anchor_the_enclosing_workflow_until_the_requester_finishes(self):
        motion = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        work = (CHAT / 'WorkProcessCard.kt').read_text()
        self.assertIn('LocalWorkflowDisclosureParent provides disclosure', work)
        self.assertIn('boundary.captureAnchor(this, anchorAtTop, openingDownwards)', motion)
        self.assertIn('boundary.anchorRequester === this', motion)
        self.assertIn('force || boundary.animationIdle', motion)
        self.assertIn('onDispose { motion.dispose() }', motion)

    def test_both_anchors_limit_clearance_to_their_own_disclosure(self):
        source = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        clearance = source.split('private fun anchorClearance()', 1)[1].split('private fun correctAnchor(', 1)[0]
        self.assertNotIn('if (!anchorAtTop) return turnClearance', clearance)
        self.assertIn('val cardBottom = placed.positionInWindow().y + placed.size.height', clearance)
        self.assertIn('workflowDisclosureCardClearance(turnClearance, cardBottom, safe.bottom)', clearance)
        self.assertIn('return overflow.takeIf { !animating && anchorAtTop || it > 0f }', clearance)
        self.assertIn('minOf(turnClearance, disclosureBottom - safeBottom)', source)
        self.assertIn('val animating = !(anchorRequester ?: this).animationIdle && safe.bottom == anchoredSafeBottom', clearance)
        self.assertNotIn('if (!(anchorRequester ?: this).animationIdle && safe.bottom == anchoredSafeBottom) return null', clearance)
        correction = source.split('private fun correctAnchor(', 1)[1].split('private fun chooseDirection()', 1)[0]
        self.assertEqual(3, correction.count('anchorClearance()'))
        self.assertNotIn('viewport.anchorClearance(context.itemKey)', correction)
        self.assertIn('val clearance = anchorClearance()', correction)
        self.assertIn('val delta = maxOf(anchor, clearance ?: anchor)', correction)

    def test_downward_opening_detaches_follow_and_ignores_composer_overflow(self):
        source = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        toggle = source.split('fun toggle(opening: Boolean,', 1)[1].split('fun observeExpanded(', 1)[0]
        self.assertLess(toggle.index('cycleChosen = chooseDirection()'), toggle.index('val openingDownwards = opening && !upwards'))
        self.assertIn('if (openingDownwards) viewport.detachFollow()\n            else if (following) viewport.resumeFollow()', toggle)
        self.assertIn('if (detachedOpening) return null', source)
        self.assertIn('detachedOpening = detached', source)
        self.assertIn('if (!detachedOpening && expanded && anchorAtTop', source)
        chat = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('detachFollow = scrollIntent::detach', chat)
        detach = (CHAT / 'ChatScrollIntent.kt').read_text().split('fun detach() {', 1)[1].split('}', 1)[0]
        self.assertIn('saved.value = false', detach)
        self.assertIn('drag.value = false', detach)
        self.assertNotIn('protectEnclosingSurface', (CHAT / 'ReportedReasoningCard.kt').read_text())
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowDisclosureDirectionTest.kt').read_text()
        self.assertIn('testFollowingUpperHeaderExpandsDownBehindComposerWithoutMovingItsTop', device)
        self.assertIn('testCompletedTailReasoningExpandsBehindComposerWithoutMovingTheEnclosingCard', device)
        self.assertIn('bottom() > safeBottom + ChatTailClearance.value * density + 1f', device)
        self.assertIn('following && expected, supplementalFollowing', device)

    def test_bottom_reading_anchor_keeps_the_existing_physical_edge(self):
        motion = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        capture = motion.split('private fun captureAnchor(', 1)[1].split('private fun releaseAnchor(', 1)[0]
        self.assertIn('anchorBottom = anchorTop + it.size.height', capture)
        self.assertNotIn('safe.bottom', capture)
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowDisclosureDirectionTest.kt').read_text()
        self.assertIn('testUpwardToolAndDownwardCollapseKeepTheLowerReadingBoundaryStill', source)
        self.assertIn('testBoundedUpwardToolAndDownwardCollapseKeepTheLowerReadingBoundaryStill', source)
        self.assertIn('readingAnchor, position("reading-anchor"), 1f', source)
        self.assertIn('footerAnchor, position("reading-footer"), 1f', source)

    def test_external_catchup_survives_unwrapping_until_the_same_owner_is_settled(self):
        source = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertNotIn('if (!state.bounded || !protect) state.followCatchup = false', source)
        self.assertIn('if (!protect) state.followCatchup = false', source)
        driver = (CHAT / 'ChatFollowDriver.kt').read_text()
        self.assertIn('if (viewport.followCatchup) {', driver)
        self.assertIn('tailKey != ownerKey ||', driver)

    def test_total_workflow_reversals_are_capped_by_placed_closing_geometry(self):
        motion = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        work = (CHAT / 'WorkProcessCard.kt').read_text()
        self.assertIn('closingDetailHeight: Int?', motion)
        self.assertIn('placedContainer.size.height - placedHeader.size.height', motion)
        self.assertIn('safe.bottom - placedHeader.positionInWindow().y', motion)
        self.assertIn('disclosure.closingDetailHeight', work)
        self.assertIn('minOf(height, measuredHeight, closingLimit ?: height)', motion)

    def test_total_card_animates_visible_pixels_and_waits_for_size_before_release(self):
        extent = (CHAT / 'WorkflowCardExtent.kt').read_text()
        work = (CHAT / 'WorkProcessCard.kt').read_text().split('internal fun WorkStepRow(', 1)[0]
        motion = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        self.assertIn('Animatable(Offset.Zero, Offset.VectorConverter)', extent)
        self.assertIn('minOf(measuredHeight, closingLimit ?: measuredHeight)', extent)
        self.assertIn('velocity.x.coerceAtMost(0f)', extent)
        self.assertIn('geometry.animateTo(Offset.Zero, spec, initialVelocity = Offset(', extent)
        self.assertIn('placedGeometry == if (expanded)', extent)
        self.assertIn('finished != false && openingTarget > 0 && geometry.value.x >= openingTarget - 1f', extent)
        self.assertIn('!initialized && initiallyExpanded ||', extent)
        opening = extent.split('val spec = spring<Offset>', 1)[1]
        self.assertLess(opening.index('openingTarget = fullHeight'), opening.index('geometry.animateTo(Offset(fullHeight.toFloat(), 0f), spec)'))
        self.assertLess(opening.index('geometry.animateTo(Offset(fullHeight.toFloat(), 0f), spec)'), opening.index('finished = expanded'))
        placement = work.split('layout(detail.width, height) {', 1)[1].split('HorizontalDivider(', 1)[0]
        self.assertIn('detail.placeRelative(0, detailExtent.contentOffset)', placement)
        self.assertLess(placement.index('detail.placeRelative('), placement.index('detailExtent.placed(height)'))
        self.assertNotIn('onGloballyPositioned { detailExtent.placed', work)
        self.assertIn('visibility.targetState = detailExtent.keepsContent(expanded)', work)
        self.assertIn('targetExpanded = expanded, animationIdle = detailExtent.idle(expanded)', work)
        self.assertIn('visibility.isIdle && animationIdle', motion)
        self.assertIn('detailExtent.fullHeight = detail.height', work)
        self.assertNotIn('shrinkVertically(', work)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowDisclosureDirectionTest.kt').read_text()
        self.assertIn('testLongWorkflowManualAndAutomaticCollapseHasNoHiddenHeightPlateau', device)
        self.assertIn('samples[3] < start - 1f', device)
        self.assertIn('fullDetail > start * 2f', device)

    def test_long_card_geometry_uses_matching_unclipped_semantic_bounds(self):
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowDisclosureDirectionTest.kt').read_text()
        long_card = device.split('fun testLongWorkflowManualAndAutomaticCollapseHasNoHiddenHeightPlateau()', 1)[1]
        self.assertNotIn('layoutInfo.coordinates', long_card)
        self.assertIn('header.positionInWindow.y + header.size.height', long_card)
        self.assertIn('surface.positionInWindow.y + surface.size.height', long_card)
        self.assertIn('fixedTop, header.positionInRoot.y, 1f', long_card)
        self.assertIn('0f, samples.last(), 1f', long_card)
        self.assertIn('assertDoesNotExist()', long_card)

    def test_supplemental_chat_disclosures_have_both_geometry_anchors_and_toggle(self):
        for name in ('QuestionCard.kt', 'ToolCategoryContent.kt', 'ChildTaskToolContent.kt', 'ChildTaskCardContent.kt'):
            with self.subTest(name=name):
                source = (CHAT / name).read_text()
                spacing = '' if name == 'QuestionCard.kt' else ', leadingSpace = 5.dp'
                for token in ('rememberWorkflowDisclosureMotion(', '.then(disclosure.containerModifier)',
                              '.then(disclosure.headerModifier)', 'disclosure.toggle(opening =',
                              f'WorkflowExpandableContent(visibility, disclosure{spacing})'):
                    self.assertIn(token, source)
                self.assertNotIn('SettingsExpandableContent(', source)

    def test_terminal_handoff_waits_for_geometric_offsets_not_catchup_flag(self):
        source = (CHAT / 'ChatMessageList.kt').read_text()
        binding, handoff, migration = _terminal_handoff(source)
        self.assertIn('tailHandoff.settleTerminal(key, nestedTail, handoffEpoch)', source)
        # nextFrame is overridable: the production binding must use the real Compose frame clock.
        self.assertIn('import androidx.compose.runtime.withFrameNanos', handoff)
        self.assertIn('protected open suspend fun nextFrame() { withFrameNanos { } }', handoff)
        self.assertNotIn('nextFrame(', binding)
        wait = 'if (!awaitSettled()) return'
        self.assertEqual(2, migration.count(wait))
        before, between, after = migration.split(wait)
        poll = before.split('suspend fun awaitSettled(): Boolean {', 1)[1]
        self.assertIn('while (current() && viewport.bounded) {', poll)
        self.assertIn('if (ready(terminalRow() ?: return false) && (!following || !anchored && '
                      'abs(viewport.scrollOffset - viewport.viewportOffset) <= 1f)) return true nextFrame()',
                      ' '.join(poll.split()))
        self.assertNotIn('followCatchup', migration)
        self.assertNotIn('stopScroll(', migration)  # Neither scroll may stop outside the guarded pair.
        self.assertEqual(1, migration.count('stopBoth('))
        self.assertLess(between.index('if (!stopBoth(viewport)'), between.index('nextFrame()'))
        self.assertEqual(2, migration.count('nextFrame()'))
        stop = handoff.split('private suspend inline fun stopBoth(', 1)[1].split('\n    }', 1)[0]
        self.assertLess(stop.index('stopInner(viewport, MutatePriority.PreventUserInput)'),
                        stop.index('track.stopScroll(MutatePriority.PreventUserInput)'))
        self.assertIn('val move = viewport.beginTransfer() ?: return', after)
        self.assertNotIn('withFrameNanos', migration)
        self.assertNotIn('nextFrame(', after)

    def test_disclosure_scroll_moves_the_window_not_only_its_clipped_contents(self):
        source = (CHAT / 'ChatMessageList.kt').read_text()
        callback = source.split('correctAnchor = { itemKey, remaining ->', 1)[1].split('\n            },', 1)[0]
        self.assertIn('val eligible = clearanceLayout.active && !clearanceLayout.correcting && nestedStates[itemKey]?.migrating != true', callback)
        self.assertIn('if (eligible) { val viewport = nestedStates[itemKey] '
                      'consumed = correctDisclosureAnchor(listMotion, clearanceLayout, viewport, itemKey, remaining, '
                      'trace, correctionId, correctionStarted) { '
                      'clearanceLayout.active && nestedStates[itemKey] === viewport && viewport?.migrating != true',
                      ' '.join(callback.split()))
        motion = (CHAT / 'ChatAnchorMotion.kt').read_text()
        anchor = motion.split('internal inline fun correctDisclosureAnchor(', 1)[1].split('\n}', 1)[0]
        measure = anchor.index('clearanceLayout.remeasurement?.forceRemeasure()')
        sample = anchor.index('val delta = remaining()')
        dispatch = anchor.index('if (abs(delta) > .5f && stillOwned()) consumed = listMotion.dispatchRawDelta(delta)')
        self.assertLess(anchor.index('clearanceLayout.correcting = true'), measure)
        self.assertLess(measure, sample)
        self.assertLess(sample, dispatch)
        self.assertLess(dispatch, anchor.index('} finally {'))
        self.assertIn('} finally { clearanceLayout.correcting = false }', ' '.join(anchor.split()))
        pre_draw = source.split('disclosureViewport.correctBeforeDraw()', 1)[1].split('sealedEdge.beforeDraw(', 1)[0]
        for scope in (callback, anchor, pre_draw):
            self.assertNotIn('viewport.scrollOffset =', scope)
            self.assertNotIn('viewport?.scrollOffset =', scope)
        self.assertIn('!clearanceLayout.correcting && disclosureViewport.active == null &&', pre_draw)

    def test_moving_anchor_drains_pending_geometry_even_when_the_old_edge_is_aligned(self):
        motion = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        pre_draw = motion.split('fun correctBeforeDraw() {', 2)[2].split('val headerModifier', 1)[0]
        self.assertIn('val requester = anchorRequester ?: this', pre_draw)
        self.assertIn('if (!anchorAtTop || requester.collapseUp && !requester.expanded)', pre_draw)
        self.assertIn('requester.animatedExtent?.pendingHeight()', pre_draw)
        self.assertIn('requester.pendingCardHeight?.invoke(', pre_draw)
        self.assertIn('val refreshGeometry = pendingHeight != null && pendingHeight != lastRefreshedHeight', pre_draw)
        extent = (CHAT / 'WorkflowCardExtent.kt').read_text()
        self.assertIn('fun pendingHeight(expanded: Boolean, closingLimit: Int?)', extent)
        self.assertIn('.takeIf { it != measuredHeight }', extent)
        self.assertIn('val pixels = layoutHeight(expanded, settledExpanded)', extent)
        work = (CHAT / 'WorkProcessCard.kt').read_text()
        self.assertIn('detailExtent::pendingHeight', work)
        self.assertIn('if (!anchorCorrectionPosted && !refreshGeometry && !safeBottomChanged &&', pre_draw)
        self.assertIn('(!protectsReveal(context) || (anchorClearance() ?: 0f) <= .5f)) return', pre_draw)
        self.assertIn('correctAnchor(refreshGeometry = refreshGeometry)', pre_draw)
        anchor = motion.split('private fun correctAnchor(', 1)[1].split('private fun chooseDirection()', 1)[0]
        self.assertIn('if (refreshGeometry || settling || abs(anchorDelta()) > .5f', anchor)
        self.assertLess(anchor.index('Snapshot.sendApplyNotifications()'), anchor.index('viewport.correctAnchor('))

    def test_terminal_reveal_keeps_the_tail_clear_while_a_disclosure_owns_scroll(self):
        motion = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        self.assertIn('context.viewport.protectsTerminalReveal(context.itemKey) ||', motion)
        self.assertIn('turnClearance > 0f && protectsReveal(context)', motion)
        self.assertIn('turnClearance else workflowDisclosureCardClearance', motion)
        chat = (CHAT / 'ChatMessageList.kt').read_text()
        guard = chat.split('protectsTerminalReveal = { itemKey ->', 1)[1].split('},', 1)[0]
        for condition in ('itemKey == currentTailKey', 'followBottom', 'turn.status != RunStatus.RUNNING',
                          'projectionReady(turn)', '!revealSettled(turn)', 'typingPending == true'):
            self.assertIn(condition, guard)

    def test_streaming_handoff_only_lifts_an_automatic_close_for_the_active_tail(self):
        motion = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        self.assertIn('automaticClose = automatic && !opening && collapseUp', motion)
        self.assertIn('automaticClose && !expanded && anchorRequester == null && context.viewport.protectsLiveHandoff(context.itemKey)', motion)
        chat = (CHAT / 'ChatMessageList.kt').read_text()
        guard = chat.split('protectsLiveHandoff = { itemKey ->', 1)[1].split('},', 1)[0]
        for condition in ('itemKey == currentTailKey', 'itemKey == currentWorkflowTailOwner', 'followBottom',
                          '!resumeFollowPending', 'turn.status == RunStatus.RUNNING', 'turn.isStreaming',
                          '!turn.stopRequested', '!turn.reasoningStopped', 'playback?.paused != true',
                          'playback?.control?.stopped != true', 'turn.hasBodyTextActions()', '!revealSettled(turn)'):
            self.assertIn(condition, guard)

    def test_full_extent_is_a_parent_measure_dependency_even_when_the_viewport_is_fixed(self):
        source = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('var contentHeight by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, androidx.compose.runtime.mutableIntStateOf(0))', source)
        self.assertIn('val extent = body.height + reserve + handoff\n            state.contentHeight = extent', source)
        self.assertIn('val contentHeight = state.contentHeight', source)
        self.assertIn('layout(viewport.width, contentHeight)', source)
        self.assertNotIn('StreamingTailContentHeight', source)
        self.assertNotIn('HorizontalAlignmentLine', source)
        inner = source.index('state.contentHeight = extent')
        outer_measure = source.index('val viewport = measurables.single().measure', inner)
        self.assertLess(outer_measure, source.index('val contentHeight = state.contentHeight', outer_measure))
        tests = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageListMeasurePhaseTest.kt').read_text()
        self.assertIn('testBoundedContentGrowthUpdatesLazyItemExtentWithoutChangingViewportHeight', tests)
        self.assertIn('testPrefetchedStreamingTailMeasuresWithoutPlacingItsContent', tests)
        self.assertIn('slot.premeasure(0,', tests)

    def test_transient_zero_consumption_does_not_move_the_saved_cycle_edge(self):
        source = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        self.assertNotIn('anchorTop += delta - consumed', source)
        self.assertNotIn('anchorBottom += delta - consumed', source)

    def test_reentrant_anchor_layout_does_not_rebase_the_cycle_edge(self):
        source = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        self.assertIn('anchorGesture == viewport.gesture && !correctingAnchor', source)
        start = source.index('correctingAnchor = true')
        request = source.index('viewport.correctAnchor(context.itemKey)', start)
        release = source.index('finally { correctingAnchor = false }', request)
        self.assertLess(start, request)
        self.assertLess(request, release)

    def test_press_retains_the_live_anchor_until_a_disclosure_claims_the_click(self):
        motion = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        down = motion.split('fun pointerDown(', 1)[1].split('fun claimGesture()', 1)[0]
        self.assertIn('active?.retainAnchor(gesture)', down)
        self.assertNotIn('active = null', down)
        self.assertIn('if (!disclosureClaimed) active = null', motion)
        self.assertIn('context?.viewport?.claimGesture()', motion)
        source = (CHAT / 'ChatMessageList.kt').read_text()
        press = source.split('disclosureViewport.pointerDown(followBottom)', 1)[1].split('contentPadding =', 1)[0]
        self.assertIn('awaitPointerEvent(PointerEventPass.Final)', press)
        self.assertIn('disclosureViewport.pointerUp()', press)

    def test_transition_idle_settles_the_physical_anchor_before_release(self):
        source = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        finish = source.split('private fun finishIfSettled()', 1)[1].split('fun dispose()', 1)[0]
        self.assertIn('if (!finishPending || !animationIdle) return', finish)
        output_handoff, settled = finish.split('val boundary = borrowedBoundary ?: this', 1)
        self.assertIn('expanded && anchorAtTop && borrowedBoundary == null && outputChanged()', output_handoff)
        self.assertIn('releaseAnchor(force = false)', output_handoff)
        self.assertLess(settled.index('boundary.correctAnchor(settling = true)'), settled.index('releaseAnchor(force = false)'))
        self.assertIn('requester.finishIfSettled()', source)
        self.assertIn('return abs(anchorDelta()) <= .5f', source)
        self.assertIn('if (anchorRequester != null) return', source)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowDisclosureDirectionTest.kt').read_text()
        self.assertIn('A settled disclosure must release the outer follower', device)

    def test_idle_settlement_leaves_lazy_subcomposition_before_forcing_measure(self):
        source = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        effect = source.split('LaunchedEffect(motion, idle, closed) {', 1)[1].split('DisposableEffect(motion)', 1)[0]
        self.assertIn('if (idle)', effect)
        self.assertLess(effect.index('withFrameNanos { }'), effect.index('motion.finish(closed)'))
        self.assertNotIn('SideEffect', source)
        self.assertIn('onDispose { motion.dispose() }', source)
        self.assertIn('requester.finishIfSettled()', source)

    def test_tool_spring_reversal_reuses_the_placed_extent_guard(self):
        source = (CHAT / 'WorkProcessCard.kt').read_text().split('internal fun WorkStepRow(', 1)[1]
        self.assertIn('WorkflowAnimatedDetail(visibility, disclosure, springMotion = true)', source)
        detail = (CHAT / 'WorkflowExpandableContent.kt').read_text()
        self.assertIn('val collapse = WorkflowCollapseExtent()', detail)
        self.assertIn('collapse.limit(animatedHeight(), expanded(), closingLimit())', detail)
        self.assertIn('collapse.measure(animatedHeight(), expanded(), closingLimit())', detail)
        self.assertIn('motion.animatedExtent = extent', detail)
        self.assertIn('if (alignment == Alignment.Bottom) height - detail.height else 0', detail)

    def test_chat_helper_preserves_exit_input_and_focus_guards(self):
        source = (CHAT / 'WorkflowExpandableContent.kt').read_text()
        for token in ('rememberTransition(visibility', 'if (visibility.targetState) motion.alignment else motion.collapseAlignment',
                      'focusManager.clearFocus(force = true)', 'clearAndSetSemantics {}',
                      'if (!expanded) cancelFocusChange()', 'it.consume()'):
            self.assertIn(token, source)

    def test_workflow_total_and_question_cards_have_fixed_top_collapse(self):
        question = (CHAT / 'QuestionCard.kt').read_text()
        self.assertIn('rememberWorkflowDisclosureMotion(owner.storageKey, visibility, collapseUp = true)', question)
        source = (CHAT / 'WorkProcessCard.kt').read_text()
        self.assertEqual(1, source.count('collapseUp = true'))
        self.assertIn('detailExtent.contentOffset', source)
        motion = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        self.assertIn('if (collapseUp) Alignment.Top else alignment', motion)
        self.assertIn('!value && expanded && !manualChange && collapseUp', motion)
        self.assertIn('anchorAtTop = !upwards || collapseUp && !opening', motion)
        self.assertIn('val visibility = remember(ownerKey, backgroundClosed) { MutableTransitionState(expanded) }', source)
        self.assertNotIn('remember(ownerKey, stopped) { MutableTransitionState', source)

    def test_following_gap_is_single_source_and_catchup_is_not_a_global_scroll_override(self):
        source = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('internal val ChatTailClearance = 8.dp', source)
        self.assertIn('bottom = composerBottomInset + tailClearance', source)
        self.assertIn('if (protect) drawClearance() else 0', source)
        self.assertIn('val actualTop = list.localPositionOf(viewport, Offset.Zero).y', source)
        self.assertIn('!state.followCatchup', source)
        drawing = source.split('.drawWithContent {', 1)[1].split('.scrollable', 1)[0]
        self.assertIn('val bounded = state.bounded', drawing)
        self.assertIn('(bounded || protect) && list != null && viewport != null', drawing)
        correction = (CHAT / 'ChatFollowCorrection.kt').read_text().split('fun correctFollowClearance() {', 1)[1]
        early_guard = correction.split('val remeasurement =', 1)[0]
        self.assertNotIn('followCatchup', early_guard)
        for token in ('if (nestedTail.migrating ||', '!authority.canFollowBottom()',
                      'val shortBoundedTail = nestedTail.bounded && tailKey == assistantKey &&',
                      'nestedTail.contentHeight > 0 && nestedTail.contentHeight <= layout.viewportSize.height -',
                      'val boundedTerminalReveal = nestedTail.bounded && tailKey == assistantKey &&',
                      'if (!protectMeasuredTail && (activeTail?.status == RunStatus.RUNNING || nestedTail.bounded)) return',
                      'val protectMeasuredTail = shortBoundedTail || boundedTerminalReveal || viewportCorrection',
                      'if (nestedTail.followCatchup && !viewportCorrection && !boundedTerminalReveal) return',
                      'if (!protectMeasuredTail && pending',
                      'activeTail.status != RunStatus.RUNNING && !activeTail.isStreaming',
                      'projected(activeTail)',
                      '!settled(activeTail)'):
            self.assertIn(token, correction)
        follow = (CHAT / 'ChatFollowAuthority.kt').read_text().split('fun canFollowBottom(): Boolean =', 1)[1].split('fun owns(', 1)[0]
        self.assertIn('following && !dragging', follow)
        self.assertIn('!migrating && !anchored', follow)
        authority = source.split('object : FollowAuthority {', 1)[1].split('\n        }', 1)[0]
        self.assertIn('override val migrating get() = currentNestedTail.migrating', authority)
        binding, handoff, migration = _terminal_handoff(source)
        for owner in (authority, binding):
            self.assertIn('override val anchored get() = disclosureViewport.active != null', owner)
            self.assertIn('override val following get() = followBottom', owner)
        poll = migration.split('suspend fun awaitSettled(): Boolean {', 1)[1].split('\n        }', 1)[0]
        self.assertIn('if (ready(terminalRow() ?: return false) && (!following || !anchored &&', poll)
        self.assertEqual(2, migration.count('if (!awaitSettled()) return'))
        self.assertIn('val protect = protectClearance()', source)
        self.assertIn('if (!protect) state.followCatchup = false', source)
        for scope in (source, handoff, (CHAT / 'ChatAnchorMotion.kt').read_text(),
                      (CHAT / 'ChatHistoryPlacement.kt').read_text(), (CHAT / 'ChatSendPlacement.kt').read_text()):
            self.assertNotIn('16.dp.roundToPx()', scope)
            self.assertNotIn('24.dp.roundToPx()', scope)

    def test_device_regression_covers_each_supplemental_path_and_real_nested_clipping(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowDisclosureDirectionTest.kt').read_text()
        self.assertIn('listOf("question", "category", "child-live", "child-receipt")', source)
        for name in ('testAllSupplementalDisclosuresFollowTheUpperHalfWhileStreaming',
                     'testAllSupplementalDisclosuresFollowingInLowerHalfExpandUp',
                     'testAllSupplementalDisclosuresAtIdleBottomUseTheUpperHalf',
                     'testAllSupplementalDisclosuresDetachedInUpperHalfExpandDown',
                     'testAllSupplementalDisclosuresDetachedInLowerHalfExpandUp',
                     'testNestedWorkflowAndToolMoveTheirReadingWindowInsteadOfClippingTheIdentity'):
            self.assertIn('fun ' + name, source)
        self.assertIn('identity.top >= window - 1f', source)
        self.assertIn('captureToImage().toPixelMap()', source)
        self.assertIn('node.size.height.toFloat(), identity.height', source)
        self.assertIn('kotlin.math.abs(compensation) <= 14f * density + 1f', source)
        self.assertIn('animateNested(header, opening = false, frames = 3)', source)
        self.assertIn('animateNested("work-process-header", opening = false)', source)

    def test_settled_upper_reading_anchor_yields_only_to_output_or_interaction(self):
        motion = (CHAT / 'WorkflowDisclosureMotion.kt').read_text()
        for token in ('anchoredOutput = viewport.output(context.itemKey)',
                      'expanded && anchorAtTop && borrowedBoundary == null && !outputChanged()',
                      'context.viewport.outputPending(context.itemKey)',
                      'context.viewport.output(context.itemKey) != anchoredOutput',
                      'fun releaseForOutput()', 'releaseAnchor(force = false)'):
            self.assertIn(token, motion)
        chat = (CHAT / 'ChatMessageList.kt').read_text()
        for token in ('turn.content.filterIsInstance<MessageContentUi.Text>(), turn.finalContent, turn.leadingContent',
                      'nestedStates[itemKey]?.textClearance?.typingPending == true',
                      'disclosureViewport.active?.let { it to it.outputChanged() }',
                      'state.first.releaseForOutput()'):
            self.assertIn(token, chat)



class WorkflowSurfaceLiveClipContractTest(unittest.TestCase):
    def test_surface_clips_to_live_geometry_not_cached_placement(self):
        src = (Path(__file__).resolve().parents[1] /
            'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowTimelineLayout.kt').read_text()
        surface = src.split('internal fun Modifier.streamingWorkflowSurface(', 1)[1].split('internal fun Modifier.workflowInkClearance(', 1)[0]
        draw = surface.split('return tracked.drawWithContent {', 1)[1]
        # A cached placement height predates the same-frame correction and lifts the bottom border for a frame.
        self.assertIn('else clearance.availableHeight(frame.coordinates)', draw)
        self.assertNotIn('frame.availableHeight', draw)

    def test_surface_anomaly_diagnostics_separate_layout_clip_and_settled_detail(self):
        layout = (CHAT / 'WorkflowTimelineLayout.kt').read_text()
        card = (CHAT / 'WorkProcessCard.kt').read_text()
        diagnostics = (CHAT.parents[3] / 'diagnostics' / 'RuntimeDiagnostics.kt').read_text()
        self.assertIn('size.height + .01f < header -> 1', layout)
        self.assertIn('frame.admitted && paint && height + .01f < header -> 2', layout)
        self.assertIn('paint && height < minDetailBottom && size.height >= minDetailBottom -> 4', layout)
        self.assertIn('paint && height < minDetailBottom -> 3', layout)
        self.assertIn('kind <= 2 || expanded && items.isNotEmpty() && (idle || kind == 4)', card)
        self.assertIn('surfaceTrace.kinds = surfaceTrace.kinds or token', card)
        for token in ('"expected_items"', '"content_mounted"', '"full_detail_px"',
                      'if (code == Code.WORKFLOW_SURFACE_GEOMETRY) appendRetainedRow(WORKFLOW_GEOMETRY, row)',
                      'private const val WORKFLOW_GEOMETRY = "workflow-geometry.jsonl"',
                      '"detail_phase"', '"allocated_items"'):
            self.assertIn(token, diagnostics)
        retained = diagnostics.split('private val retainedTraceFiles =', 1)[1].split(')', 1)[0]
        self.assertIn('WORKFLOW_GEOMETRY', retained)


if __name__ == '__main__':
    unittest.main()
