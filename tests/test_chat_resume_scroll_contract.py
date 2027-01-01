"""Source wiring for resume scroll ownership; actual frame behavior is instrumentation."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
DEVICE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatResumeScrollTest.kt'


class ChatResumeScrollContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.chat = (BASE / 'ChatMessageList.kt').read_text()
        cls.intent = (BASE / 'ChatScrollIntent.kt').read_text()
        cls.typing = (BASE / 'MarkdownTyping.kt').read_text()
        cls.follow = (BASE / 'ChatFollowDriver.kt').read_text()
        cls.correction = (BASE / 'ChatFollowCorrection.kt').read_text()
        cls.authority = (BASE / 'ChatFollowAuthority.kt').read_text()
        cls.readiness = (BASE / 'ChatReturnReadiness.kt').read_text()
        cls.placement = (BASE / 'ChatRequestPlacement.kt').read_text()
        cls.position = (BASE / 'ChatPosition.kt').read_text()
        cls.visit = (BASE / 'ChatFollowVisit.kt').read_text()

    def test_presentation_diagnostics_observe_actual_gates_without_overriding_them(self):
        page = (BASE / 'ChatPageHost.kt').read_text()
        diagnostics = (BASE.parents[3] / 'diagnostics/RuntimeDiagnostics.kt').read_text()
        trace = (BASE.parents[3] / 'diagnostics/ChatPresentationTrace.kt').read_text()
        self.assertIn('if (last[phase] == snapshot) return', trace)
        self.assertIn('java.util.EnumMap<ChatPresentationPhase, ChatPresentationSnapshot>', trace)
        self.assertIn('last[phase] = snapshot', trace)
        self.assertIn('presentationTrace.record(ChatPresentationPhase.PAGE,', page)
        self.assertIn('presentationTrace.record(ChatPresentationPhase.DRAW,', page)
        self.assertIn('if (frame.recorded) 1024L else 0L', page)
        lifecycle = page.split('val lifecycleState = remember(lifecycle) {', 1)[1].split('val density =', 1)[0]
        self.assertIn('mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))', lifecycle)
        self.assertIn('Lifecycle.Event.ON_RESUME -> lifecycleState.value = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)', lifecycle)
        self.assertIn('Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> lifecycleState.value = false', lifecycle)
        self.assertIn('lifecycle.addObserver(observer)', lifecycle)
        self.assertIn('onDispose { lifecycle.removeObserver(observer) }', lifecycle)
        self.assertIn('ReportChatPage(lifecycleState, presentationFlags,', page)
        self.assertIn('val drawFlags = presentationFlags or (if (resumed) 512L else 0L)', page)
        self.assertIn('testResumeDiagnosticsDoNotRecomposeTheChatBody', DEVICE.read_text())
        gate = (BASE / 'ChatPageHandoff.kt').read_text()
        self.assertIn('val complete get() = ready && placed', gate)
        self.assertIn('!staying && accepting && receipt.complete', gate)
        self.assertIn('allowReady?.invoke(owner) != false', gate)
        self.assertIn('LaunchedEffect(listState, onPresentationReady)', self.chat)
        self.assertNotIn('rememberUpdatedState(onPresentationReady)', self.chat)
        self.assertIn('if (frame.recorded) {\n                                    ReplayFrameProbe.timed(ReplayFrameProbe.Area.LAYER_SUBMIT) { drawLayer(layer) }', page)
        self.assertIn('ChatPresentationSnapshot(flags, layout.totalItemsCount, layout.viewportSize.width, layout.viewportSize.height, missing)', self.chat)
        self.assertIn('presentationTrace.record(ChatPresentationPhase.LIST, it)', self.chat)
        self.assertIn('}.collect { ready -> onPresentationReady(ready) }', self.chat)
        self.assertIn('(!enabled && attachment == null && presentation == null)', diagnostics)
        for forbidden in ('String', 'JSONObject', 'mutableStateOf', 'delay(', 'Thread.sleep', 'SystemClock.sleep'):
            self.assertNotIn(forbidden, trace)
        regression = (ROOT / 'app/src/test/kotlin/app/daiyu/android/diagnostics/RuntimeDiagnosticsTest.kt').read_text()
        self.assertIn('presentationBreadcrumbsAreNumericAndAvailableWithoutVerboseTracing', regression)
        self.assertIn('presentationTraceDeduplicatesPerPhaseButRetainsResumeAndGeometryTransitions', regression)

    def test_native_return_diagnostics_link_activity_content_and_layer_without_forcing_frames(self):
        source = BASE.parents[3]
        native = (source / 'diagnostics/ChatViewPresentationTrace.kt').read_text()
        page = (BASE / 'ChatPageHost.kt').read_text()
        mount = (source / 'ui/screens/settings/ApplicationPetMount.kt').read_text()
        main = (source / 'MainActivity.kt').read_text()
        for token in ('WINDOW_STATE', 'CONTENT_STATE', 'WINDOW_DRAW', 'CONTENT_DRAW',
                      'WINDOW_COMMIT', 'CONTENT_COMMIT', 'OnDrawListener', 'OnPreDrawListener',
                      'Build.VERSION.SDK_INT >= 29', 'registerFrameCommitCallback(callback)',
                      'unregisterFrameCommitCallback', 'removeOnDrawListener',
                      'removeOnAttachStateChangeListener', 'owner.lifecycle.removeObserver(lifecycle)',
                      'if (event == Lifecycle.Event.ON_RESUME) epoch++', 'parent = activityVisit'):
            self.assertIn(token, native)
        for forbidden in ('PixelCopy', 'Bitmap', 'requestLayout(', 'invalidate(', 'postInvalidate',
                          'delay(', 'Thread.sleep', 'contentDescription', '.text', '.tag'):
            self.assertNotIn(forbidden, native)
        trace = (source / 'diagnostics/ChatPresentationTrace.kt').read_text()
        self.assertIn('private val lifecycleTraceId = System.nanoTime()', main)
        self.assertIn('private val activityVisit: Long', native)
        self.assertIn('ChatPresentationTrace(System.identityHashCode(view))', native)
        self.assertIn('val parent: Long = 0', trace)
        for body in (page, mount):
            self.assertIn('activityVisit: Long = 0', body)
            self.assertNotIn('activityVisit.toInt()', body)
        self.assertNotIn('lifecycleTraceId.toInt()', main)
        self.assertIn('ChatViewPresentationTrace(decor, this, lifecycleTraceId)', main)
        self.assertIn('ChatViewPresentationTrace(chat, owner, activityVisit, content = true)', mount)
        self.assertIn('trace.close(); lease.cancel(); chat.disposeComposition()', mount)
        self.assertIn('ChatPresentationPhase.RECORD', page)
        self.assertIn('if (event == Lifecycle.Event.ON_RESUME) presentationTrace.nextEpoch()', page)
        self.assertIn('parent = activityVisit, epoch = presentationTrace.epoch', page)
        regression = (ROOT / 'app/src/test/kotlin/app/daiyu/android/diagnostics/RuntimeDiagnosticsTest.kt').read_text()
        self.assertIn('identicalLayerDrawIsRecordedAgainAfterARealResumeEpoch', regression)

    def test_recovery_diagnostics_link_alignment_exit_to_the_measured_tail(self):
        end = self.chat.split('fun finishResumeFollow(visit: FollowVisit, reason: String)', 1)[1].split('val latestCorrection', 1)[0]
        self.assertIn('resumeFollowPending && app.daiyu.android.diagnostics.ChatGeometryTrace.active', end)
        self.assertIn('Snapshot.withoutReadObservation', end)
        for token in ('"resume_follow_end"', '"tail_measured_px" to measured?.size',
                      '"tail_content_px" to currentNestedTail.contentHeight', '"reopen_waiting_baseline"'):
            self.assertIn(token, end)
        self.assertEqual(1, end.count('scrollIntent.finishReturn(visit)'))
        self.assertIn('if (!ownsFollowVisit(visit)) return', end)
        self.assertIn('= finishResumeFollow(visit, reason)', self.chat)
        finish = self.intent.split('fun finishReturn(', 1)[1].split('fun press()', 1)[0]
        self.assertLess(finish.index('if (!current.matches(visit.value, touch.value)) return'), finish.index('current.finish()'))
        self.assertEqual(1, finish.count('pending.value = false'))
        for reason in ('aligned', 'physical_end', 'alignment_scroll'):
            self.assertIn(f'finish(visit, "{reason}")', self.follow)
        draw = self.chat.split('val (geometryTail, recoveryFields)', 1)[1].split('if (!initialPositionPending) {', 1)[0]
        for token in ('Snapshot.withoutReadObservation', '"resume_epoch"', '"resume_pending"',
                      '"reopen_waiting_baseline"', '"tail_projected"', '"tail_measured_px"', '*recoveryFields'):
            self.assertIn(token, draw)
        self.assertNotIn('scrollBy(', end + draw)
        self.assertNotIn('requestLayout(', end + draw)

    def test_pause_cancels_follow_without_erasing_scroll_ownership(self):
        self.assertIn('val scrollResumed by scrollIntent.bindLifecycle(lifecycle, activePage)', self.chat)
        pause = self.intent.split('Lifecycle.Event.ON_PAUSE -> {', 1)[1].split('Lifecycle.Event.ON_RESUME', 1)[0]
        self.assertLess(pause.index('scrollResumed = false'), pause.index('paused()'))
        paused = self.intent.split('fun paused() {', 1)[1].split('}', 1)[0]
        self.assertIn('updateGate(false)', paused)
        self.assertIn('interrupt()', paused)
        interrupt = self.intent.split('private fun interrupt() {', 1)[1].split('}', 1)[0]
        self.assertIn('pending.value = true', interrupt)
        self.assertIn('drag.value = false', interrupt)
        for forbidden in ('consumedScrollSerial =', 'saved.value =', 'scrollToItem', 'control?.finish()'):
            self.assertNotIn(forbidden, pause + paused + interrupt)
        self.assertIn('lifecycle.addObserver(observer)', self.intent)
        self.assertIn('onDispose { lifecycle.removeObserver(observer) }', self.intent)

    def test_list_reads_live_intent_but_only_the_intent_owner_writes_it(self):
        for local, port, kind in (('followBottom', 'following', 'Boolean'), ('wasDragged', 'dragPending', 'Boolean'),
                                  ('resumeFollowPending', 'returnPending', 'Boolean'), ('touchEpoch', 'gesture', 'Long'),
                                  ('resumeFollowEpoch', 'epoch', 'Long')):
            self.assertIn(f'val {local} by scrollIntent.{port}', self.chat)
            self.assertIn(f'val {port}: State<{kind}>', self.intent)
            self.assertNotIn(f'var {local} by', self.chat)
            self.assertNotIn(f'scrollIntent.{port}.value =', self.chat)
        for forbidden in ('LazyListState', 'ChatTurnUi', 'LayoutCoordinates', 'scrollToItem(', 'scrollBy(',
                          'consumedScrollSerial', 'withFrameNanos', 'LaunchedEffect('):
            self.assertNotIn(forbidden, self.intent)
        self.assertIn('if (request != null) saved.value = request.followBottom && request.messageId == null && request.listKey == null', self.intent)
        self.assertIn('scrollIntent.beginPlacement(request)', self.placement)

    def test_one_outer_actuator_and_no_follower_can_override_a_gesture_or_a_request(self):
        motion = (BASE / 'ChatListMotion.kt').read_text()
        track = motion.split('interface FollowTrack {', 1)[1].split('}', 1)[0]
        correction = motion.split('interface CorrectionTrack {', 1)[1].split('}', 1)[0]
        for name in ('scrollToItem', 'scrollBy', 'animateScrollToItem', 'requestScrollToItem',
                     'dispatchRawDelta', 'stopScroll'):
            self.assertNotIn(f'listState.{name}(', self.chat)
            self.assertIn(f'list.{name}(', motion)
        self.assertNotIn('suspend fun', correction)
        self.assertIn('fun dispatchRawDelta(', correction)
        for forbidden in ('stopScroll(', 'requestScrollToItem(', 'dispatchRawDelta(', 'animateScrollToItem('):
            self.assertNotIn(forbidden, track + self.follow)
        for forbidden in ('LazyListState', 'ChatPosition', 'ChatNavigationSteps', 'ChatScrollIntent',
                          'StreamingTailViewport', 'ReplyPlayback'):
            self.assertNotIn(forbidden, self.follow + self.correction)
        self.assertIn('val viewport: FollowViewport', self.follow)
        self.assertIn('val viewportNow: FollowViewport', self.correction)
        for field in ('bounded', 'migrating', 'relayToList', 'boundaryDelta'):
            self.assertNotRegex(self.placement + self.follow + self.correction + self.chat,
                                rf'\.{field}\s*=(?!=)')
        self.assertEqual(1, self.chat.count('inputs.followList('))
        self.assertEqual(1, self.follow.count('BottomFollowMotion()'))
        self.assertIn('val consumed: State<Long?> get() = serial', self.position)
        self.assertIn('val initial: State<Boolean> get() = pending', self.position)
        self.assertNotIn('position.consumed.value =', self.placement + self.chat)

    def test_resume_does_not_issue_a_new_request_or_replay_a_consumed_serial(self):
        request = self.chat.split('LaunchedEffect(scrollRequest,', 1)[1].split('// Keep a single motion', 1)[0]
        self.assertIn('currentRequestSlot == requestSlot', self.position)
        self.assertIn('currentTailKey == placementTail && currentNestedTail === placementViewport', self.position)
        self.assertIn('requestedIndex, requestSlot, turns.size, tailIndex, placementTail, placementViewport, '
                      'touchEpoch, scrollResumed, pageActive, retainingRows, '
                      'viewportRestore == null || historyReady, resumeFollowEpoch)', ' '.join(request.split()))
        self.assertIn('inputs.placeRequest(listMotion, position, scrollIntent,', request)
        request = self.placement
        self.assertIn('target.matches(scrollIntent.gesture.value, serial, consumedScrollSerial,', request)
        self.assertIn('if (!resumed || !active || retaining) return', request)
        self.assertIn('it.serial != consumedScrollSerial', request)
        self.assertIn('track.animateScrollToItem(liveTarget)', request)
        resume = self.intent.split('Lifecycle.Event.ON_RESUME -> {', 1)[1].split('else -> Unit', 1)[0]
        self.assertLess(resume.index('scrollResumed = true'), resume.index('resumed(page.value)'))
        self.assertIn('fun resumed(active: Boolean) = updateGate(active)', self.intent)
        self.assertNotIn('ChatScrollRequest(', resume)
        self.assertNotIn('consumedScrollSerial =', resume)

    def test_geometry_correction_is_separate_from_foreground_stream_motion(self):
        binding = self.chat.split('// Keep a single motion', 1)[1].split('// Read confirmation', 1)[0]
        self.assertIn('LaunchedEffect(listState, resumeFollowEpoch)', binding)
        self.assertIn('inputs.followList(listMotion, clearanceLayout, collectorEpoch)', binding)
        follow = self.follow
        guard = self.authority.split('fun canFollowBottom(): Boolean =', 1)[1].split('\n\n', 1)[0]
        self.assertIn('resumed && following && !dragging', guard)
        self.assertNotIn('while (true)', follow)
        self.assertIn('withFrameNanos', follow)
        self.assertNotIn('alignViewport', follow)
        self.assertNotIn('observedViewport', follow)
        self.assertIn('clearanceLayout.pendingPx > 0f', follow)
        self.assertIn('val latestCorrection by rememberUpdatedState<ChatFollowCorrection>', self.chat)
        self.assertIn('override fun correct() = latestCorrection.correctFollowClearance()', binding)
        self.assertIn('correct()', follow)
        self.assertIn('if (!ownsFrame() || clearanceLayout.viewportVisit !== visit) continue', follow)
        self.assertIn('observe(layout)', follow)
        self.assertIn('clearanceLayout.consume(visit, scrollOwner, consumed)', follow)
        alignment = follow.split('if (alignment) {', 1)[1].split('}', 1)[0]
        self.assertIn('motion.reset()', alignment)
        self.assertIn('viewport === frameViewport', follow)
        confirm = follow.split('val consumed = track.scrollBy(delta)', 1)[1].split('finish(visit, "alignment_scroll")', 1)[0]
        for token in ('if (!ownsFrame()', 'val placed = track.layoutInfo', 'it.index == index && it.key == owner',
                      'if (!returnEndPlaced(', '!ready(current)) continue'):
            self.assertIn(token, confirm)
        self.assertIn('bottom + padding <= end && bottom + occlusion + clearance <= end', self.readiness)
        self.assertIn('snapshotFlow {', follow)
        self.assertIn('Triple(canFollow(),', follow)
        disabled = follow.split('if (target == null) {', 1)[1].split('return@collect', 1)[0]
        self.assertIn('motion.reset()', disabled)
        self.assertIn('clearanceLayout.clearViewport()', disabled)
        reset = self.visit.split('fun clearViewport() {', 1)[1].split('}', 1)[0]
        self.assertIn('viewportLoss.reset()', reset)
        self.assertIn('followViewport = null', reset)
        self.assertIn('track.scrollToItem(index)', follow)
        self.assertIn('layout.viewportSize, Triple(layout.beforeContentPadding, layout.afterContentPadding, occlusionPx + clearancePx), Triple(resumeReady to ownsSidebar(), viewport.contentHeight, Triple(tailKey, viewport, viewport.textClearance.typingPending))))', ' '.join(follow.split()))
        observation = self.correction.split('fun observeFollowViewport(', 1)[1].split('fun correctFollowClearance()', 1)[0]
        self.assertIn('val viewport = Triple(layout.viewportSize, layout.beforeContentPadding, occlusionPx + clearancePx)', ' '.join(observation.split()))
        self.assertNotIn('layout.afterContentPadding', observation)
        self.assertIn('viewport.first.height - viewport.second - occlusionPx', observation)
        self.assertIn('following = authority.canFollowBottom()', observation)
        self.assertIn('clearanceLayout.observe(visit, viewport, tailKey,', observation)
        self.assertIn('followViewport = viewport', self.visit)
        self.assertIn('internal val ChatTailClearance = 8.dp', self.chat)
        resume = follow.split('val resumeReady =', 1)[1].split('Triple(canFollow()', 1)[0]
        self.assertIn('ready(tail)', resume)
        self.assertNotIn('settled(', resume)
        self.assertIn('if (followDistance <= 0f)', follow)
        self.assertIn('val alignment = shouldAlignFollow(ownsSidebar(), pending,', follow)
        self.assertIn('paced = { viewport.textClearance.pacedFollowing }', follow)
        self.assertIn('sidebar || pending && !paced() || received()', follow)
        self.assertIn("last.size >= layout.viewportSize.height - headerPx - occlusionPx", follow)
        self.assertIn("if (!alignment && !documentOverflow)", follow)
        self.assertIn('var delta = if (alignment || documentOverflow) followDistance else 0f', follow)
        self.assertIn('val frameFollowDistance = maxOf(frameOverflow.toFloat(), frameObscuredTail.toFloat())', follow)
        self.assertIn('delta = motion.step(frameFollowDistance, frameTimeNanos, densityScale, continuous = viewport.textClearance.typingPending)', ' '.join(follow.split()))
        self.assertIn('while (canFollow())', follow)
        self.assertIn('viewport.textClearance.finishPacedFollow()', follow)
        self.assertIn('overflow.toFloat()', follow)
        self.assertIn('motion.reset()', follow)
        stream = follow.split('val visibleBottom', 1)[1]
        self.assertIn('delta = motion.step(frameFollowDistance, frameTimeNanos, densityScale, continuous = viewport.textClearance.typingPending)', ' '.join(stream.split()))
        self.assertNotIn('System.nanoTime()', stream)
        self.assertNotIn('delta = maxOf(', follow)

    def test_finished_drag_is_consumed_once_not_rearmed_by_geometry(self):
        self.assertIn('snapshotFlow { Triple(scrollResumed, currentDragging,', self.chat)
        drag = self.chat.split('snapshotFlow { Triple(scrollResumed, currentDragging,', 1)[1].split('// Keep a single motion', 1)[0]
        self.assertNotIn('snapshotFlow { listState.canScrollForward', drag)
        self.assertIn('if (resumed && dragged) disclosureViewport.cancelAnchor()', drag)
        self.assertIn('scrollIntent.dragSample(resumed, dragged, scrolling) { !listState.canScrollForward }', drag)
        settle = self.intent.split('else if (!scrolling && drag.value) {', 1)[1].split('}', 1)[0]
        self.assertLess(settle.index('drag.value = false'), settle.index('saved.value = atEnd()'))

    def test_resume_preserves_body_reveal_lane_and_formatted_body(self):
        self.assertIn('val revealResetEpoch = 0L', self.chat)
        self.assertIn('private val visit = mutableStateOf(0L)', self.intent)
        self.assertEqual(1, self.intent.count('visit.value++'))
        self.assertIn('if (resumeGate.open(ready)) visit.value++', self.intent)
        self.assertIn('updateGate(active && resumed)', self.intent)
        self.assertIn('resumed(page.value)', self.intent)
        self.assertIn('pageChanged(page.value, scrollResumed)', self.intent)
        visit = (BASE / 'ChatFollowVisit.kt').read_text()
        self.assertIn('val returned = suspended && ready', visit)
        self.assertIn('suspended = !ready', visit)
        self.assertIn('clearanceLayout.observe(visit, viewport, tailKey,', self.correction)
        self.assertIn('if (viewportVisit !== visit)', visit)
        self.assertIn('if (viewportVisit === visit && viewportLoss.owner == owner) viewportLoss.consume(consumed)', visit)
        self.assertIn('followAuthority.owns(visit, currentFollowVisit, resumeFollowEpoch, touchEpoch)', self.chat)
        self.assertIn('current === visit && visit.matches(epoch, gesture) && canFollowBottom()', self.authority)
        self.assertIn('testCoveredReturnRestartsFollowOnceAndKeepsReaderPosition', DEVICE.read_text())
        self.assertNotIn('revealResetEpoch++', self.chat)
        self.assertIn('LocalChatPresentationActive provides (!waitingForBaseline && presentationActive && pageActive && scrollResumed)', self.chat)
        self.assertIn('revealResetEpoch = revealResetEpoch', self.chat)
        self.assertIn('val receivedBody = interludePrefix ?: visualScope?.reopenedBody(turn.listKey).orEmpty() '
                      'SectionRevealClock(clock = {', ' '.join(self.chat.split()))
        self.assertIn('!reveal.interludeReady(receivedBody) && (interludePrefix != null || '
                      'sectionComplete && bodyVisible && receivedBody == bodySources && ordered.body.isNotEmpty() && '
                      'ordered.body.all { it is MessageContentUi.Text && reveal.existingInk(it.itemId) == null })',
                      ' '.join(self.chat.split()))
        self.assertIn(
            'rememberMarkdownReveal(bodySources, projection, streaming = turn.isStreaming, '
            'terminal = generationComplete, resetEpoch = revealResetEpoch, '
            'onVisibleAdvance = onVisibleAdvance, enabled = ordered.leading.isNotEmpty() || reasoningReady, blockedSources = blockedSources, '
            'live = !turn.workflowPrefixSealed && (turn.status == RunStatus.RUNNING || ordered.pending.isNotEmpty()), paceTerminal = true, '
            'initialBaseline = initialBaseline, presentationLane = "body:${turn.listKey}", awaitPaintAdmission = true, '
            'streamSnapshot = true, reopenedSources = receivedBody)',
            ' '.join(self.chat.split()),
        )
        self.assertIn(
            'val initialBaseline = if (turn.workflowPrefixSealed) bodySources else remember(turn.listKey, visualScope, revealResetEpoch) { '
            'visualScope?.bodyBaseline(turn.listKey, bodySources) }',
            ' '.join(self.chat.split()),
        )
        self.assertIn('sectionComplete && bodyVisible && reasoningReady && !turn.reasoningStopped', self.chat)
        self.assertIn('interlude.prefix(turn.listKey, sourceWorkflow, hasSuccessor = sectionComplete)', self.chat)
        restore = (BASE / 'WorkflowRestore.kt').read_text()
        self.assertIn('interlude = ReopenedInterlude.capture(row, snapshot)', restore)
        self.assertIn('workflowRestore.install(reopenedControl, reopenedSnapshot, reconnects)', self.chat)
        self.assertIn('scrollIntent.armReturn(followHandoff, restored.layout)', self.chat)
        self.assertIn('handoff.install(visit.value, layout)', self.intent)
        self.assertNotIn('restoreWorkflowSnapshot(', self.chat)
        self.assertNotIn('val bodyRevealEpoch = remember(turn.listKey)', self.chat)
        narration = (BASE / 'WorkflowNarration.kt').read_text()
        self.assertIn('private val presentedBodies = mutableMapOf<String, List<MarkdownTypingSource>>()', narration)
        self.assertIn('if (historicalBodies.getOrPut(key) { baseline }) sources.toList() else presentedBodies[key].orEmpty()', narration)
        self.assertIn('if (owner in historicalOwners) scope.seedHistoricalBody(owner)', narration)
        self.assertIn('historicalBodies.putIfAbsent(key, true)', narration)
        self.assertIn('fun bodyPresented(key: String, sources: List<MarkdownTypingSource>) { presentedBodies[key] = sources }', narration)
        self.assertIn('if (bodyControl == null && visualScope != null && bodyVisible && bodySources.isNotEmpty() && '
                      'revealSettled && reveal.bodyInkComplete()) { SideEffect { visualScope.bodyPresented(turn.listKey, bodySources) } }',
                      ' '.join(self.chat.split()))
        self.assertIn('live = turn.listKey == tailAssistant?.listKey && (turn.status == RunStatus.RUNNING || replyPlayback?.control?.pending(turn) == true)', ' '.join(self.chat.split()))
        self.assertNotIn('live = turn.status == RunStatus.RUNNING || turn.listKey == currentTailKey', self.chat)
        self.assertIn('remember(identity, resetEpoch, retainedLane) { retainedLane?.baseline ?: (initialBaseline ?: sources).toList() }', self.typing)
        self.assertIn('remember(identity, resetEpoch, retainedLane) { retainedLane?.motion ?: MarkdownTypingState(baseline) }', self.typing)
        self.assertIn('remember(playback?.control, presentationLane, identity, resetEpoch)', self.typing)
        self.assertIn(
            'return rememberMarkdownReveal(sources, prefixProjection, turn.isStreaming, '
            'turn.status != RunStatus.RUNNING && prefix.size == turn.content.size, resetEpoch, onVisibleAdvance, enabled, '
            'blockedSources = blockedSources, live = turn.status == RunStatus.RUNNING)',
            ' '.join(self.typing.split()),
        )
        self.assertIn('remember(motion, parts, baselineLength, streaming, targetTerminal, live, paceTerminal, cursorDetached, reopenedPrefix)', self.typing)
        self.assertIn('if (cursorDetached && !streamSnapshot) motion.target', self.typing)
        self.assertIn('receivedMotion.update(parts, baselineLength, streaming, targetTerminal, live, paceTerminal, reopenedPrefix = reopenedPrefix)', self.typing)
        self.assertNotIn('key(revealResetEpoch)', self.chat)
        resume_prefix = (
            'pending && tail != null && !tail.isStreaming && '
            'layout.visibleItemsInfo.any { it.key == tail.listKey } && '
        )
        normalized_correction = ' '.join(self.correction.split())
        self.assertEqual(0, normalized_correction.count(resume_prefix + '!projected(tail)'))
        self.assertEqual(1, normalized_correction.count(resume_prefix +
            '(!projected(tail) || !settled(tail))'))
        resume = self.follow.split('val resumeReady =', 1)[1].split('Triple(canFollow()', 1)[0]
        self.assertIn('ready(tail)', resume)
        self.assertNotIn('settled(', resume)
        self.assertNotIn('displayedTurns', self.chat + self.follow + self.correction)
        gate = self.readiness.split('fun resumePlacementReady(', 1)[1].split('fun ownsReceivedLayout(', 1)[0]
        self.assertIn('tail.status == RunStatus.RUNNING && !tail.stopRequested', gate)
        self.assertIn('!tail.workflowPrefixSealed && tail.listKey == workflowOwner', gate)
        self.assertIn('tail.workProcess?.running != false', gate)
        self.assertIn('if (tail.isStreaming || runningWorkflow) resumeSectionsLaidOut(tail) else projectionReady(tail)', gate)
        self.assertIn('!ready(tail)) {', self.follow)
        self.assertIn('testResumeRunningWorkflowBetweenTextStreamsNeedsNoTouch() = checkSecondCardOnResume(streaming = false)', DEVICE.read_text())
        # A receipt for the same index from an older publication cannot satisfy resume.
        self.assertIn('allBackgroundSectionsLaidOut = (0 until backgroundSections).all { '
                      'it in receiptSources.indices && laidOutSections[it] == receiptSources[it] } && '
                      '(backgroundSections until minOf(reopenedSections, receiptSources.size)).all { '
                      'laidOutSections[it] == receiptSources[it] }', ' '.join(self.chat.split()))
        self.assertIn('val source = receiptSources[index]', self.chat)
        self.assertIn('if (coordinates.isAttached && laidOutSections[index] !== source) laidOutSections[index] = source', self.chat)
        self.assertIn('onDispose { laidOutSections.remove(index) }', self.chat)
        self.assertIn('onResumeSectionsLaidOut(allBackgroundSectionsLaidOut)', self.chat)
        self.assertIn('resume_sections_laid_out', self.chat)
        for token in ('resumeObservationArmed', 'firstResumeEndSeen.compareAndSet(false, true)',
                      'val alignedBubbleTop = top("chat-turn:resume-running")',
                      'assertEquals("Bubble must not keep scrolling upward after its first resume alignment'):
            self.assertIn(token, DEVICE.read_text())
        self.assertIn('showCopyAction = hasTextActions && actionsVisible', self.chat)
        self.assertIn('val contentReady = hasNoBodyText || (projection?.sources == sources', self.chat)
        self.assertIn('SideEffect { onContentReady(contentReady) }', self.chat)
        self.assertIn('SideEffect { onContentDisplayed(hasDisplayBody || contentReady) }', self.chat)

    def test_device_regressions_cover_stopped_growth_static_return_and_ownership(self):
        device = DEVICE.read_text()
        for token in ('testStoppedGrowthDoesNotScrollAndResumeAlignsWithoutAnEasingTail',
                      'testCompletedTextAndConsumedRequestStayStillAcrossRepeatedResume',
                      'testBackgroundMarkdownReplacementIsCompleteBeforeResumeAlignment',
                      'testTouchOwnershipSurvivesResumeAndTemporaryViewportChanges',
                      'testFinishedHistoryDragCannotRearmFollowOnLaterLayoutOnlyChanges',
                      'LifecycleRegistry', 'Lifecycle.State.CREATED', 'Lifecycle.State.RESUMED',
                      'ui.mainClock.autoAdvance = false', 'ui.mainClock.advanceTimeByFrame()',
                      'positionInRoot().y', 'fixture.opens.get()'):
            self.assertIn(token, device)


    def test_inactive_release_keeps_wall_deadline_and_single_draw_sample(self):
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatResumeScrollTest.kt').read_text()
        method = device.split('fun testInactiveTerminalAppendIsPresentationReadyBeforeReveal()', 1)[1].split('\n    fun ', 1)[0]
        sample = method.split('fun presentationSample(): PresentationSample {', 1)[1].split('fun sampledTick()', 1)[0]
        self.assertIn('ui.onAllNodes(prefixMatcher or copyMatcher,', sample)
        self.assertEqual(1, sample.count('.fetchSemanticsNodes()'))
        self.assertIn('check(length >= 0)', sample)
        tick = method.split('fun sampledTick(): PresentationSample {', 1)[1].split('fun assertNotCompleted', 1)[0]
        self.assertEqual(1, tick.count('ui.mainClock.advanceTimeByFrame()'))
        self.assertEqual(1, tick.count('presentationSample()'))
        self.assertNotIn('waitForIdle', tick)
        release = method.split('val startWall = System.nanoTime()', 1)[1].split('} catch (failure: Throwable)', 1)[0]
        self.assertIn('System.nanoTime() - startWall <= 5_000_000_000L', release)
        self.assertEqual(3, release.count('checkDeadline()'))
        self.assertIn('current in previous..appended.length', release)
        self.assertIn('assertEquals("A historical completed reply cannot emit live feedback", 0, advances.get())', method)
        self.assertIn('assertEquals("Revealing a historical suffix cannot arm terminal feedback", 0, terminalAdvances.get())', method)
        self.assertIn('onTerminalTextAdvance = {', method)
        self.assertIn('if (current < appended.length) assertNotCompleted(sample)', release)
        self.assertIn('if (current == appended.length && sample.hasCopy && completed.get() > 0) break', release)
        self.assertNotIn('waitUntil', release)
        self.assertNotIn('Thread.sleep', release)

    def test_profile_wrapper_keeps_canonical_deadline_without_dense_sampler_interference(self):
        profile = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatResumeScrollProfileTest.kt').read_text()
        self.assertIn('val intervalMicros = 100_000', profile)
        self.assertIn('val bufferBytes = 64 * 1024 * 1024', profile)
        self.assertIn('Debug.startMethodTracingSampling(trace.absolutePath, bufferBytes, intervalMicros)', profile)
        self.assertEqual(1, profile.count('original.runBare()'))
        self.assertIn('name = "testInactiveTerminalAppendIsPresentationReadyBeforeReveal"', profile)
        self.assertIn('Debug.stopMethodTracing()', profile)
        self.assertIn('check(trace.isFile && trace.length() > 0L)', profile)
        self.assertIn('.put("sampling_interval_micros", intervalMicros)', profile)
        self.assertIn('throw failure', profile)
        self.assertNotIn('mainClock', profile)
        self.assertNotIn('Thread.sleep', profile)
        self.assertNotIn('SystemClock.sleep', profile)
        self.assertNotIn('repeat(', profile)
        self.assertIn('if (primary == null) throw failure else primary.addSuppressed(failure)', profile)

    def test_same_item_profile_preserves_original_actions_without_dense_sampler_interference(self):
        profile = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageSpacingProfileTest.kt').read_text()
        self.assertIn('val intervalMicros = 100_000', profile)
        self.assertIn('val bufferBytes = 64 * 1024 * 1024', profile)
        self.assertIn('Debug.startMethodTracingSampling(trace.absolutePath, bufferBytes, intervalMicros)', profile)
        self.assertEqual(1, profile.count('original.runBare()'))
        self.assertIn('name = "testSameItemStreamingGrowthFollowsUntilTouchAndExplicitBottomRestoresIt"', profile)
        self.assertIn('Debug.stopMethodTracing()', profile)
        self.assertIn('check(trace.isFile && trace.length() > 0L)', profile)
        self.assertIn('.put("sampling_interval_micros", intervalMicros)', profile)
        self.assertIn('throw failure', profile)
        self.assertNotIn('mainClock', profile)
        self.assertNotIn('Thread.sleep', profile)
        self.assertNotIn('SystemClock.sleep', profile)
        self.assertNotIn('repeat(', profile)
        self.assertIn('if (primary == null) throw failure else primary.addSuppressed(failure)', profile)

    def test_page_readiness_does_not_wait_for_inactive_terminal_typing(self):
        callback = self.chat.split(
            'SideEffect { onViewportReady(!initialPositionPending && incomingTurns.isNotEmpty()) }', 1
        )[1].split('DisposableEffect(userMessageEntrance, listState)', 1)[0]
        formatted = callback.split('val formatted =', 1)[1].split('val confirmedEmpty =', 1)[0]
        self.assertEqual('allowPendingProjection || layout.visibleItemsInfo.none { item -> '
                         'val turn = currentAssistants[item.key] ?: return@none false !projectionReady(turn) }',
                         ' '.join(formatted.split()))
        self.assertNotIn('revealSettled(', callback)
        for token in ('currentHistoryReady && !currentRetainingRows',
                      'layout.viewportSize.width > 0 && layout.viewportSize.height > 0',
                      '!initialPositionPending && layout.visibleItemsInfo.isNotEmpty()',
                      'currentScrollSerial == consumedScrollSerial',
                      'onPresentationReady(ready)'):
            self.assertIn(token, callback)
        receipts = self.chat.split('// Read confirmation', 1)[1].split('SideEffect { onViewportReady(', 1)[0]
        self.assertIn('completedVisibleTurns(visibleKeys, currentAssistants, ::projectionReady, ::revealSettled)', receipts)
        self.assertIn('revealSettled(it)', receipts)


    def test_reply_readiness_is_scoped_to_one_row_and_keeps_exact_revision(self):
        self.assertNotIn('mutableStateMapOf<String, ChatTurnUi.Assistant>()', self.chat)
        self.assertIn('val receipt = ReplyRowReceipt()', self.chat)
        self.assertIn('nestedStates[turn.listKey]?.receipt?.readyFor(turn) == true', self.chat)
        # A row receipt is necessary but no longer sufficient after a foreground resume.
        placement = self.readiness.split('fun resumeSectionsLaidOut(turn: ChatTurnUi.Assistant): Boolean {', 1)[1].split('\n    }', 1)[0]
        self.assertEqual(placement.strip().splitlines(), [
            'if (!placed(turn)) return false',
            '        return reopened(turn)?.placementPending != true',
        ])
        self.assertIn('override fun placed(turn: ChatTurnUi.Assistant) = nestedStates[turn.listKey]?.receipt?.laidOutFor(turn) == true', self.chat)
        self.assertIn('override fun reopened(turn: ChatTurnUi.Assistant) = currentLiveScope?.reopenedLayout(currentLivePart ?: turn.listKey)', self.chat)
        self.assertIn('val currentLiveScope by rememberUpdatedState<FollowLayouts?>(liveScope)', self.chat)
        ports = (BASE / 'ChatFollowVisit.kt').read_text()
        self.assertEqual('val placementPending: Boolean',
                         ports.split('internal interface FollowLayout {', 1)[1].split('}', 1)[0].strip())
        self.assertEqual('fun reopenedLayout(row: String): FollowLayout?',
                         ports.split('internal interface FollowLayouts {', 1)[1].split('}', 1)[0].strip())
        self.assertNotIn('confirmPlacement(', ports)
        self.assertNotIn('WorkflowVisualScope', ports)
        self.assertNotIn('confirmPlacement(', self.chat.split('val reopenedLayout = scope?.reopenedLayout(', 1)[0])
        self.assertIn('val currentLivePart by rememberUpdatedState(', self.chat)
        self.assertIn('nestedStates[turn.listKey]?.receipt?.revealedFor(turn) == true', self.chat)
        self.assertIn('viewportState?.receipt?.ready = turn.takeIf { ready }', self.chat)
        self.assertIn('viewportState?.receipt?.resumeSectionsLaidOut = turn.takeIf { laidOut }', self.chat)
        self.assertIn('viewportState?.receipt?.let { receipt ->', self.chat)
        self.assertIn('receipt.revealed = turn.takeIf { settled }', self.chat)
        self.assertIn('receipt.admissionRevision = actions.replyAdmissionRevision.takeIf { settled }', self.chat)
        self.assertIn('onDispose { onContentReady(false); onRevealSettled(false);', self.chat)

    def test_read_grant_observes_raw_callback_but_executes_latest_stable_handler(self):
        raw = 'val currentReadAction by rememberUpdatedState(actions.onVisibleCompleted)'
        stable = 'val actions = rememberStableChatActions(actions)'
        self.assertEqual(1, self.chat.count(raw))
        self.assertLess(self.chat.index(raw), self.chat.index(stable))
        receipts = self.chat.split('// Read confirmation', 1)[1].split('SideEffect { onViewportReady(', 1)[0]
        self.assertIn('val completed = if (!presentationActive', receipts)
        self.assertIn('Triple(currentReadAction, layout, completed)', receipts)
        self.assertIn('}.collect { (_, _, completed) ->', receipts)
        self.assertEqual(2, receipts.count('withFrameNanos { }'))
        self.assertIn('actions.onVisibleCompleted(completed.filter {', receipts)
        self.assertIn('current[it.listKey] == it && projectionReady(it) && revealSettled(it)', receipts)
        self.assertNotIn('collectLatest', receipts)
        self.assertNotIn('readAction(completed', receipts)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageListMeasurePhaseTest.kt').read_text()
        self.assertIn('mainThread { accepted.set(0); viewportHeight = 240.dp }', device)
        for name in ('testReadAuthorizationChangeRechecksAlreadyMeasuredCompletedTurn',
                     'testReadConfirmationDoesNotStarveWhileCallbackChangesEveryFrame'):
            self.assertIn('fun ' + name + '()', device)



class InactiveTickTimingContract(unittest.TestCase):
    def test_timing_diagnostics_do_not_add_a_wait_or_a_draw_sample(self):
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatResumeScrollTest.kt').read_text()
        method = device.split('fun testInactiveTerminalAppendIsPresentationReadyBeforeReveal()', 1)[1].split('\n    fun ', 1)[0]
        sampled = method.split('fun sampledTick(): PresentationSample {', 1)[1].split('fun assertNotCompleted', 1)[0]
        self.assertEqual(1, sampled.count('ui.mainClock.advanceTimeByFrame()'))
        self.assertEqual(1, sampled.count('presentationSample()'))
        self.assertIn('advanceNanos += advanceElapsed', sampled)
        self.assertNotIn('waitForIdle', sampled)
        self.assertNotIn('runOnMainSync', sampled)
        self.assertNotIn('println', sampled)
        sample = method.split('fun presentationSample(): PresentationSample {', 1)[1].split('fun sampledTick()', 1)[0]
        self.assertEqual(1, sample.count('.fetchSemanticsNodes()'))
        self.assertIn('fetchNanos += fetchElapsed', sample)
        self.assertIn('scanNanos += System.nanoTime() - scanStart', sample)
        self.assertIn('"${timingSummary()} " +', method.split('} catch (failure:', 1)[1])
        self.assertIn('scanNanos = 0L\n            val startWall = System.nanoTime()', method)


if __name__ == '__main__':
    unittest.main()
