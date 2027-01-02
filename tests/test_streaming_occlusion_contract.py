"""检查聊天跟随对输入区遮挡的源码处理。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / "app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageList.kt"
CLEARANCE = CHAT.with_name("StreamingTextClearance.kt")
DEVICE = ROOT / "app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatStreamingOcclusionTest.kt"


def _terminal_handoff(source):
    # The list supplies live getters. Only settleTerminal (not transferEdges) owns completion.
    binding = source.split('val tailHandoff = remember(', 1)[1].split('\n    }', 1)[0]
    binding = binding.split('object : ChatTailHandoff<StreamingTailViewport>(listMotion, handoffPointer) {', 1)[1]
    handoff = CHAT.with_name('ChatTailHandoff.kt').read_text()
    terminal = handoff.split('suspend fun settleTerminal(', 1)[1].split('\n    }', 1)[0]
    return binding, handoff, terminal


class StreamingOcclusionContract(unittest.TestCase):
    def test_terminal_primer_copy_belongs_to_the_current_reply(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatStreamingOcclusionTest.kt').read_text()
        method = source.split('private fun verifyTerminalPacedText(', 1)[1]
        primer = method.split('if (slowReceipts) {', 1)[1].split('val terminalFrames =', 1)[0]
        self.assertIn('hasContentDescription("复制回答") and hasAnyAncestor(hasTestTag("chat-turn:paced-tail"))', primer)
        self.assertIn(').assertExists()', primer)
        self.assertNotIn('onNodeWithContentDescription("复制回答")', primer)

    def test_terminal_clearance_subscribes_to_settlement_during_composition(self):
        source = CHAT.read_text()
        scope = source.split('var releasedClearanceTurn by remember(viewportState)', 1)[1].split('val tailViewportHeight', 1)[0]
        observed, effect = scope.split('SideEffect {', 1)
        self.assertIn('val terminalRevealSettled = turn.status != RunStatus.RUNNING && revealSettled(turn)', observed)
        self.assertIn('if (terminalRevealSettled) releasedClearanceTurn = turn', effect)
        self.assertNotIn('revealSettled(', effect)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageListMeasurePhaseTest.kt').read_text()
        method = device.split('fun testTerminalClearanceReactsToDelayedPaintWithoutAnotherListUpdate()', 1)[1].split('private fun mountStreamingViewport(', 1)[0]
        for token in ('LocalMarkdownParser provides parser', 'entered.countDown(); release.await()',
                      'if (clearance != null) protectionObserved.set(true)', 'released.set(clearance == null)',
                      'assertFalse("Unparsed terminal content must retain text protection", released.get())',
                      'release.countDown()', 'released.get() && ui.onAllNodesWithContentDescription',
                      'awaitNativeWindowDraw(nativeView)', 'original, answer.fetchSemanticsNode().id',
                      'finally { release.countDown(); ui.mainClock.autoAdvance = autoAdvance }'):
            self.assertIn(token, method)
        self.assertIn('onNodeWithTag("chat-turn:terminal-clearance", useUnmergedTree = true)', method)
        self.assertLess(method.index('ui.mainClock.autoAdvance = false'), method.index('mount {'))
        before_release = method.split('release.countDown()', 1)[0]
        delayed_start = before_release.split('ui.waitUntil(5_000) {', 1)[1]
        self.assertLess(delayed_start.index('ui.mainClock.advanceTimeByFrame()'),
                        delayed_start.index('entered.count == 0L && protectionObserved.get()'))
        after_release = method.split('release.countDown()', 1)[1].split('} finally', 1)[0]
        self.assertNotIn('mainThread {', after_release)
        self.assertNotIn('turn.copy', after_release)

    def test_plain_text_reserves_height_without_lowering_the_original_safety_edge(self):
        source = CHAT.read_text()
        viewport = source.split("internal fun StreamingTailContainer(", 1)[1].split("internal fun ChatMessageList(", 1)[0]
        drawing, placement = viewport.split(".drawWithContent {", 1)[1].split(".scrollable", 1)
        self.assertIn("if (protect) drawClearance() else 0", drawing)
        self.assertIn("val safeBottom = currentListHeight - clearance()", placement)
        self.assertNotIn("drawClearance()", placement)
        production = source.split("val tailViewportHeight =", 1)[1].split("else turnContent()", 1)[0]
        self.assertNotIn("drawClearance =", production)
        self.assertNotIn("currentVisualTopInsetPx", source)
        self.assertNotIn("composerVisualTopInset", source)
        for token in ("clearance = { currentOcclusionPx + currentFollowClearancePx }",
                      "preserveTextClearance = turn.listKey == currentTailKey &&",
                      "turn.status == RunStatus.RUNNING || !revision.equivalent(releasedClearanceTurn, turn)",
                      "val terminalRevealSettled = turn.status != RunStatus.RUNNING && revealSettled(turn)",
                      "if (terminalRevealSettled) releasedClearanceTurn = turn",
                      "releasedClearanceTurn = turn"):
            self.assertIn(token, source)
        clearance = CLEARANCE.read_text()
        for token in ("val typingPending: Boolean get() = typingOwners.isNotEmpty()",
                      "typingOwners[owner] = Unit", "pacedFollowing = true", "} else typingOwners.remove(owner)"):
            self.assertIn(token, clearance)
        admission = viewport.split(".onPlaced { viewport ->", 1)[1].split(".drawWithContent {", 1)[0]
        publish = viewport.split("fun publishViewport(viewport: LayoutCoordinates) {", 1)[1].split("\n    }", 1)[0]
        self.assertEqual(2, admission.count("publishViewport(viewport)"))
        self.assertEqual(1, publish.count("listCoordinates()"))
        for token in ("val list = listCoordinates()", "val offset = state.scrollOffset.roundToInt()",
                      "val inset = drawClearance()", "val protect = preserveTextClearance && protectClearance() && followIntent()",
                      "val followingCatchup = state.bounded && state.followCatchup && followIntent()",
                      "val top = state.placedViewport(viewport, list)",
                      "state.textClearance.update(list, viewport, offset, inset, state.paintHeight, protect, !followingCatchup,",
                      "projectedTop = top"):
            self.assertIn(token, publish)
        self.assertNotIn("state.textClearance.update(", drawing)
        self.assertIn("val y = -state.scrollOffset.roundToInt()", placement)
        self.assertIn("if (moveLayer) body.placeRelativeWithLayer(0, y) else body.placeRelative(0, y)", placement)
        self.assertIn("val safeBottom = list.size.height - current.clearance.toFloat()", clearance)
        self.assertIn("bottom - list.localPositionOf(leaf, Offset.Zero).y", clearance)
        self.assertIn(".onGloballyPositioned { viewport ->", admission)
        self.assertIn("val listHeight: Int, val viewportTop: Float, val viewportHeight: Int", clearance)
        self.assertIn("if (attached) projectedTop ?: list!!.localPositionOf(viewport!!, Offset.Zero).y else 0f", clearance)
        typing = (CHAT.parent / "MarkdownTyping.kt").read_text()
        self.assertIn('shown = when { !markdownTypingCanAdvance(currentCanAdvance, currentPlayback) -> { motion.pause(current) motion.visible(current) } textClearance?.held == true -> { motion.hold(current, frameNanos) motion.visible(current) } currentAwaitPaintAdmission && !publication.ready -> motion.visible(current) else -> motion.advance(current, frameNanos, end, streamSnapshot) {', " ".join(typing.split()))
        markdown = (CHAT.parent / "MessageMarkdown.kt").read_text()
        for token in ("remember(clearance) { mutableMapOf<Int, TextLayoutResult>() }",
                      "val available = sampled ?: clearance.availableHeight(coordinates)",
                      "if (frame.availableHeight != available) frame.availableHeight = available",
                      "fun placed(coordinates: LayoutCoordinates) = admitAt(coordinates, null)",
                      "inkHeight(candidate) <= available + .01f -> candidate", "painted[paintOffset] = actual",
                      "inkHeight(actual) <= available + .01f", "frame.committed",
                      'BasicText(nativeInput',
                      "paintOffset + offset", "paintOffset + offsets[column]",
                      "previous?.canPaintPrefixOf(candidate) == true", "current.text.text.startsWith(previous.text.text)",
                      "previous.constraints.maxWidth != current.constraints.maxWidth",
                      "previous.text == prefix", "textClearance?.held != true",
                      "frame.rendered", "publication?.setPending(owner, !published())",
                      "actual.layoutInput.text == latestCandidateText", "modifier.layout { measurable, constraints ->"):
            self.assertIn(token, markdown)
        workflow = (CHAT.parent / "AssistantWorkflowContent.kt").read_text()
        classifier = workflow.split("internal fun ChatTurnUi.Assistant.hasPlainTextBody", 1)[1].split("internal fun MessageContentUi.workflowKey", 1)[0]
        self.assertNotIn("RunStatus", classifier)
        self.assertNotIn("isStreaming", classifier)
        for token in ("!error.isNullOrBlank()", "workProcess != null", "reportedReasoning.isNotEmpty()",
                      "leadingContent.isNotEmpty()", "reconnectSource != null",
                      "if (content.isNotEmpty()) return content.all { it is MessageContentUi.Text }",
                      "allowEmpty || content.any { it is MessageContentUi.Text && it.text.isNotBlank() }",
                      "if (finalContent.isNotEmpty()) return allowEmpty || finalContent.any { it.text.isNotBlank() }",
                      "return allowEmpty || finalText.isNotBlank()"):
            self.assertIn(token, classifier)
        self.assertNotIn("workflowContent()", classifier)
        self.assertNotIn("withResolvedTerminalCards", classifier)
        self.assertIn("hasTurnExtras = hasTurnExtras", (CHAT.parent / "ChatScreen.kt").read_text())
        self.assertIn("turn.segmentIndex == 0 && questionRows[turn.id]?.retryCleanup == true",
                      (ROOT / "app/src/main/kotlin/app/daiyu/android/MainActivity.kt").read_text())

    def test_leaf_pause_uses_drawn_prefix_and_layout_does_not_report_paint(self):
        markdown = (CHAT.parent / "MessageMarkdown.kt").read_text()
        frame = markdown.split("private class MarkdownTextFrame", 1)[1].split("@Composable", 1)[0]
        self.assertIn("var coordinates by mutableStateOf<LayoutCoordinates?>(null)", frame)
        self.assertIn("var availableHeight by mutableStateOf(0f)", frame)
        self.assertNotIn("neverEqualPolicy", frame)
        leaf = markdown.split("internal fun ClearanceText", 1)[1].split("internal fun TextLayoutResult.canPaintPrefixOf", 1)[0]
        self.assertIn("val latestCandidateText by rememberUpdatedState(text)", leaf)
        native_input = leaf.split('val displayedText by remember(', 1)[1].split('val candidateText =', 1)[0]
        for token in ('derivedStateOf {',
                      'if (playback?.paused == true) frame.drawn?.layoutInput?.text ?: AnnotatedString("")',
                      'frame.coordinates?.takeIf { it.isAttached }',
                      'measurer.measure(latestCandidateText, style, softWrap = softWrap,',
                      'frame.measureConstraints?.let { constraints ->',
                      'constraints = constraints.copy(minHeight = 0)',
                      'inkHeight(prepared)',
                      'if (candidate.fits(available, coordinates != null)) latestCandidateText else fallback',
                      'val fallback = frame.committed?.layoutInput?.text',
                      'if (fallback == null || fallback === latestCandidateText) return@derivedStateOf latestCandidateText',
                      'else fallback'):
            self.assertIn(token, native_input)
        fit = (CHAT.parent / 'MarkdownVisibility.kt').read_text().split('internal class MarkdownCandidateFit', 1)[1]
        self.assertIn('attached && required.value?.let { it <= available + .01f } == true', fit)
        self.assertNotIn('frame.layout', native_input)
        for forbidden in ('frame.committed =', 'frame.drawn =', 'frame.rendered =',
                          'publication?.setPending', 'painted[paintOffset] ='):
            self.assertNotIn(forbidden, native_input)
        self.assertIn("playback?.paused == true -> frame.drawn", leaf)
        self.assertIn('val candidateText = if (playback?.paused == true) displayedText else text', leaf)
        self.assertIn("measurer.measure(candidateText, style", leaf)
        measure = leaf.split('nativeInput = displayedText\n        nativeModifier = modifier.layout { measurable, constraints ->', 1)[1].split('frame.layout = candidate', 1)[0]
        # The native BasicText result is measured first and reused; the measurer is only the held-back fallback.
        self.assertLess(measure.index('measurable.measure(textConstraints)'), measure.index('val candidate = native ?:'))
        self.assertIn('Snapshot.withoutReadObservation { frame.rendered }', measure)
        self.assertIn('input.text == candidateText && input.style == style && input.softWrap == softWrap', measure)
        # The outer LocalDensity value shadows MeasureScope.density; compare its fields explicitly.
        self.assertIn('input.density.density == density.density && input.density.fontScale == density.fontScale', measure)
        self.assertIn("}.graphicsLayer()", leaf)
        publication = leaf.split("fun published(available: Float? = null): Boolean =", 1)[1].split("fun prepareNextLine(", 1)[0]
        self.assertIn("actual.layoutInput.text == latestCandidateText", publication)
        self.assertIn("actual.canPaintPrefixOf(it)", publication)
        self.assertIn("inkHeight(actual) <= (available ?: clearance.availableHeight(frame.coordinates)) + .01f", publication)
        self.assertIn("candidate.layoutInput.text == latestCandidateText && clearance.whollyAboveViewport", publication)
        self.assertLess(publication.index("frame.paintedHere"), publication.index("clearance.whollyAboveViewport"))
        self.assertNotIn("frame.drawn =", publication)
        self.assertNotIn("painted[", publication)
        self.assertIn("!frozen || actual.layoutInput.text == frame.drawn?.layoutInput?.text", leaf)
        placed, drawn = leaf.rsplit("}.drawWithContent {", 1)
        self.assertIn("}.onGloballyPositioned { coordinates ->", placed)
        global_callback = placed.split("}.onGloballyPositioned { coordinates ->", 1)[1]
        self.assertIn("Snapshot.withoutReadObservation { placed(coordinates) }", global_callback)
        self.assertIn("val available = minOf(frame.availableHeight, clearance.availableHeight(frame.coordinates))", drawn)
        self.assertNotIn("painted[paintOffset] =", placed)
        self.assertNotIn("frame.drawn =", placed)
        self.assertLess(drawn.index("drawMarkdownInk(actual,"), drawn.index("frame.drawn = actual"))
        self.assertLess(drawn.index("frame.drawn = actual"), drawn.index("publication?.setPending"))
        layout = drawn.split("onTextLayout = {", 1)[1]
        self.assertIn("nativeResult.value = it", layout)
        self.assertIn("val rendered by nativeResult", frame)
        self.assertNotIn("publication?.setPending", layout)
        self.assertNotIn("frame.drawn =", layout)
        self.assertNotIn("painted[paintOffset] =", layout)

    def test_native_onplaced_receipt_does_not_subscribe_the_layout_to_draw_state(self):
        markdown = (CHAT.parent / "MessageMarkdown.kt").read_text()
        leaf = markdown.split("internal fun ClearanceText", 1)[1].split("internal fun TextLayoutResult.canPaintPrefixOf", 1)[0]
        callback = leaf.split("}.onPlaced { coordinates ->", 1)[1].split("}.onGloballyPositioned { coordinates ->", 1)[0]
        self.assertIn("Snapshot.withoutReadObservation { placed(coordinates) }", callback)
        self.assertNotIn("committed.placeRelative", callback)
        self.assertNotIn(".onPlaced(::placed)", leaf)
        self.assertIn("committed.placeRelative(0, 0)", leaf)
        self.assertIn("report = { publication?.setPending(owner, !it) }", leaf)
        self.assertIn("admit = { space -> frame.coordinates?.takeIf { it.isAttached }?.let { admitAt(it, space) } }", leaf)

    def test_wholly_offscreen_receipt_does_not_relax_visible_paint_or_other_owners(self):
        source = CLEARANCE.read_text()
        geometry = source.split("override fun whollyAboveViewport(", 1)[1].split("fun fits(", 1)[0]
        for token in ("!positioned || height <= 0", "viewportGeometry ?: return false",
                      "current.list?.takeIf { it.isAttached }", "current.viewport?.isAttached != true",
                      "coordinates?.takeIf { it.isAttached }", "list.boundsInWindow().top - list.positionInWindow().y",
                      "list.localPositionOf(leaf, Offset.Zero).y + height <= visibleTop"):
            self.assertIn(token, geometry)
        self.assertIn("viewportGeometry = placed.takeIf { attached }", source)
        self.assertIn("geometry = if (protect) placed else null", source)
        markdown = (CHAT.parent / "MessageMarkdown.kt").read_text()
        self.assertIn("report = { publication?.setPending(owner, !it) }", markdown)
        dispose = markdown.split("DisposableEffect(clearance, publication, owner) { onDispose {", 1)[1].split("} }", 1)[0]
        self.assertIn("owner.update(0)", dispose)
        self.assertIn("publication?.setPending(owner, false)", dispose)
        device = DEVICE.read_text().split("fun testUnpaintedLeafAboveViewportReleasesOnlyItsPendingReceipt()", 1)[1]
        device = device.split("fun testProtectedCodeViewport", 1)[0]
        for token in ("publication.setPending(otherOwner, true)", "publication.setPending(otherOwner, false)",
                      "assertFalse", "origin = (-120).dp", "origin = 240.dp", "origin = 0.dp"):
            self.assertIn(token, device)

    def test_code_and_workflow_placement_keep_closed_border_inside_admitted_height(self):
        code = (CHAT.parent / "MarkdownCodeReveal.kt").read_text()
        frame = code.split("private class MarkdownCodeViewportFrame", 1)[1].split("@Composable", 1)[0]
        self.assertIn("var coordinates: LayoutCoordinates? = null", frame)
        self.assertIn("var availableHeight by mutableStateOf(0f)", frame)
        self.assertNotIn("neverEqualPolicy", frame)
        workflow = (CHAT.parent / "WorkflowTimelineLayout.kt").read_text()
        surface = workflow.split("internal fun Modifier.streamingWorkflowSurface", 1)[1].split("internal fun Modifier.workflowInkClearance", 1)[0]
        self.assertIn("clipRect(bottom = height)", surface)
        self.assertIn("val surfaceSize = Size(size.width, height)", surface)
        self.assertIn("surfaceSize.width, surfaceSize.height, CornerRadius(corner)", workflow)
        self.assertIn("drawRoundRect(background, size = surfaceSize", surface)
        self.assertIn("Size(surfaceSize.width - stroke, surfaceSize.height - stroke)", surface)
        self.assertNotIn("Size(size.width - stroke, size.height - stroke)", surface)

    def test_glyph_regression_rejects_the_visual_edge_and_verifies_committed_complete_lines(self):
        device = DEVICE.read_text()
        for token in ("testShortTextDrawClearancePreservesGlyphButStopsAtSurface",
                      "testRunningPlainMarkdownKeepsFullGlyphAboveOriginalSafetyLine",
                      "testLongPlainMarkdownKeepsFullGlyphDuringFollowAndCompletion",
                      "drawText(p.layout, topLeft = p.at)", "O-10 demonstrably paints into the original O+8 safety gap",
                      "A painted trailing line must retain its complete reference glyph",
                      "The complete original safety gap, including its sides, must remain empty",
                      "assertNoSurfaceInk(host, shot)", "unsafeCandidates > 0",
                      "Detached plain text must not pull the reader back to the bottom",
                      "referenceBelow > 2", "Old O+8 draw boundary must demonstrably cut ink",
                      "assertEquals(candidate.layout.layoutInput, after.layout.layoutInput)"):
            self.assertIn(token, device)

    def test_plain_terminal_fixture_finishes_on_a_measured_unsafe_candidate(self):
        case = DEVICE.read_text().split('private fun exercisePlainTextSafety', 1)[1]
        self.assertIn('Box(Modifier.fillMaxSize().safeDrawingPadding()) {', case)
        self.assertIn('Box(Modifier.size(320.dp, 420.dp).background(Color.White).testTag("ink-wire-host"))', case)
        self.assertIn('hostNode.positionOnScreen.y >= safeTop', case)
        self.assertIn('WindowInsetsCompat.Type.systemBars() or', case)
        self.assertIn('WindowInsetsCompat.Type.displayCutout()', case)
        self.assertIn('assertEquals(320f * density, hostNode.size.width.toFloat(), .6f)', case)
        self.assertIn('assertEquals(420f * density, hostNode.size.height.toFloat(), .6f)', case)
        self.assertIn('val shot = inkShot(host, matcher, p, frame)', case)
        self.assertIn('0, shot.lost)', case)
        self.assertIn('pendingLeaves = glyphs.any { it.at.y + it.extent > safe + .01f }', case)
        self.assertIn('next == texts.last() && !completedWhileHeld && pendingLeaves', case)
        self.assertIn('Finish while a candidate is still behind the safety gate', case)
        self.assertIn('Completion cannot strand an unpainted candidate', case)

    def test_terminal_append_retains_only_its_measured_action_slot(self):
        source = CHAT.read_text()
        assistant = source.split('internal fun AssistantTurn(', 1)[1].split('private fun AssistantTextContent', 1)[0]
        self.assertIn('remember(actionTurn.actionKey, actionTurn.status == RunStatus.RUNNING, actionSlotOwner)', assistant)
        self.assertIn('mutableStateOf(0)', assistant)
        self.assertIn('val workflow = actionTurn.workflowContent()', assistant)
        self.assertIn('(workflow.leading + workflow.body + workflow.pending)', assistant)
        self.assertIn('.map { MarkdownTypingSource(it.itemId, it.text) }', assistant)
        self.assertIn('mutableStateOf(actionSlotSources)', assistant)
        intent = CHAT.with_name('ChatScrollIntent.kt').read_text()
        self.assertIn('val saved = rememberSaveable { mutableStateOf(true) }', intent)
        self.assertIn('remember(saved) { ChatScrollIntent(saved) }', intent)
        self.assertIn('val following: State<Boolean> get() = saved', intent)
        self.assertIn('val followBottom by scrollIntent.following', source)
        self.assertIn('LocalChatBottomFollowIntent provides scrollIntent.following', source)
        self.assertNotIn('LocalChatBottomFollowIntent provides followBottom', source)
        self.assertIn('else -> actionResponseVisible && generationComplete && revealSettled', assistant)
        self.assertIn('val appended = assistantActionSlotAppended(previousActionSlotSources, actionSlotSources)', assistant)
        self.assertIn('val retainDetachedSlot = appended && actionSlotOwner && actionSlotHeightPx > 0 &&', assistant)
        self.assertIn('!LocalChatBottomFollowIntent.current.value', assistant)
        self.assertIn('if (appended && !retainDetachedSlot) actionSlotHeightPx = 0', assistant)
        self.assertIn('if (!retainDetachedSlot || actionsVisible) previousActionSlotSources = actionSlotSources', assistant)
        self.assertIn('if (actionsVisible || reserveHistoryActionSlot) ReplyActionSlot(actions) { actions ->', assistant)
        helper = source.split('internal fun assistantActionSlotAppended(', 1)[1].split('@Composable', 1)[0]
        self.assertIn('markdownTypingAppends(previous, next) &&', helper)
        self.assertIn('next.sumOf { it.text.length.toLong() } > previous.sumOf { it.text.length.toLong() }', helper)
        self.assertIn('actionSlotOwner && actionTurn.status != RunStatus.RUNNING && actionSlotHeightPx > 0', assistant)
        self.assertIn('actionResponseVisible && (!generationComplete || !revealSettled || !showActions)', assistant)
        self.assertIn('Modifier.onSizeChanged { actionSlotHeightPx = it.height }', assistant)
        self.assertIn('else if (holdActionSlot)', assistant)
        self.assertIn('actionSlotHeightPx.toDp()', assistant)
        self.assertIn('generationComplete && revealSettled', assistant)
        reconnect = (CHAT.parent / 'ReconnectedAssistantTurn.kt').read_text()
        self.assertIn('actionSlotOwner = index == parts.parts.lastIndex', reconnect)

    def test_idle_viewport_cleanup_does_not_subscribe_to_each_scroll_layout(self):
        source = CHAT.read_text()
        cleanup = source.split('LaunchedEffect(listState, rowStructure, assistantOwnerKey)', 1)[1].split('\n    }', 1)[0]
        cache = cleanup.index('val cleanupCandidates = derivedStateOf')
        scan = cleanup.index('nestedStates.filter', cache)
        flow = cleanup.index('snapshotFlow {', scan)
        candidates = cleanup.index('val candidates = cleanupCandidates.value', flow)
        idle = cleanup.index('if (candidates.isEmpty()) return@snapshotFlow emptyList()', candidates)
        layout = cleanup.index('val layout = listState.layoutInfo', idle)
        self.assertLess(cache, scan)
        self.assertLess(scan, flow)
        self.assertLess(flow, candidates)
        self.assertLess(candidates, idle)
        self.assertLess(idle, layout)
        self.assertNotIn('layoutInfo', cleanup[:idle])
        self.assertNotIn('nestedStates.filter', cleanup[flow:layout])
        for token in ('!(key == assistantOwnerKey && followBottom)', 'viewport.bounded', '!viewport.migrating'):
            self.assertIn(token, cleanup[scan:flow])
        self.assertIn('candidates.mapNotNull', cleanup[layout:])
        collect = cleanup.split('.collect { offscreen ->', 1)[1]
        self.assertIn('(key != assistantOwnerKey || !followBottom) && viewport.bounded && !viewport.migrating', collect)
        self.assertIn('viewport.resetPosition()', collect)
        reset = CHAT.with_name('ChatTailTransfer.kt').read_text().split('fun resetPosition() {', 1)[1].split('}', 1)[0]
        for token in ('bounded = false', 'scrollOffset = 0f',
                      'viewportOffset = 0', 'boundaryDelta = 0f'):
            self.assertIn(token, reset)

    def test_waiting_phase_keeps_running_status_and_draws_real_body_coordinates(self):
        device = DEVICE.read_text()
        self.assertIn('status = if (running) RunStatus.RUNNING else RunStatus.COMPLETED,', device)
        self.assertIn('isStreaming = running && !waiting', device)
        for path in (CHAT, CHAT.with_name('ChatTailHandoff.kt'), CHAT.with_name('ChatAnchorMotion.kt'),
                     CHAT.with_name('ChatHistoryPlacement.kt'), CHAT.with_name('ChatSendPlacement.kt')):
            self.assertNotIn('RunStatus.WAITING_USER', path.read_text(), path.name)
        for token in ('testWaitingUserRetainsLiveViewportAndEveryDrawnReadingAnchor',
                      'testWaitingUserStartsBoundedAndExplicitBottomKeepsItsViewport',
                      'body.positionInRoot().y', 'anchor.positionInRoot().y',
                      'WAITING_USER must not take terminal unwrap', 'Completion still unwraps'):
            self.assertIn(token, device)
        measure = DEVICE.with_name('ChatMessageListMeasurePhaseTest.kt').read_text()
        self.assertIn('The actual body must use the same transform in every draw', measure)
        self.assertIn('A follow gate cannot expose half a placed transform', measure)

    def test_unbounded_placement_does_not_observe_unused_item_origin(self):
        source = CHAT.read_text()
        viewport = source.split('internal fun StreamingTailContainer(', 1)[1].split('internal fun ChatMessageList(', 1)[0]
        placement = viewport.split('layout(viewport.width, contentHeight)', 1)[1]
        self.assertIn('val origin = if (!state.bounded) null else {', placement)
        # The bounded origin comes from this placement pass, so a same-frame list scroll cannot leave q one line stale.
        self.assertIn('list.localPositionOf(placed, Offset.Zero).y else state.itemOrigin', placement)
        self.assertIn('val placed = coordinates?.takeIf { it.isAttached }', placement)
        self.assertIn('state.viewportOffset = q', placement)
        self.assertIn('viewport.placeRelative(0, q)', placement)
        self.assertIn('list.localPositionOf(coordinates, Offset.Zero).y', viewport)

    def test_occlusion_clearance_uses_the_same_bounded_frame_motion(self):
        source = CHAT.read_text()
        follow = CHAT.with_name('ChatFollowDriver.kt').read_text()
        self.assertIn('override val clearancePx get() = currentFollowClearancePx', source)
        self.assertIn('override val occlusionPx get() = currentOcclusionPx', source)
        self.assertIn("val visibleBottom = layout.viewportEndOffset - occlusionPx - clearancePx", follow)
        self.assertIn("val frameVisibleBottom = frameLayout.viewportEndOffset - occlusionPx - clearancePx", follow)
        self.assertIn("val currentFollowClearancePx by rememberUpdatedState(with(density) { tailClearance.roundToPx() })", source)
        self.assertIn("bottom = composerBottomInset + tailClearance", source)
        self.assertIn("val obscuredTail = (last.offset + last.size - visibleBottom).coerceAtLeast(0)", follow)
        self.assertIn("(last.offset + last.size - visibleBottom).coerceAtLeast(0)", follow)
        self.assertIn("(frameLast.offset + frameLast.size - frameVisibleBottom).coerceAtLeast(0)", follow)
        self.assertIn("val followDistance = maxOf(overflow.toFloat(), obscuredTail.toFloat())", follow)
        self.assertIn("val frameFollowDistance = maxOf(frameOverflow.toFloat(), frameObscuredTail.toFloat())", follow)
        self.assertIn("delta = motion.step(frameFollowDistance, frameTimeNanos, densityScale, continuous = viewport.textClearance.typingPending)", " ".join(follow.split()))
        self.assertNotIn("delta = maxOf(", follow)
        self.assertIn("while (canFollow())", follow)
        self.assertIn("withFrameNanos { frameTimeNanos ->", follow)
        self.assertIn("track.scrollBy(delta)", follow)

    def test_next_line_space_uses_real_paint_height_and_only_short_following_extent(self):
        source = CHAT.read_text()
        clearance = CLEARANCE.read_text().split('internal class StreamingTextClearance : TableViewportBounds, FollowPacing {', 1)[1]
        for token in ('if (!following) return 0', 'lineSpace.values.maxOrNull()',
                      'contentHeight <= viewportHeight - it',
                      'it.height > availableHeight(it.viewport) + it.offset + .01f'):
            self.assertIn(token, clearance)
        self.assertNotIn('lineSpace.values.sum()', clearance)
        viewport = source.split('internal fun StreamingTailContainer(', 1)[1].split('internal fun ChatMessageList(', 1)[0]
        # Placement and ancestor movement both publish the current *painted* height.
        for edge in ('.onPlaced { viewport ->', '.onGloballyPositioned { viewport ->'):
            callback = viewport.split(edge, 1)[1].split('}', 1)[0]
            self.assertEqual('publishViewport(viewport)', callback.strip())
        publish = viewport.split('fun publishViewport(viewport: LayoutCoordinates) {', 1)[1].split('\n    }', 1)[0]
        self.assertIn('val protect = preserveTextClearance && protectClearance() && followIntent()', publish)
        self.assertIn('state.textClearance.update(list, viewport, offset, inset, state.paintHeight, protect, !followingCatchup,', publish)
        self.assertNotIn('state.contentHeight', publish)
        for token in ('state.paintHeight = body.height', 'val extent = body.height + reserve + handoff', 'state.contentHeight = extent',
                      'state.bounded && preserveTextClearance && follows() && protectClearance() && followIntent()',
                      'val y = -state.scrollOffset.roundToInt()', 'if (moveLayer) body.placeRelativeWithLayer(0, y) else body.placeRelative(0, y)'):
            self.assertIn(token, viewport)

    def test_visible_reply_start_gives_the_original_scroll_to_the_whole_list(self):
        source = CHAT.read_text()
        inner = source.split('val innerScroll = rememberScrollableState', 1)[1].split('val consumed = old', 1)[0]
        check = inner.split('val old = state.scrollOffset', 1)[1].split('state.scrollOffset = (old - delta)', 1)[0]
        for gate in ('old.roundToInt() == state.viewportOffset', '!followIntent()', '!state.migrating',
                     'state.boundaryDelta == 0f', 'rowStartVisible()', 'return@rememberScrollableState 0f'):
            self.assertIn(gate, check)
        for op in ('stopScroll(', 'dispatchRawDelta(', 'state.bounded =', 'scrollToItem(', 'relayTopEdge('):
            self.assertNotIn(op, check)
        owner = source.split('rowStartVisible = {', 1)[1].split('relayTopEdge =', 1)[0]
        self.assertIn('it.key == turn.listKey', owner)
        self.assertIn('it.offset >= visibleTop(layout)', owner)
        self.assertIn('relayTopEdge = { relayTailTopEdge(turn.listKey, viewportState, it) }', source)
        self.assertIn('tailHandoff.relayTopEdge(key, viewport, remainder)', source)
        handoff = CHAT.with_name('ChatTailHandoff.kt').read_text()
        relay = handoff.split('fun relayTopEdge(', 1)[1].split('\n    }', 1)[0]
        self.assertLess(relay.index('key != assistantKey || viewportFor(key) !== viewport'), relay.index('viewport.startRelay()'))
        device = (DEVICE.parent / 'ChatRevisitedAvatarScrollTest.kt').read_text()
        self.assertIn('testSwipeOnPartlyVisibleReplyKeepsEarlierMessageAndFirstLineTogether', device)
        self.assertIn('host.captureToImage().toPixelMap()', device)
        self.assertIn('gap, draw.row - draw.above', device)
        self.assertIn('draw.stripe', device)

    def test_bounded_viewport_preserves_extent_and_aligns_real_content_same_measure(self):
        source = CHAT.read_text()
        viewport = source.split("internal fun StreamingTailContainer(", 1)[1].split("internal fun ChatMessageList(", 1)[0]
        for token in ("maxHeight = Constraints.Infinity", "state.paintHeight = body.height", "val extent = body.height + reserve + handoff", "state.contentHeight = extent",
                      "val contentHeight = state.contentHeight",
                      "minOf(extent, currentViewportHeight)", "state.contentHeight - visibleHeight",
                      "state.bounded && following && !state.followCatchup", "state.maxOffset.toFloat()",
                      "val y = -state.scrollOffset.roundToInt()", "if (moveLayer) body.placeRelativeWithLayer(0, y) else body.placeRelative(0, y)",
                      "layout(viewport.width, contentHeight)", "Modifier.onPlaced",
                      "list.localPositionOf(coordinates, Offset.Zero).y",
                      "viewport.placeRelative(0, q)", "state.scrollOffset = (old - delta).coerceIn",
                      "ScrollAxisRange(", "state.viewportOffset.coerceIn(0, state.maxOffset)"):
            self.assertIn(token, viewport)
        self.assertNotIn("BottomFollowMotion()", viewport)
        self.assertNotIn("listState.layoutInfo", viewport)
        self.assertIn("bodyDocumentOwner != null -> 28.dp", source)
        binding, handoff, migration = _terminal_handoff(source)
        for token in ('override fun assistantFor(key: String) = currentAssistants[key]',
                      'override fun receiptFor(viewport: StreamingTailViewport) = viewport.receipt',
                      'override val following get() = followBottom',
                      'override val anchored get() = disclosureViewport.active != null'):
            self.assertIn(token, binding)
        self.assertIn('fun terminalRow() = assistantFor(key)?.takeIf { it.listKey == key && it.status != RunStatus.RUNNING }', migration)
        ready, wait = migration.split('fun ready(row: ChatTurnUi.Assistant)', 1)[1].split('suspend fun awaitSettled()', 1)
        self.assertIn('val receipt = receiptFor(viewport) return receipt.readyFor(row) && receipt.revealedFor(row)',
                      ' '.join(ready.split()))
        wait = wait.split('\n        }', 1)[0]
        self.assertIn('while (current() && viewport.bounded) {', wait)
        self.assertIn('if (ready(terminalRow() ?: return false) && (!following || !anchored &&', wait)
        stop = handoff.split('private suspend inline fun stopBoth(', 1)[1].split('\n    }', 1)[0]
        self.assertIn('track.stopScroll(MutatePriority.PreventUserInput)', stop)
        delta = migration.index('val delta = tailTransferDelta(viewport.scrollOffset.roundToInt(), viewport.viewportOffset)')
        self.assertLess(migration.index('if (!stopBoth(viewport)'), delta)
        unwrap = migration.index('if (!move.unwrap()) return')
        landing = migration.index('track.scrollToItem(index, offset + delta)')
        self.assertIn('val index = track.firstVisibleItemIndex', migration[delta:unwrap])
        self.assertIn('val offset = track.firstVisibleItemScrollOffset', migration[delta:unwrap])
        self.assertEqual('if (!move.unwrap()) return', migration[unwrap:landing].strip())
        exact = CHAT.with_name('ChatRequestPlacement.kt').read_text().split("if (liveTarget >= 0) {", 1)[1].split("} else if (followBottom", 1)[0]
        self.assertIn('nestedTail.resetPosition()', exact)
        reset = CHAT.with_name('ChatTailTransfer.kt').read_text().split('fun resetPosition() {', 1)[1].split('}', 1)[0]
        self.assertIn('viewportOffset = 0', reset)
        self.assertIn('scrollOffset = 0f', reset)
        self.assertIn("track.animateScrollToItem(liveTarget)", exact)

    def test_short_growth_does_not_use_partial_height_as_an_internal_follow_target(self):
        source = CHAT.read_text()
        viewport = source.split("internal fun StreamingTailContainer(", 1)[1].split("internal fun ChatMessageList(", 1)[0]
        self.assertIn("layout(body.width, height) {", viewport)
        measure = viewport.split("onViewportMeasure?.invoke()", 1)[1].split("layout(body.width, height) {", 1)[0]
        self.assertEqual(1, measure.count("viewportHeight()"))
        self.assertIn("val currentViewportHeight = viewportHeight().coerceAtLeast(1)", measure)
        self.assertIn("minOf(extent, currentViewportHeight)", measure)
        self.assertNotIn("state.itemOrigin", measure)
        self.assertNotIn("val followOffset = (body.height - viewportHeight()", viewport)
        placement = viewport.split("layout(viewport.width, contentHeight)", 1)[1]
        # The only inner write advances an already capped end; short growth never offsets its content.
        capped = measure.split("previousHeight >= currentViewportHeight && state.maxOffset > 0 &&", 1)
        self.assertEqual(2, len(capped))
        self.assertNotIn("state.scrollOffset =", capped[0])
        self.assertEqual(2, capped[1].count("state.scrollOffset ="))
        # The second write only clamps shrinking content to its smaller end; it never advances an offset.
        self.assertIn("} else if (state.bounded && growth < 0 && state.maxOffset > 0) {", capped[1])
        self.assertIn("state.scrollOffset = state.scrollOffset.coerceAtMost(state.maxOffset.toFloat())", capped[1])
        self.assertEqual(1, placement.count("val following = follows()"))
        self.assertIn("val followOffset = if (state.contentHeight > viewport.height) maximum else 0", placement)
        self.assertIn("val maximum = if (state.bounded) (state.contentHeight - visibleHeight).coerceAtLeast(0) else 0", placement)
        self.assertLess(placement.index("val origin ="), placement.index("val maximum ="))
        self.assertNotIn("if (follows()", placement)
        self.assertIn("state.scrollOffset = if (state.bounded && following && !state.followCatchup) followOffset.toFloat()", placement)
        self.assertLess(placement.index("state.scrollOffset = if"), placement.index("state.viewportOffset = q"))
        self.assertLess(placement.index("state.viewportOffset = q"), placement.index("viewport.placeRelative(0, q)"))
        self.assertNotIn("if (state.bounded && follows()) maximum.toFloat()", viewport)
        self.assertIn("clipRect(top = clipTop, bottom = clipBottom)", viewport)
        self.assertIn("state.viewportOffset.coerceIn(0, state.maxOffset)", viewport)
        device = DEVICE.read_text()
        for token in ("testAppendingShortWorkflowKeepsIdentityAndHeaderUnclippedInEveryFrame",
                      "shortWorkflow(count)", "reply-identity:", "work-process-header",
                      "range.value()", "node.boundsInRoot.height", "node.size.height.toFloat()",
                      "node.positionInRoot.y", "assertVerticallyUnclipped(node, tag)",
                      "testSemanticVisibilityProbeDistinguishesPaddingFromTopClipping",
                      "complete.size.height > complete.layoutInfo.coordinates.size.height",
                      "clipped.boundsInRoot.height < clipped.size.height - 1f",
                      "failure is junit.framework.AssertionFailedError", "neighbor.boundsInRoot.bottom",
                      "The outer follower must actually reveal each new tool"):
            self.assertIn(token, device)

    def test_following_catchup_retains_new_text_and_card_pixel_regression(self):
        device = DEVICE.with_name("ChatMessageListMeasurePhaseTest.kt").read_text()
        case = device.split("fun testFollowingCatchupKeepsGrowingCardAndLastLineInsidePhysicalSafeEdge()", 1)[1].split("fun testCurrentPlacementOrigin", 1)[0]
        for token in ("state.followCatchup && following && protect", "state.scrollOffset", "state.viewportOffset",
                      "text.bottom > viewport.bottom", "card.bottom < safeBottom", "repeat(3)",
                      "WorkProcessCard(", "missingText", "missingBorder", "clearanceInk", "failures.isEmpty()"):
            self.assertIn(token, case)
        source = CHAT.read_text()
        drawing = source.split(".drawWithContent {", 1)[1].split(".scrollable", 1)[0]
        self.assertIn("val bounded = state.bounded", drawing)
        self.assertIn("val followingCatchup = bounded && state.followCatchup && followIntent()", drawing)
        self.assertIn("followIntent: () -> Boolean = follows", source)
        self.assertIn("followIntent = { turn.listKey == assistantOwnerKey && followBottom }", source)
        self.assertIn("protect && !followingCatchup", drawing)
        self.assertIn("minOf(size.height, bottom) else bottom", drawing)

    def test_real_disclosure_gate_samples_safe_tail_in_the_captured_frame(self):
        device = DEVICE.with_name("ChatMessageListMeasurePhaseTest.kt").read_text()
        case = device.split("fun testRealDisclosureGateCannotClipSafeTailWithNonzeroFollowTransform()", 1)[1].split("fun testCurrentPlacementOrigin", 1)[0]
        for token in ("ChatConversationLayers(", "ChatMessageList(", "ChatTurnMapper.map(",
                      "LocalWorkflowDisclosureContext.current?.viewport", "work-process-header",
                      "performSemanticsAction", "follow=true canFollow=false", "catchup=true",
                      'number(diagnostic, "a") <= 1f', 'number(diagnostic, "q") <= 1f',
                      'physical("chat-stream-viewport:${turn().listKey}")',
                      "end.bottom > safeBottom + 1f", "sampleY <= viewport.bottom + 1f",
                      "ChatTailClearance.value * pixelsPerDp", "eligibleFrames > 0",
                      "color.red > .9f && color.blue > .9f && color.green < .1f", "failures.isEmpty()"):
            self.assertIn(token, case)
        self.assertNotIn('chat-stream-viewport:gate-tail', case)
        capture = case.index('val image = captureScreenNode(')
        diagnostic = case.index('val diagnostic = geometry()', capture)
        gate = case.index('if (!diagnostic.contains(', diagnostic)
        geometry = case.index('val end = physical(', gate)
        eligible = case.index('eligibleFrames++', geometry)
        sample = case.index('val color = pixels[', eligible)
        self.assertLess(capture, diagnostic)
        self.assertLess(diagnostic, gate)
        self.assertLess(gate, geometry)
        self.assertLess(geometry, eligible)
        self.assertLess(eligible, sample)

    def test_padded_inner_clip_keeps_the_real_list_top_without_moving_layout(self):
        source = CHAT.read_text()
        self.assertIn("contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = headerTopInset + 11.dp", source)
        self.assertIn("11.dp.roundToPx() + currentFollowClearancePx", source)
        device = DEVICE.read_text()
        for token in ('testTag("follow-window-host")', 'captureToImage().toPixelMap()',
                      'for (y in listOf(1, edge - 2))', 'pixels[x, edge + 2]',
                      'Moving the clip must not move the document',
                      'state.textClearance.whollyAboveViewport(leaf, leaf.size.height)'):
            self.assertIn(token, device)

    def test_passive_restore_has_one_anchor_even_if_the_live_window_arrived_first(self):
        chat = CHAT.read_text()
        init = chat.split("appliedRows.prepareViewports(windowRows)", 1)[1].split("if (initialQuestionContent)", 1)[0]
        self.assertIn("viewportRestore != null && scrollRequest?.serial != consumedScrollSerial", init)
        self.assertIn("StreamingTailViewport(turn.status == RunStatus.RUNNING && followBottom && !restoringAnchor)", init)
        placement = CHAT.with_name('ChatRequestPlacement.kt').read_text()
        restore = placement.split("if (passive != null)", 1)[1].split("request = passive.copy", 1)[0]
        landing = restore.index("track.scrollToItem(requestedIndex, restoreOffset)")
        release = restore.index("val restoredTail = viewport")
        self.assertLess(restore.index("if (requestedIndex >= 0)"), release)
        self.assertLess(restore.index("scrollIntent.restoreAnchor()"), release)
        self.assertIn('fun restoreAnchor() { saved.value = false }', CHAT.with_name('ChatScrollIntent.kt').read_text())
        self.assertIn('restoredTail.resetPosition()', restore[release:landing])
        release_body = CHAT.with_name('ChatTailTransfer.kt').read_text().split('fun resetPosition() {', 1)[1].split('}', 1)[0]
        for reset in ("bounded = false", "boundaryDelta = 0f", "viewportOffset = 0", "scrollOffset = 0f"):
            self.assertIn(reset, release_body)
        self.assertNotIn("withFrameNanos", restore[release:landing])
        self.assertNotIn("nextFrame", restore[release:landing])
        self.assertLess(landing, restore.index("position.placed(passive)"))
        self.assertIn("request = passive.copy(listKey = null, ownerMessageId = null, viewportOffsetPx = null, followBottom = true)", placement)

    def test_protected_drawing_caps_current_frame_without_clipping_manual_backdrop(self):
        source = CHAT.read_text()
        viewport = source.split("internal fun StreamingTailContainer(", 1)[1].split("internal fun ChatMessageList(", 1)[0]
        self.assertIn("val followingCatchup = state.bounded && state.followCatchup && followIntent()", viewport)
        self.assertIn("val clipBottom = if (protect && !followingCatchup) minOf(size.height, bottom) else bottom", viewport)
        self.assertIn("val bounded = state.bounded", viewport)
        self.assertIn("val clipTop = if (bounded && list != null && viewport != null)", viewport)
        self.assertIn("val listTop = list.boundsInWindow().top - viewport.positionInWindow().y", viewport)
        self.assertIn("listTop.coerceIn(-state.viewportOffset.toFloat(), 0f)", viewport)
        self.assertIn("clipRect(top = clipTop, bottom = clipBottom)", viewport)
        self.assertIn("internal val ChatTailClearance = 8.dp", source)
        device = DEVICE.read_text()
        for token in ("testProtectedTailClipsItsOwnBottomButManualReadingKeepsBackdrop",
                      "sampleBelowViewport()", "protectBottom = false", "protectBottom = true",
                      "inside.red < .1f", "clipped.red > .9f", "manual.red < .1f",
                      "protectedAgain.red > .9f"):
            self.assertIn(token, device)

    def test_short_to_long_growth_exercises_partial_viewport_before_outer_catchup(self):
        source = DEVICE.read_text()
        case = source.split("fun testShortReplyGrowingPastViewportKeepsTailPinnedDuringOuterCatchup()", 1)[1].split("fun testContinuousEveryFrameGrowth", 1)[0]
        for token in ("height = 120.dp", "height = 900.dp", "tailTop() > 40f * density",
                      "ui.mainClock.autoAdvance = false", "repeat(24)", "frame()",
                      'ui.onNodeWithTag("occlusion-tail").assertIsDisplayed()', "assertTailClearance()",
                      "ChatTailClearance.value, (composer.top - bottom) / density", "observedPartialViewport",
                      "finally", "ui.mainClock.autoAdvance = true"):
            self.assertIn(token, case)

    def test_short_growth_aligns_outer_geometry_before_drawing_without_inner_crop(self):
        source = CHAT.read_text()
        correction = CHAT.with_name('ChatFollowCorrection.kt').read_text().split('fun correctFollowClearance() {', 1)[1]
        for token in ("val shortBoundedTail = nestedTail.bounded && tailKey == assistantKey",
                      "nestedTail.contentHeight <= layout.viewportSize.height", "11.dp.roundToPx() + clearancePx",
                      "val protectMeasuredTail = shortBoundedTail || boundedTerminalReveal || viewportCorrection",
                      "if (!protectMeasuredTail && (activeTail?.status == RunStatus.RUNNING || nestedTail.bounded)) return",
                      "val tailClearance = clearancePx",
                      "dispatchRawDelta", "remeasurement.forceRemeasure()", "!authority.canFollowBottom()",
                      "protectMeasuredTail && last.size != nestedTail.contentHeight", "layout = track.layoutInfo"):
            self.assertIn(token, correction)
        self.assertNotIn("nestedTail.migrating || nestedTail.followCatchup", correction)
        self.assertIn("if (nestedTail.followCatchup && !viewportCorrection && !boundedTerminalReveal) return", correction)
        self.assertIn("if (!protectMeasuredTail && pending", correction)
        self.assertIn("projected(activeTail)", correction)
        self.assertIn("!settled(activeTail)", correction)
        self.assertIn("activeTail.status != RunStatus.RUNNING", correction)
        self.assertLess(correction.index("if (protectMeasuredTail && last.size"), correction.index("if (!track.canScrollForward) {"))
        device = DEVICE.read_text()
        case = device.split("fun testShortReplyGrowingPastViewportKeepsTailPinnedDuringOuterCatchup()", 1)[1].split("fun testManualReadingDrawsThrough", 1)[0]
        for token in ("for (shortHeight in listOf(160, 200))", "height = shortHeight.dp",
                      "shortViewport.config[SemanticsProperties.VerticalScrollAxisRange].value()",
                      "ChatTailClearance.value, (composer.top - shortBottom) / density"):
            self.assertIn(token, case)

    def test_viewport_republication_tracks_clip_inputs_without_republishing_unchanged_placement(self):
        source = CHAT.read_text()
        state = source.split("internal class StreamingTailViewport(", 1)[1].split("@Composable", 1)[0]
        placed = state.split("fun placedViewport(", 1)[1].split("    var anchorCorrection", 1)[0]
        for token in ("list: LayoutCoordinates?", "list?.takeIf { it.isAttached }",
                      "coordinates.isAttached && attachedList != null",
                      "attachedList.localPositionOf(coordinates, Offset.Zero).y else null",
                      "Placement(coordinates.size, attachedList?.size, top)",
                      "placedCoordinates !== coordinates || placedList !== attachedList || viewportPlacement != placement"):
            self.assertIn(token, placed)
        guarded = placed.split("if (placedCoordinates !== coordinates", 1)[1]
        self.assertEqual(1, placed.count("viewportCoordinates = coordinates"))
        self.assertIn("viewportCoordinates = coordinates", guarded)
        self.assertNotIn("positionInWindow", placed)
        viewport = source.split("internal fun StreamingTailContainer(", 1)[1].split("internal fun ChatMessageList(", 1)[0]
        for callback in (".onPlaced { viewport ->", ".onGloballyPositioned { viewport ->"):
            body = viewport.split(callback, 1)[1].split("            }", 1)[0]
            self.assertIn("publishViewport(viewport)", body)
        self.assertTrue(placed.strip().endswith("return top\n    }"))
        self.assertNotIn("return viewportPlacement", placed)
        self.assertNotIn("state.viewportCoordinates = viewport", viewport)

    def test_drawing_clip_protects_follow_clearance_but_retains_detached_backdrop(self):
        source = CHAT.read_text()
        viewport = source.split("internal fun StreamingTailContainer(", 1)[1].split("internal fun ChatMessageList(", 1)[0]
        drawing = viewport.split(".drawWithContent {", 1)[1].split(".scrollable", 1)[0]
        self.assertIn("import androidx.compose.runtime.neverEqualPolicy", source)
        self.assertIn("var viewportCoordinates by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf<LayoutCoordinates?>(null, neverEqualPolicy()))", source)
        self.assertIn(".onPlaced { viewport ->\n                publishViewport(viewport)", viewport)
        self.assertIn("val bounded = state.bounded", drawing)
        self.assertIn("val needsCoordinates = bounded || protect || tracing", drawing)
        self.assertIn("val list = if (needsCoordinates) listCoordinates()?.takeIf { it.isAttached } else null", drawing)
        self.assertIn("val viewport = if (needsCoordinates) state.viewportCoordinates?.takeIf { it.isAttached } else null", drawing)
        self.assertIn("val bottom = if ((bounded || protect) && list != null && viewport != null)", drawing)
        geometry = drawing.split("val actualTop = ", 1)[1].split("} else size.height", 1)[0]
        self.assertEqual(
            "list.localPositionOf(viewport, Offset.Zero).y "
            "(list.size.height - actualTop - if (protect) drawClearance() else 0).coerceAtLeast(0f)",
            " ".join(geometry.split()),
        )
        self.assertIn("clipRect(top = clipTop, bottom = clipBottom)", drawing)
        self.assertNotIn(".clipToBounds()", viewport)
        device = DEVICE.read_text()
        case = device.split("fun testManualReadingDrawsThroughClearanceInsteadOfExposingPageBackground()", 1)[1].split("fun testContinuousEveryFrameGrowth", 1)[0]
        for token in ("manualNonzeroPosition()", "painted = true", "sampleY > viewport.boundsInRoot.bottom",
                      "composer.top - ChatTailClearance.value * .5f * density", "captureToImage().toPixelMap()",
                      "color.red < .1f", "color.green > .9f", "color.blue > .9f"):
            self.assertIn(token, case)

    def test_full_extent_invalidates_outer_measure_and_exact_ownership_survives_consumption(self):
        source = CHAT.read_text()
        self.assertIn("var contentHeight by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, androidx.compose.runtime.mutableIntStateOf(0))", source)
        self.assertIn("state.paintHeight = body.height", source)
        self.assertIn("val extent = body.height + reserve + handoff", source)
        self.assertIn("state.contentHeight = extent", source)
        self.assertIn("val contentHeight = state.contentHeight", source)
        self.assertNotIn("StreamingTailContentHeight", source)
        self.assertIn("layout(viewport.width, contentHeight)", source)
        self.assertIn("val requestTouchEpoch by rememberUpdatedState(remember(scrollRequest?.serial) { touchEpoch })", source)
        self.assertIn('val exactNavigationOwnsScroll by rememberUpdatedState( '
                      '(scrollRequest?.messageId != null || scrollRequest?.listKey != null) && touchEpoch == requestTouchEpoch)',
                      ' '.join(source.split()))
        binding, handoff, migration = _terminal_handoff(source)
        getters = {line.strip() for line in binding.splitlines()}
        for name, value in (('active', 'pageActive'), ('resumed', 'scrollResumed'), ('retaining', 'currentRetainingRows'),
                            ('gesture', 'touchEpoch'), ('visit', 'resumeFollowEpoch'), ('serial', 'currentScrollSerial'),
                            ('consumed', 'consumedScrollSerial'), ('exactNavigation', 'exactNavigationOwnsScroll'),
                            ('physicalKey', 'currentTailKey'), ('assistantKey', 'assistantOwnerKey')):
            self.assertIn(f'override val {name} get() = {value}', getters)
        self.assertIn('private fun available() = active && resumed && !retaining && serial == consumed', handoff)
        self.assertIn('private fun owns(epoch: TailHandoffEpoch) = available() && gesture == epoch.gesture && '
                      'visit == epoch.visit && serial == epoch.serial', ' '.join(handoff.split()))
        self.assertIn('fun current() = owns(epoch) && !exactNavigation && tail === viewport && physicalKey == key && '
                      'assistantKey == key && viewportFor(key) === viewport', ' '.join(migration.split()))
        self.assertIn('while (current() && viewport.bounded)', migration)
        self.assertEqual(2, migration.count('if (!awaitSettled()) return'))
        # Each suspension must revalidate the same bounded owner, not merely the request serial.
        self.assertIn('if (!stopBoth(viewport) { current() && viewport.bounded && terminalRow() != null }) return', migration)
        self.assertIn('override suspend fun stopInner(viewport: StreamingTailViewport, priority: MutatePriority) { '
                      'viewport.scroller?.stopScroll(priority)', ' '.join(binding.split()))
        stop = handoff.split('private suspend inline fun stopBoth(', 1)[1].split('\n    }', 1)[0]
        self.assertEqual(2, stop.count('stillOwns()'))
        self.assertIn('stopInner(viewport, MutatePriority.PreventUserInput) if (!stillOwns()) return false '
                      'track.stopScroll(MutatePriority.PreventUserInput) return stillOwns()', ' '.join(stop.split()))

    def test_exact_navigation_blocks_history_expansion_and_supplement_resume(self):
        source = CHAT.read_text()
        self.assertIn('val recentWindowPlacement = remember(listState, scrollRequest.serial) { RecentWindowPlacement(turns.size) }', source)
        self.assertIn('recentWindowPlacement.expand(listMotion, turns, tailIndex, currentTailKey, '
                      'touchEpoch, requestTouchEpoch, exactNavigationOwnsScroll, ::canFollowBottom,', ' '.join(source.split()))
        history = CHAT.with_name('ChatHistoryPlacement.kt').read_text().split('class RecentWindowPlacement(', 1)[1]
        expand = history.split('inline fun expand(', 1)[1].split('\n    }', 1)[0]
        guard = expand.index('if (expanded && touchEpoch == requestTouchEpoch && !exactNavigationOwnsScroll &&')
        self.assertLess(guard, expand.index('listMotion.requestScrollToItem(tailIndex,'))
        occupied = source.split('sendWindow.resumeSupplement(request, scrollIntent,', 1)[1].split('near = {', 1)[0]
        self.assertIn('occupied = { anchor ->', occupied)
        self.assertIn('exactNavigationOwnsScroll || navigation.anchor != null || navigation.active ||', occupied)
        self.assertIn('currentScrollSerial != consumedScrollSerial', occupied)
        send = CHAT.with_name('ChatSendPlacement.kt').read_text()
        resume = send.split('fun SendWindow.resumeSupplement(', 1)[1].split('\n}', 1)[0]
        guard = resume.index('!available() || occupied(anchor) ||')
        self.assertLess(resume.index('return false', guard), resume.index('intent.acceptSend()'))

    def test_assistant_identity_retains_viewports_when_physical_tail_changes(self):
        source = CHAT.read_text()
        for token in ("val rowViewports = remember(rowStructure)", "appliedRows.prepareViewports(windowRows)",
                      "mutableStateOf(rowViewports, androidx.compose.runtime.referentialEqualityPolicy())",
                      "appliedRows.commit(rowBasis, rowViewports, workflowAdmissions)", "rowViewports[tailOwner]",
                      "val currentNestedTail by rememberUpdatedState(nestedTail)",
                      "val handoffEpoch = TailHandoffEpoch(touchEpoch, resumeFollowEpoch, scrollRequest?.serial)",
                      "val terminalOwner = tailOwner?.takeIf { tailAssistant?.status != RunStatus.RUNNING }",
                      "val viewportState = nestedStates[turn.listKey]",
                      "turn.listKey == assistantOwnerKey && followBottom"):
            self.assertIn(token, source)
        effects = ' '.join(source[source.index('val handoffEpoch ='):].split())
        self.assertIn('LaunchedEffect(boundaryRequests, rowStructure, handoffEpoch, pageActive, scrollResumed, retainingRows) { '
                      'tailHandoff.transferEdges(boundaryRequests, handoffEpoch)', effects)
        self.assertIn('LaunchedEffect(nestedTail, currentTailKey, rowStructure, terminalOwner, handoffEpoch, '
                      'consumedScrollSerial, pageActive, scrollResumed, retainingRows) { '
                      'val key = terminalOwner ?: return@LaunchedEffect tailHandoff.settleTerminal(key, nestedTail, handoffEpoch)', effects)
        binding, handoff, migration = _terminal_handoff(source)
        self.assertIn('override val tail get() = currentNestedTail', binding)
        inputs = source.split('val inputs = object : PlacementInputs {', 1)[1].split('\n        }', 1)[0]
        for owner in (binding, inputs):
            self.assertIn('override fun viewportFor(key: String) = nestedStates[key]', owner)
        self.assertIn('tail === viewport && physicalKey == key && assistantKey == key && viewportFor(key) === viewport',
                      ' '.join(migration.split()))
        self.assertIn('if (!stopBoth(viewport) { current() && viewport.bounded && terminalRow() != null }) return', migration)
        self.assertIn('val move = viewport.beginTransfer() ?: return', migration)
        self.assertIn('if (!move.owns || !current() || !ready(terminalRow() ?: return)) return', migration)
        transfer = CHAT.with_name('ChatTailTransfer.kt').read_text()
        self.assertIn('if (unwrapped && !committed) bounded = true', transfer)
        self.assertIn('if (!owns) return', transfer)
        edges = handoff.split('suspend fun transferEdges(', 1)[1].split('\n    }', 1)[0]
        self.assertIn('fun current() = owns(epoch) && !following && viewportFor(key) === viewport', edges)
        self.assertIn('if (!stopBoth(viewport) { move.owns && viewport.bounded && current() }) return', edges)
        self.assertEqual(2, handoff.count('move.close()'))
        for path, commit in ((migration, 'if (move.placed(payBoundary = false))'), (edges, 'move.placed(payBoundary = true)')):
            unwrap = path.index('if (!move.unwrap()) return')
            landing = path.index('track.scrollToItem(index, offset + delta)')
            self.assertLess(unwrap, landing)
            self.assertLess(landing, path.index(commit))
            self.assertIn('if (!move.owns || !current()', path[landing:path.index(commit)])
            self.assertLess(path.index(commit), path.index('} finally {'))
            self.assertIn('} finally { move.close() }', ' '.join(path.split()))
        self.assertIn('innerOffset - viewportOffset - remainder', transfer)
        placement = CHAT.with_name('ChatRequestPlacement.kt').read_text()
        exact = placement.split('if (liveTarget >= 0) {', 1)[1].split('} else if (followBottom', 1)[0]
        for token in ('if (key != requestSlot?.key)', 'viewportFor(key)?.let', 'viewportFor(key) !== nestedTail'):
            self.assertIn(token, exact)
        bindings = CHAT.with_name("ChatRowBindings.kt").read_text()
        prepare, commit = bindings.split("fun prepareViewports(", 1)[1].split("fun commit(", 1)
        self.assertIn("put(turn.listKey, viewports[turn.listKey] ?: create(turn))", prepare)
        self.assertNotIn("viewports =", prepare)
        self.assertIn("viewports = members", commit)
        self.assertNotIn("val nestedTail = remember(currentTailKey)", source)
        device = DEVICE.read_text()
        for token in ("testCompressionAndNewAssistantRetainOldManualAnchor",
                      "showCompression = true", "appendAssistant = true",
                      "Compression must not unwrap the old viewport",
                      "New assistant must not unwrap the old viewport",
                      "Retired migration cannot steal a new exact request"):
            self.assertIn(token, device)

    def test_new_device_cases_exercise_scroll_ownership_and_completed_anchors(self):
        source = DEVICE.read_text()
        for token in ("else Box(Modifier.height(height))",
                      'Text("occlusion tail marker", Modifier.testTag("occlusion-tail"))',
                      "SemanticsProperties.VerticalScrollAxisRange", "after < before - 20f * density",
                      "after > 20f * density", "durationMillis = 1000",
                      "testContinuousEveryFrameGrowthKeepsRealTailClearAndOuterBounded",
                      "movement <= 14f * density", "testManualInnerScrollOwnsBothLayersDuringLaterGrowth",
                      "offset, innerOffset(), 1f", "testCompletionMigratesRealManualAnchorWithoutJumpOrDrift",
                      "anchor, anchorTop(), 2f", "repeat(90)",
                      "testExactTailShowsContentAndExactHistoryPreemptsCompletionMigration",
                      'ui.onNodeWithTag("inner-start").assertIsDisplayed()', "repeat(180)", "repeat(30)"):
            self.assertIn(token, source)
        original = source.split("fun testStreamingGrowthKeepsTailAboveComposer()", 1)[1].split("fun testComposerAndViewport", 1)[0]
        self.assertIn("listOf(26, 52, 300, 26, 78)", original)
        self.assertIn("repeat(2) { frame() }", original)
        self.assertIn("assertTailClearance()", original)

    def test_real_streaming_text_is_checked_before_settling(self):
        source = (DEVICE.parent / "ChatMessageSpacingTest.kt").read_text()
        live = source.split("fun testRealStreamingTextKeepsClearanceDuringIntermediateFrames()", 1)[1].split("fun testShortReply", 1)[0]
        for token in ["ui.mainClock.autoAdvance = false", "ui.runOnUiThread", "SemanticsProperties.Text",
                      "hasAnyAncestor(hasTestTag(\"chat-turn:tail\"))", "useUnmergedTree = true",
                      "coordinates.positionInRoot().y + coordinates.size.height", "gap >= ChatTailClearance.value",
                      "ui.mainClock.advanceTimeByFrame()", "sawNewestLine = assertLiveClearance(marker) || sawNewestLine",
                      "Newest streaming line must actually be displayed", "originalComposer.top, composer.top, 2f",
                      "originalComposer.bottom, composer.bottom, 2f", "finally", "ui.mainClock.autoAdvance = true"]:
            self.assertIn(token, live)
        self.assertNotIn("ui.waitUntil", live)
        self.assertNotIn("awaitVisualIdle", live)
        self.assertIn("phase = if (running) ComposerPhase.RUNNING else ComposerPhase.IDLE", source)

    def test_post_layout_clearance_uses_the_same_follow_ownership_and_exact_tail(self):
        source = CHAT.read_text()
        correction = CHAT.with_name('ChatFollowCorrection.kt').read_text().split('fun correctFollowClearance() {', 1)[1]
        for token in ("activeTail?.status == RunStatus.RUNNING", "!authority.canFollowBottom()", "clearanceLayout.correcting", "clearanceLayout.active",
                      "it.index == tailIndex && it.key == tailKey",
                      "last.offset + last.size - visibleBottom", "dispatchRawDelta", "forceRemeasure()",
                      "finally", "clearanceLayout.correcting = false"):
            self.assertIn(token, correction)
        tail = " ".join(source.split('Modifier.testTag("chat-turn:${turn.id}")', 1)[1].split('val viewportState', 1)[0].split())
        self.assertIn(".then(if (turn.listKey == currentTailKey) Modifier.onGloballyPositioned { coordinates -> "
                      "if (coordinates.isAttached) scheduleFollowClearance() } else Modifier)", tail)
        self.assertIn("status = if (running) RunStatus.RUNNING else RunStatus.COMPLETED, isStreaming = running", (DEVICE.parent / "ChatMessageSpacingTest.kt").read_text())
        device = ' '.join(DEVICE.read_text().split())
        self.assertIn("status = if (running) RunStatus.RUNNING else RunStatus.COMPLETED, isStreaming = running && !waiting", device)

    def test_device_sources_use_real_composer_measure_and_unclipped_tail_geometry(self):
        source = DEVICE.read_text()
        for token in ["ChatConversationLayers(", "composerBottomInset = bottomInset",
                      "positionInRoot().y", "coordinates.size.height", "boundsInRoot.top",
                      "testStreamingGrowthKeepsTailAboveComposer", "testComposerAndViewportChangesKeepFollowVisible",
                      "testTouchAndExactNavigationRetainScrollOwnership", "assertEquals(0, fixture.opens.get())",
                      "val gap = (composerTop - tailBottom) / density", "gap >= ChatTailClearance.value - 1f / density",
                      "repeat(2) { frame() }", "assertTailClearance()"]:
            self.assertIn(token, source)


    def test_nonfollowing_running_owner_unwraps_after_leaving_the_viewport(self):
        source = CHAT.read_text()
        cleanup = source.split('LaunchedEffect(listState, rowStructure, assistantOwnerKey)', 1)[1].split('\n    }', 1)[0]
        self.assertIn('key == assistantOwnerKey && followBottom', cleanup)
        self.assertIn('(key != assistantOwnerKey || !followBottom)', cleanup)
        self.assertIn('bottom <= visibleTop(layout) || top >= layout.viewportEndOffset', cleanup)
        self.assertIn('viewport.resetPosition()', cleanup)
        self.assertIn('scrollOffset = 0f', CHAT.with_name('ChatTailTransfer.kt').read_text().split('fun resetPosition() {', 1)[1].split('}', 1)[0])
        owner = DEVICE.read_text().split('fun testRunningOwnerViewportHasRealContentWhenReaderScrollsBackIntoIt()', 1)[1].split('fun testContinuousEveryFrameGrowth', 1)[0]
        for token in ('height = 2400.dp', 'manualNonzeroPosition()', 'messageId = "u0"', 'sawRealStart && observedUnwrapped', 'assertTrue(running)', 'assertFalse(appendAssistant)'):
            self.assertIn(token, owner)

    def test_measure_phase_fixture_derives_the_same_fixed_clearance(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatMessageListMeasurePhaseTest.kt').read_text()
        case = source.split('fun testRealStreamingListViewportResizeDoesNotRecomposeTurnContent()', 1)[1]
        self.assertIn('200.dp - 40.dp - 11.dp - ChatTailClearance', case)
        self.assertIn('height - 40.dp - 11.dp - ChatTailClearance', case)
        self.assertIn('initial, compositions.get()', case)
        self.assertNotIn('125.dp', case)
        self.assertNotIn('- 24.dp', case)

    def test_catchup_draw_and_terminal_transfer_share_observable_geometry(self):
        source = CHAT.read_text()
        self.assertIn('var viewportOffset by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableIntStateOf(0))', CHAT.with_name('ChatTailTransfer.kt').read_text())
        settle = CHAT.with_name('ChatFollowDriver.kt').read_text().split('if (followDistance <= 0f)', 1)[1].split('val alignment =', 1)[0]
        self.assertIn('clearanceLayout.remeasurement?.forceRemeasure()', settle)
        self.assertIn('settledTail.size == viewport.contentHeight', settle)
        self.assertIn('viewport.caughtUp()', settle)
        self.assertIn('override fun caughtUp() { followCatchup = false }', source)

    def test_terminal_reveal_keeps_strict_pixels_and_only_accounts_for_native_entry(self):
        source = DEVICE.read_text()
        for token in ("minimumGap = ChatTailClearance.value - 2f / density",
                      "maximumGap = ChatTailClearance.value + if (settled) 64f else 26f",
                      "0, differences)", "index < 90", "growthFrames > 120", "paintedGrowth >= 5",
                      "Lifecycle.State.CREATED", "Lifecycle.State.RESUMED",
                      "result.getLineBottom(lastInkLine)", "if (entering.isEmpty()) return bottom",
                      "it.config.getOrNull(WorkflowEntryEntering)?.invoke() == true",
                      "it.positionInRoot.y + it.size.height"):
            self.assertIn(token, source)
        observation = source.split("fun paintedBottom(", 1)[1].split("fun testNewToolHeaderHasNoPartialInkAtTheOriginalSafetyEdge(", 1)[0]
        self.assertNotIn("boundsInRoot", observation)
        self.assertNotIn("ChatTailClearance", observation)
        self.assertIn("testNativeEntryMeasurementStillDetectsDrawOnlyClipping", source)
        self.assertIn("The strict latest-line ink probe must detect the deliberately clipped line", source)


    def test_live_first_glyph_requires_both_an_answer_receipt_and_nonblank_pixels(self):
        source = DEVICE.read_text().split('private fun verifyTerminalPacedText(', 1)[1]
        probe, live = source.split('var previousPixels = pixels()', 1)
        for token in ('result.getBoundingBox(0)', 'frontier >= 1.0',
                      'inkDark(image[x, y]) && inkDark(reference[x, y])', 'inkPixels > 2'):
            self.assertIn(token, probe)
        capture = live.split('if (withTools && !sampledFirstGlyph) {', 1)[1].split('if (shown.length >= capturedLength', 1)[0]
        self.assertIn('it.sourceId == "paced-answer" && it.painted > 0 && it.ink.hasPaintedGlyph', capture)
        self.assertIn('saveDiagnostic(image, "live-layout", first)', capture)
        self.assertIn('advanceAnimationClock = false', capture)
        self.assertIn('assertEquals(instant, ui.mainClock.currentTime)', capture)
        painted = capture.split('if (drewAnswer) {', 1)[1].split('sampledFirstGlyph = true', 1)[0]
        self.assertIn('saveDiagnostic(image, "live-first", first)', painted)
        self.assertIn('pixels(layouts, image, verifyFirstGlyph = true)', painted)
        self.assertIn('sampledFirstLine && sampledFirstGlyph && resumed', live)

    def test_sealed_batch_and_real_arrivals_require_separate_draw_evidence(self):
        source = DEVICE.read_text().split('private fun verifyTerminalPacedText(', 1)[1]
        cold, live = source.split('private fun verifyPacedVisit(', 1)
        self.assertIn('if (resumeAtFrame == null) verifyPacedVisit(seed, answer, withTools, null, slowReceipts, stream = false)', cold)
        self.assertIn('verifyPacedVisit(seed, answer, withTools, resumeAtFrame, slowReceipts, stream = true)', cold)
        arrivals, terminal = live.split('val terminalStart = previousText.length', 1)
        for check in ('pendingFrames > 120 && growthFrames > 120', 'paintedGrowth >= 5', 'heightGrowth >= 5'):
            self.assertIn(check, arrivals)
        for check in ('pending > 1 && growth > 1 && intermediate', 'firstGrowth || firstFull',
                      'drawn > terminalStart && drawn == displayed.length', 'pixels(layouts, sampleImage)',
                      '"terminal-step" else "terminal-full"', 'if (filled && displayed.length < expectedFull.length)',
                      'assertEquals("Full layout must draw in this frame", expectedFull.length, drawn)'):
            self.assertIn(check, terminal)
        self.assertIn('rect.bottom > composer - ChatTailClearance.value * density + 2f', arrivals)
        self.assertIn('return if (dark > 2) rect.height else 0f', arrivals)

    def test_provisional_live_wrap_is_one_measured_line_with_a_real_paint(self):
        method = DEVICE.read_text().split('private fun verifyPacedVisit(', 1)[1]
        arrivals, terminal = method.split('val terminalStart = previousText.length', 1)
        for requirement in ('!withTools && gap > maxGap && pending && shown == previousText',
                            'lines == wrapLines + 1', 'advance <= 26f', 'gap <= maxGap',
                            'assertEquals(proof, shown.length, paintedEnd)', 'pixelsOnLine > 2',
                            'pixels(layouts, wrapImage, verifyWrap = true)', 'wrapFrame < 0'):
            self.assertIn(requirement, arrivals)
        self.assertNotIn('wrapGap', terminal)
        self.assertIn('assertFalse("Closing disclosure did not hand off:', terminal)
        self.assertIn('awaitNativeWindowDraw(activity.window.decorView)', terminal)

    def test_terminal_latest_line_uses_an_independent_fractional_raster_oracle(self):
        source = DEVICE.read_text()
        method = source.split('private fun verifyTerminalPacedText(', 1)[1]
        probe = method.split('fun pixels(', 1)[1].split('var previousPixels =', 1)[0]
        for token in ('paintSlots.sampleInk("paced-tail")', 'position = it.ink.position',
                      'checkNotNull(position) - preceding', 'frontier = frontier',
                      'val referenceImage = try {', 'referenceImage.toPixelMap()',
                      'saveDiagnostic(referenceImage, "ink-reference-', 'mismatches.size < 32',
                      'inkReference = true', 'inkReference = false; inkFrame = null',
                      'latestLineRasterDifferences(image, reference, left, top, right, bottom)',
                      '0, differences)'):
            self.assertIn(token, probe)
        self.assertNotIn('color.red < .8f', probe)
        self.assertNotIn('advanceTimeBy', probe)
        self.assertIn('InkReferenceLayer()', method)
        negative = source.split('fun testLatestLineRasterOracleAcceptsFaintInkAndRejectsClipping()', 1)[1].split('@Composable', 1)[0]
        self.assertIn('listOf(1, 8, 43, 128, 255)', negative)
        self.assertIn('raster(alpha, clipped = true)', negative)
        self.assertIn('> 2)', negative)

    def test_header_probe_subtracts_the_actual_editor_background_without_masking_pixels(self):
        source = DEVICE.read_text()
        case = source.split("fun testNewToolHeaderHasNoPartialInkAtTheOriginalSafetyEdge()", 1)[1].split("private fun shortWorkflow", 1)[0]
        for token in ("fun contrast(sample: Sample, index: Int)",
                      "sample.x0 + index % sample.width + .5f",
                      "sample.y0 + index / sample.width + .5f",
                      "if (sample.surface.contains(at)) inkSurfaceColor else Color(sample.pixels[0])",
                      "contrast(flatEditor, 0)", "contrast(editorWithInk, 0) > .22f",
                      "reference.pixels.indices.filter { contrast(reference, it) > .22f }",
                      "if (alpha <= .06f) continue", "* alpha - .05f",
                      "sample.y0 + lastY + 1f > sample.safe + 1f", "repeat(48)",
                      "movement >= -1f && movement <= 14f * density + 1f",
                      "Original O+8dp safety gap must remain empty"):
            self.assertIn(token, case)
        contrast = case.split("fun contrast(sample: Sample, index: Int)", 1)[1].split("val flatEditor", 1)[0]
        self.assertNotIn("return 0", contrast)
        self.assertNotIn("continue", contrast)


if __name__ == "__main__":
    unittest.main()
