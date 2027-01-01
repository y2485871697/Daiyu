"""检查按帧驱动的聊天跟随源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / "app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageList.kt"
DEVICE = ROOT / "app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatStreamingFollowTest.kt"


class StreamingFollowContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = CHAT.read_text()
        cls.guard = CHAT.with_name('ChatFollowAuthority.kt').read_text().split('fun canFollowBottom(): Boolean =', 1)[1]
        cls.follow = CHAT.with_name('ChatFollowDriver.kt').read_text()
        cls.readiness = CHAT.with_name('ChatReturnReadiness.kt').read_text()
        cls.correction = CHAT.with_name('ChatFollowCorrection.kt').read_text()
        cls.visit = CHAT.with_name('ChatFollowVisit.kt').read_text()
        cls.binding = cls.source.split("// Keep a single motion", 1)[1].split(
            "    app.daiyu.android.diagnostics.ObserveChatRecovery(", 1)[0]

    def test_height_updates_do_not_restart_the_motion_collector(self):
        self.assertIn("LaunchedEffect(listState, resumeFollowEpoch)", self.binding)
        self.assertIn('inputs.followList(listMotion, clearanceLayout, collectorEpoch)', self.binding)
        self.assertIn("snapshotFlow {", self.follow)
        self.assertIn("Triple(canFollow(),", self.follow)
        self.assertIn("val motion = BottomFollowMotion()", self.follow)
        self.assertNotIn("while (true)", self.follow)
        self.assertIn("withFrameNanos", self.follow)
        self.assertNotIn("alignViewport", self.follow)
        self.assertIn("observe(layout)", self.follow)
        alignment = self.follow.split("if (alignment) {", 1)[1].split("}", 1)[0]
        self.assertIn("motion.reset()", alignment)
        self.assertNotIn("LaunchedEffect(turns", self.binding)

    def test_disabled_follow_does_not_observe_layout_until_ownership_returns(self):
        guard = "if (!canFollow()) return@snapshotFlow null"
        observation = self.follow.split("snapshotFlow {", 1)[1].split("}.collect { target ->", 1)[0]
        self.assertLess(observation.index(guard), observation.index("val layout = track.layoutInfo"))
        self.assertLess(observation.index(guard), observation.index("val tail = reply"))
        self.assertIn("if (target == null) {", self.follow)
        disabled = self.follow.split("if (target == null) {", 1)[1].split("return@collect", 1)[0]
        self.assertIn("motion.reset()", disabled)
        self.assertIn("clearanceLayout.clearViewport()", disabled)
        self.assertIn("LaunchedEffect(listState, resumeFollowEpoch)", self.binding)
        self.assertIn("while (canFollow())", self.follow)
        for dependency in ('!initial', 'active', 'resumed', 'following', '!dragging', 'hasTail',
                           '!requestPending', '!migrating', '!anchored'):
            self.assertIn(dependency, self.guard)
        self.assertIn('override fun canFollow() = canFollowBottom()', self.binding)
        self.assertIn('fun canFollowBottom() = followAuthority.canFollowBottom()', self.source)
        authority = self.source.split('object : FollowAuthority {', 1)[1].split('}', 1)[0]
        for port, value in (('initial', 'initialPositionPending'), ('active', 'pageActive'), ('resumed', 'scrollResumed'),
                            ('following', 'followBottom'), ('dragging', 'currentDragging'), ('hasTail', 'currentTailIndex >= 0'),
                            ('requestPending', 'currentScrollSerial != null && currentScrollSerial != consumedScrollSerial'),
                            ('migrating', 'currentNestedTail.migrating'), ('anchored', 'disclosureViewport.active != null')):
            self.assertIn(f'override val {port} get() = {value}', authority)

    def test_measured_overflow_is_integrated_not_paid_as_a_single_scroll(self):
        self.assertIn("val followDistance = maxOf(overflow.toFloat(), obscuredTail.toFloat())", self.follow)
        self.assertIn("if (followDistance <= 0f)", self.follow)
        self.assertLess(self.follow.index('val alignment = align(visit, tail)'), self.follow.index('val documentOverflow ='))
        self.assertIn('override fun ownsSidebar() = sidebarLandingOwnsFollow()', self.binding)
        self.assertIn('override val viewport get() = currentNestedTail', self.binding)
        self.assertIn('override fun align(visit: FollowVisit, tail: ChatTurnUi.Assistant?) = '
                      'readiness.align(visit, tail, ownsSidebar(), viewport.textClearance)', ' '.join(self.binding.split()))
        ports = self.source.split('object : ChatReturnReadiness() {', 1)[1].split('fun revealSettled(', 1)[0]
        self.assertIn('override val pending get() = resumeFollowPending', ports)
        self.assertIn('override val physicalTail get() = currentTailKey', ports)
        self.assertIn('override val playbackActive get() = currentPlayback?.let { playback -> '
                      '!playback.paused && !playback.control.stopped && !playback.control.finished } == true',
                      ' '.join(ports.split()))
        decision = self.readiness.split('fun shouldAlignFollow(', 1)[1].split('\n\n', 1)[0]
        self.assertIn('sidebar || pending && !paced() || received()', decision)
        received, align = self.readiness.split('fun ownsReceivedLayout(', 1)[1].split('fun align(', 1)
        self.assertIn('shouldAlignFollow(sidebar, pending, paced = { pacing.pacedFollowing }, '
                      'received = { ownsReceivedLayout(visit, tail) && visit.receivedLayout?.placementPending == false })',
                      ' '.join(align.split()))
        self.assertIn('val received = visit.receivedLayout ?: return false', received)
        self.assertIn('return pending && tail != null && tail.listKey == physicalTail && '
                      'tail.status == RunStatus.RUNNING && !tail.stopRequested && !tail.reasoningStopped && '
                      'playbackActive && reopened(tail) === received', ' '.join(received.split()))
        self.assertIn("last.size >= layout.viewportSize.height - headerPx - occlusionPx", self.follow)
        self.assertIn("if (!alignment && !documentOverflow)", self.follow)
        self.assertIn("var delta = if (alignment || documentOverflow) followDistance else 0f", self.follow)
        self.assertIn("val frameFollowDistance = maxOf(frameOverflow.toFloat(), frameObscuredTail.toFloat())", self.follow)
        self.assertIn("delta = motion.step(frameFollowDistance, frameTimeNanos, densityScale,", self.follow)
        self.assertNotIn("delta = maxOf(", self.follow + self.readiness)
        self.assertNotIn("System.nanoTime()", self.follow + self.readiness)
        self.assertIn("track.scrollBy(delta)", self.follow)
        self.assertIn("if (followDistance <= 0f)", self.follow)
        self.assertIn("while (canFollow())", self.follow)
        self.assertNotIn("alignViewport || pending) overflow.toFloat() else {", self.follow)
        self.assertNotIn("animateScrollToItem", self.follow + self.readiness)
        self.assertIn("maxOf(frameOverflow.toFloat(), frameObscuredTail.toFloat())", self.follow)

    def test_settled_follow_observes_real_extent_and_reconciles_only_stale_lazy_geometry(self):
        self.assertIn("Triple(resumeReady to ownsSidebar(), viewport.contentHeight, Triple(tailKey, viewport, viewport.textClearance.typingPending))", " ".join(self.follow.split()))
        self.assertIn("viewport.bounded && tailKey == ownerKey", self.follow)
        self.assertIn("viewport.contentHeight > 0 && last.size != viewport.contentHeight", self.follow)
        stale = self.follow.split("last.size != viewport.contentHeight", 1)[1].split("observe(layout)", 1)[0]
        self.assertIn("clearanceLayout.remeasurement?.forceRemeasure()", stale)
        self.assertIn("layout = track.layoutInfo", stale)
        self.assertIn("it.index == index && it.key == tailKey", stale)
        self.assertNotIn("scrollBy", stale)
        self.assertIn("delta = motion.step(frameFollowDistance, frameTimeNanos, densityScale,", self.follow)

    def test_pending_text_preserves_only_the_current_owner_motion_phase(self):
        self.assertIn("var motionOwner: String? = null", self.follow)
        self.assertIn("if (motionOwner != tailKey)", self.follow)
        self.assertIn("motionOwner = tailKey", self.follow)
        self.assertIn("continuous = viewport.textClearance.typingPending", self.follow)
        idle = self.follow.split("if (followDistance <= 0f)", 1)[1].split("val alignment =", 1)[0]
        self.assertIn("if (viewport.textClearance.typingPending)", idle)
        parked = idle.split("if (viewport.textClearance.typingPending)", 1)[1].split("}", 1)[0]
        self.assertIn("motion.pauseFrameClock()", parked)
        self.assertIn("return@collect", parked)
        for forbidden in ("withFrameNanos", "motion.step(", "motion.reset("):
            self.assertNotIn(forbidden, parked)
        motion = (ROOT / "core-domain/src/main/kotlin/app/daiyu/android/domain/BottomFollowMotion.kt").read_text()
        parked_clock = motion.split("fun pauseFrameClock() {", 1)[1].split("}", 1)[0]
        self.assertEqual("lastFrameNanos = null", parked_clock.strip())
        self.assertIn("motion.reset()", idle)
        typing = (CHAT.parent / "MarkdownTyping.kt").read_text()
        self.assertIn("if (progress.target === target) progress.visible else target.start", typing)
        self.assertIn("minOf(target.total, advanceLimit)", typing)
        self.assertIn("onDispose { clearance?.setTypingPending(clearanceOwner, false) }", typing)
        self.assertIn('shown = when { !markdownTypingCanAdvance(currentCanAdvance, currentPlayback) -> { motion.pause(current) motion.visible(current) } textClearance?.held == true -> { motion.hold(current, frameNanos) motion.visible(current) } currentAwaitPaintAdmission && !publication.ready -> motion.visible(current) else -> motion.advance(current, frameNanos, end, streamSnapshot) {', " ".join(typing.split()))

    def test_explicit_scroll_and_touch_keep_ownership(self):
        self.assertIn("if (target == null) {", self.follow)
        disabled = self.follow.split("if (target == null) {", 1)[1].split("return@collect", 1)[0]
        self.assertIn("motion.reset()", disabled)
        self.assertIn("clearanceLayout.clearViewport()", disabled)
        self.assertIn("resumed && following && !dragging", self.guard)
        press = self.source.split('val pressedTail = currentTailKey', 1)[1].split('traceSendScroll("release")', 1)[0]
        self.assertLess(press.index('position.interrupt(currentScrollSerial)'), press.index('scrollIntent.press()'))
        self.assertLess(press.index('scrollIntent.press()'),
                        press.index('val tapOrigin = if (idleTap) scrollIntent.origin(pressedRequest) else null'))
        intent = CHAT.with_name('ChatScrollIntent.kt').read_text()
        down = intent.split('fun press() {', 1)[1].split('}', 1)[0]
        self.assertLess(down.index('detach()'), down.index('touch.value++'))
        detach = intent.split('fun detach() {', 1)[1].split('}', 1)[0]
        self.assertIn('saved.value = false', detach)
        self.assertIn('drag.value = false', detach)
        self.assertIn('val pressedRequest = currentScrollSerial', press)
        self.assertIn('if (idleTap && released && unclaimed && !historyGestureObserved && tapOrigin != null && '
                      'scrollIntent.resumeIdleTap(tapOrigin, currentScrollSerial, pressedTail, currentTailKey, '
                      'pageActive && pageInputOwned && scrollResumed, currentDragging, listState.isScrollInProgress))',
                      ' '.join(press.split()))
        tap = intent.split('fun resumeIdleTap(', 1)[1].split('\n    }', 1)[0]
        guard = 'if (!interactive || dragging || scrolling || pressedTail != tail || !press.matches(this, request)) return false'
        self.assertLess(tap.index(guard), tap.index('resumeFollow()'))
        self.assertIn('epoch == intent.epoch.value && gesture == intent.gesture.value && serial == request', intent)
        self.assertIn("track.animateScrollToItem(liveTarget)", CHAT.with_name('ChatRequestPlacement.kt').read_text())
        self.assertIn("projectionReady(it)", self.source)
        resume = self.follow.split("val resumeReady =", 1)[1].split("Triple(canFollow()", 1)[0]
        self.assertIn("ready(tail)", resume)
        self.assertIn('override fun ready(tail: ChatTurnUi.Assistant) = readiness.resumePlacementReady(tail)', self.binding)
        ready = self.readiness.split('fun resumePlacementReady(', 1)[1].split('fun ownsReceivedLayout(', 1)[0]
        self.assertIn('else projectionReady(tail)', ready)
        self.assertNotIn("settled(", resume)

    def test_idle_wait_rechecks_current_layout_without_ending_the_worker(self):
        self.assertIn("if (followDistance <= 0f)", self.follow)
        idle = self.follow.split("if (followDistance <= 0f)", 1)[1].split("val alignment =", 1)[0]
        self.assertIn("motion.reset()", idle)
        self.assertIn("return@collect", idle)
        self.assertNotIn("break", self.follow)
        self.assertIn("withFrameNanos { frameTimeNanos ->", self.follow)
        self.assertIn("if (delta > 0f && canFollow())", self.follow)

    def test_domain_motion_algorithm_remains_single_source(self):
        self.assertIn("import app.daiyu.android.domain.BottomFollowMotion", self.follow)
        self.assertIn("val currentDensity by rememberUpdatedState(density.density)", self.source)
        self.assertNotIn("2400f", self.source + self.follow)
        self.assertNotIn("720f", self.source + self.follow)

    def test_device_regressions_cover_frames_moving_targets_touch_and_navigation(self):
        device = DEVICE.read_text()
        for token in ["testLineGrowthUsesSeveralForwardFramesAndRetainsMotionWhenTargetMoves",
                      "testTouchCancelsAnActiveMotionUntilAnExplicitBottomRequest",
                      "testExactMessageNavigationWinsOverAnActiveFollow",
                      "testIdleFollowWakesForEachLaterBurstWithoutANewScrollRequest", "height += 26.dp",
                      "movement <= 14f * density", "height += 78.dp", "frame()",
                      "Continuous growth cannot starve follow", "ui.mainClock.autoAdvance = false",
                      "ui.mainClock.advanceTimeByFrame()", "positionInRoot().y", "composerBottomInset = 64.dp",
                      "Touch cancels momentum as well as later height updates",
                      'messageId = "u1", followBottom = false', "fixture.opens.get()"]:
            self.assertIn(token, device)


    def test_short_live_body_defers_layout_scroll_to_the_existing_frame_follower(self):
        correction = self.correction.split('fun correctFollowClearance()', 1)[1]

        live = correction.split("// Ordinary live text", 1)[1].split(
            "if (!track.canScrollForward)", 1)[0]
        for token in ("shortBoundedTail", "val liveTextTail = activeTail?.let {",
                      "it.status == RunStatus.RUNNING &&",
                      "(it.isStreaming && it.hasBodyTextActions() && !it.hasSourceWork() ||",
                      "it.hasPlainTextBody(allowEmpty = true) && !hasTurnExtras(it) &&",
                      "reconnectPartsByKey[it.listKey]?.placedIds.isNullOrEmpty() &&",
                      "fallbackAfter[it.listKey].isNullOrEmpty() && compressionAfter[it.listKey].isNullOrEmpty())",
                      "} == true", "!pending", "!nestedTail.followCatchup",
                      "clearanceLayout.followViewport == Triple(layout.viewportSize,",
                      "layout.beforeContentPadding, occlusionPx + clearancePx", ")) return"):
            self.assertIn(token, live)
        self.assertNotIn("layout.afterContentPadding", live)
        self.assertLess(correction.index("remeasurement.forceRemeasure()"),
                        correction.index("// Ordinary live text"))
        self.assertLess(correction.index("// Ordinary live text"),
                        correction.index("track.dispatchRawDelta"))
        device = DEVICE.read_text()
        for token in ("testShortStreamingBodyLinesUseSeveralDrawnFramesAfterEachIdleBurst",
                      "initialHeight = 0.dp", "viewportHeight = 400.dp", "ViewTreeObserver.OnDrawListener",
                      "observer.addOnDrawListener(listener)", "observer.removeOnDrawListener(listener)",
                      "host.invalidate()", "draws.isNotEmpty()",
                      "draws.zipWithNext()", "movingDraws > 1", "tail.size.height",
                      "History and the assistant move as one outer list",
                      "Viewport resize preserves the 28dp live-document output space immediately",
                      "28f, (safeBottom - bottom) / density, 2f / density"):
            self.assertIn(token, device)

        self.assertNotIn("draws += origin to", device)
        self.assertNotIn("sampledTail", device)

    def test_manual_clock_mutations_do_not_implicitly_advance_an_extra_frame(self):
        device = DEVICE.read_text()
        controlled = False
        mutations = 0
        for line in device.splitlines():
            if "ui.mainClock.autoAdvance = false" in line:
                controlled = True
            elif "ui.mainClock.autoAdvance = true" in line:
                controlled = False
            if controlled:
                self.assertNotIn("mainThread {", line)
                if "ui.runOnUiThread {" in line:
                    mutations += 1
        self.assertEqual(9, mutations)
        frame = device.split("private fun frame(): Float {", 1)[1].split("\n    }", 1)[0]
        self.assertEqual(1, frame.count("advanceTimeByFrame()"))
        self.assertIn("movement <= 14f * density", device)



    def test_viewport_geometry_restores_only_lost_safe_height_without_paying_text_backlog(self):
        correction = self.correction.split('fun correctFollowClearance()', 1)[1]
        for token in ("observeFollowViewport(layout)",
                      "val viewportCorrection = clearanceLayout.pendingPx > 0f",
                      "if (!viewportCorrection && !sameFrameReasoning && !workflowTextGrowth &&",
                      "(pacedLiveBody || nestedTail.textClearance.pacedFollowing)) return",
                      "shortBoundedTail || boundedTerminalReveal || viewportCorrection",
                      "clearanceLayout.correction(obscured.toFloat())",
                      "clearanceLayout.consume(visit, owner, consumed)"):
            self.assertIn(token, correction)
        observation = self.correction.split("fun observeFollowViewport(", 1)[1].split("fun correctFollowClearance", 1)[0]
        self.assertIn("clearanceLayout.observe(visit, viewport, tailKey,", observation)
        self.assertIn("viewport.first.height - viewport.second - occlusionPx", observation)
        self.assertIn("following = authority.canFollowBottom()", observation)
        self.assertIn('viewportLoss.observe(owner, safeHeight, following)', self.visit)
        self.assertIn('followViewport = viewport', self.visit)
        self.assertNotIn("alignViewport", self.follow)
        self.assertIn("clearanceLayout.consume(visit, scrollOwner, consumed)", self.follow)
        zero_inset = correction.split("if (occlusionPx <= 0) {", 1)[1].split("return", 1)[0]
        self.assertIn("clearanceLayout.correction(0f)", zero_inset)
        positioned = self.source.split('.onPlaced { clearanceLayout.coordinates = it }', 1)[1].split('.drawWithContent', 1)[0]
        self.assertIn('.onGloballyPositioned', positioned)
        self.assertIn('if (coordinates.isAttached) scheduleFollowClearance()', positioned)

if __name__ == "__main__":
    unittest.main()


class LiveWorkflowReasoningFollowContract(unittest.TestCase):
    def test_streaming_thought_moves_viewport_in_the_same_frame(self):
        root = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
        source = (root / 'ChatMessageList.kt').read_text()
        workflow = (root / 'AssistantWorkflowContent.kt').read_text()
        self.assertIn('val documentFollowOwner = liveDocumentOwner ?:', source)
        self.assertIn('tail.hasLiveWorkflowReasoning() && replyPlayback?.control?.stopped != true', source)
        self.assertIn('documentFollow = turn.listKey == documentFollowOwner,', source)
        self.assertIn('|| tail.hasLiveWorkflowReasoning()) &&', (root / 'ChatFollowDriver.kt').read_text())
        # The reply wave gap keeps its own owner; workflow thoughts do not reserve it.
        self.assertIn('bodyDocumentOwner != null -> 28.dp', source)
        helper = workflow.split('fun ChatTurnUi.Assistant.hasLiveWorkflowReasoning()', 1)[1].split('internal fun', 1)[0]
        self.assertIn('?.takeIf { it.steps.isEmpty() }?.reasoning', helper)
        self.assertIn('reasoning.activeSinceNanos != null && hasReportedReasoningText(reasoning.text)', helper)


class ReasoningCardSameFrameGrowthTest(unittest.TestCase):
    def test_reasoning_card_growth_is_cleared_in_the_same_frame_without_a_reserve(self):
        source = (Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        self.assertIn('val reasoningDocumentOwner = documentFollowOwner?.takeIf { it != liveDocumentOwner }', source)
        self.assertIn('reserveNextLine = turn.listKey != reasoningDocumentOwner && turn.listKey != workflowTailOwner,', source)
        self.assertIn('val reserve = if (!reserveNextLine) 0 else state.textClearance.reservedHeight(', source)
        correction = CHAT.with_name('ChatFollowCorrection.kt').read_text().split('fun correctFollowClearance()', 1)[1]
        self.assertIn('if (sameFrameReasoning && nestedTail.followCatchup) return', correction)
        self.assertIn('if (!viewportCorrection && !sameFrameReasoning && !workflowTextGrowth &&', correction)
        self.assertIn('|| viewportCorrection || sameFrameReasoning', correction)
        self.assertLess(correction.index('val sameFrameReasoning'), correction.index('if (!viewportCorrection && !sameFrameReasoning'))

    def test_reconnect_transport_state_never_selects_the_document_padding(self):
        source = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        document = source.split('val bodyDocumentOwner =', 1)[1].split('val liveDocumentOwner =', 1)[0]
        self.assertIn('tail.status == RunStatus.RUNNING', document)
        self.assertIn('tail.hasBodyTextActions()', document)
        self.assertNotIn('tail.isStreaming', document)
        self.assertIn('bodyDocumentOwner != null -> 28.dp', source)
        self.assertIn('"follow_clearance_px" to currentFollowClearancePx', source)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageSpacingTest.kt').read_text()
        self.assertIn('testReconnectTransportPausesKeepTheSameDocumentGeometryAndPaintedText', test)
        self.assertIn('before, bottom(), 1f', test)
        self.assertIn('first[x, y], next[x, y]', test)
