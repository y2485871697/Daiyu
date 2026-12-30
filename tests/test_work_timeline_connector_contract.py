from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
CHAT = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'


class WorkTimelineConnectorContractTest(unittest.TestCase):
    def test_spacing_is_owned_inside_the_animated_entry_not_between_clipped_entries(self):
        source = (CHAT / 'MessageContent.kt').read_text()
        main = source[source.index('internal fun MessageContent('):source.index('private fun SpacedMessageEntry(')]
        self.assertNotIn('Arrangement.spacedBy(10.dp)', main)
        entry = source[source.index('private fun SpacedMessageEntry('):source.index('internal fun MessageImage(')]
        self.assertIn('entryBody(current.workflowKey(index)) {', entry)
        self.assertIn('val spacingAfter = if (range.last < lastVisibleIndex) 10.dp else 0.dp', main)
        self.assertIn('spacingAfter: androidx.compose.ui.unit.Dp', entry)
        self.assertIn('WorkflowTimelineItem(current, lineMotion, spacingAfter)', entry)
        self.assertIn('lastVisibleIndex = visibleIndices.lastOrNull() ?: -1', main)
        self.assertIn('leadingConnector = connector.before', entry)
        self.assertIn('trailingConnector = connector.after', entry)
        self.assertIn('throughConnector = connector.through', entry)
        self.assertLess(entry.index('entryBody('), entry.index('WorkTimelineEntry('))

    def test_top_and_bottom_bridges_draw_inside_their_own_layout_bounds(self):
        source = (CHAT / 'WorkTimelineEntry.kt').read_text()
        self.assertIn('if (leadingConnector)', source)
        self.assertIn('if (throughConnector) drawLine(line, Offset(x, 0f), Offset(x, size.height * (motion.through?.fraction() ?: 1f))', source)
        self.assertIn('Offset(x, 0f), Offset(x, 17.dp.toPx() * (motion.incoming?.fraction() ?: 1f))', source)
        self.assertIn('val start = size.height - spacingAfter.toPx()', source)
        self.assertIn('if (end > start) drawLine(line, Offset(x, start), Offset(x, end)', source)
        self.assertIn('.padding(bottom = spacingAfter)', source)
        for name in ('WorkProcessCard.kt', 'ReportedReasoningCard.kt'):
            row = (CHAT / name).read_text()
            self.assertIn('Offset(5.dp.toPx(), 27.dp.toPx())', row)
            self.assertIn('Offset(5.dp.toPx(), minOf(size.height,', row)
            self.assertIn('lineMotion.outgoing?.fraction() ?: 1f', row)
            self.assertNotIn('size.height + 3.dp.toPx()', row)
        legacy = (CHAT / 'WorkProcessCard.kt').read_text()
        self.assertEqual(2, legacy.count('WorkTimelineEntry(leadingConnector ='))

    def test_workflow_only_connects_across_narration_with_one_text_gutter(self):
        source = (CHAT / 'MessageContent.kt').read_text()
        helper = (CHAT / 'WorkflowConnectors.kt').read_text()
        self.assertIn('workflowTimeline: Boolean = false', source)
        self.assertIn('workflowConnectors(visibleContent, workflowTimeline)', source)
        self.assertIn('showConnector = connector.after', source)
        self.assertIn('through = continuous && !node && index > first && index < last', helper)
        host = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('workflowTimeline = true', host)
        renderer = host[host.index('internal fun rememberAssistantTextBody'):host.index('private fun AssistantWorkflow(')]
        self.assertNotIn('padding(start = 18.dp)', renderer)

    def test_only_user_content_opts_out_of_full_width_entries(self):
        host = (CHAT / 'ChatMessageList.kt').read_text()
        user = host[host.index('internal fun UserTurn('):host.index('internal fun AssistantTurn(')]
        self.assertIn('MessageContent(turn.content, imageLoader, markdown = false, fillWidth = false,', user)
        self.assertIn('Modifier.widthIn(max = bubbleWidth)', user)
        self.assertIn('val bubbleWidth = maxWidth * 0.9f', user)
        self.assertEqual(1, host.count('fillWidth = false'))
        self.assertNotIn('IntrinsicSize', user)

    def test_width_option_reaches_the_wrapper_without_changing_timeline_defaults(self):
        source = (CHAT / 'MessageContent.kt').read_text()
        wrapper = (CHAT / 'WorkTimelineEntry.kt').read_text()
        self.assertIn('fillWidth: Boolean = true', source)
        self.assertIn('fillWidth: Boolean = true', wrapper)
        self.assertEqual(2, source.count('SpacedMessageEntry(index, block, connector, entryBody, fillWidth, spacingAfter, lineMotions[index]'))
        self.assertIn('fillWidth = fillWidth,', source)
        self.assertIn('Modifier.then(if (fillWidth) Modifier.fillMaxWidth() else Modifier).drawBehind', wrapper)
        self.assertIn('WorkflowTimelineColumn(workflowTimeline) {', source)
        self.assertNotIn('IntrinsicSize', source)
        layout = (CHAT / 'WorkflowTimelineLayout.kt').read_text()
        self.assertIn('child.height, item.spacingAfter.roundToPx(), 17.dp.toPx(), 27.dp.toPx()', layout)
        self.assertIn('line?.incoming?.fraction() ?: 1f', layout)
        self.assertIn('entrance?.progress?.value ?: 0f', layout)
        self.assertIn('if (allocated > 0) extent = maxOf(extent, naturalTop + allocated)', layout)
        self.assertIn('child.placeRelative(0, top)', layout)
        self.assertIn('!prefixVisible -> 0', layout)
        self.assertIn('prefixVisible = prefixVisible && allocated >= child.height', layout)
        self.assertIn('releasedGap = maxOf(', layout)
        self.assertIn('it.consumeDisplayed(it.spacingAfter.roundToPx())', layout)
        self.assertIn('if (!LocalWorkflowTimelineLayout.current)', layout)
        self.assertNotIn('val arriving:', layout)
        self.assertNotIn('Animatable', layout)
        self.assertNotIn('animateContentSize', layout)
        motion = (CHAT / 'WorkflowNodeMotion.kt').read_text()
        self.assertIn('val layout = LocalWorkflowItemLayout.current', motion)
        self.assertIn('SideEffect { layout.appearance = appearance }', motion)
        self.assertIn('var appearance by mutableStateOf<WorkflowToolAppearance?>(null)', layout)


    def test_motion_regression_dismisses_verified_system_education_in_each_held_fixture(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        show = source.split('private fun show(', 1)[1].split('private fun change(', 1)[0]
        order = ('Column(Modifier.safeDrawingPadding().then(if (incoming != null) Modifier.fillMaxHeight() else Modifier))',
                 'testTag("motion-raster")',
                 'testTag("motion-following")',
                 'if (incoming != null) {',
                 'Box(Modifier.weight(1f))',
                 'Box(Modifier.width(32.dp).height(32.dp)',
                 'testTag("workflow-education-blank").pointerInput(Unit)',
                 'while (true) awaitPointerEvent().changes.forEach { it.consume() }',
                 'ui.waitForIdle()',
                 'if (incoming != null && android.os.Build.VERSION.SDK_INT >= 36)',
                 'dismissDesktopEducationTooltip(instrumentation, ui, ui.onNodeWithTag("workflow-education-blank"))')
        positions = [show.index(token) for token in order]
        self.assertEqual(sorted(positions), positions)
        self.assertEqual(1, show.count('Box(Modifier.weight(1f))'))
        self.assertEqual(1, show.count('dismissDesktopEducationTooltip('))
        self.assertNotIn('desktopEducationDismissed', source)
        held = source.split('private fun heldPixels(', 1)[1].split('private fun distance(', 1)[0]
        self.assertIn('advance: Boolean = true', held)
        self.assertIn('captureScreenNode(ui.onNodeWithTag("motion-raster"), advanceAnimationClock = advance)', held)
        late = source.split('fun testLateTerminalReadDoesNotClipAlreadyPaintedCommand()', 1)[1].split('fun testExistingToolReceiptUpdateDoesNotReplayItsBody()', 1)[0]
        self.assertIn('heldPixels("terminal-$frame", advance = false)', late)
        self.assertIn('repeat(44) { frame ->', late)
        self.assertIn('bodyInk(p, tag) > before * .5f', late)
        self.assertNotIn('dismissDesktopEducationTooltip(', held)
        pending = source.split('fun testNewPendingToolAndFastCompletionShareActualArrival()', 1)[1].split('fun testLateTerminalReadDoesNotClipAlreadyPaintedCommand()', 1)[0]
        reasoning = source.split('private fun verifyHeldReasoningArrival(', 1)[1].split('fun testMixedLiveToolReasoningToolReasoningWaitsForEachFrontier()', 1)[0]
        for body, setup, capture in ((pending, 'show(incoming = arrival, baseline = false)', 'heldPixels("held-pending")'),
                                     (reasoning, 'show(thought = true, incoming = arrival, baseline = false)', 'heldPixels(if (terminal)')):
            self.assertLess(body.index(setup), body.index(capture))
            self.assertIn('ui.mainClock.advanceTimeBy(1_000)', body)
            self.assertIn('assertEquals(.99f, arrival.value, 0f)', body)
        for token in ('"pending tool body cannot overtake its line", 0f, bodyInk(pending, "tool-step:motion-a"), .03f',
                      '"fast completion must remain behind actual incoming", 0f, green(completed), .03f',
                      '"glyph must pop in with body", middleGlyph > 0 && middleGlyph < green(end)',
                      '"body must fade in with glyph", middleBody > 0 && middleBody < bodyInk(end, "tool-step:motion-a")'):
            self.assertIn(token, pending)
        for token in ('"typewriter must not advance before arrival", 0, visibleAdvances.get()',
                      '"all node colors must wait for incoming", 0f, nodeInk(p, tag), .1f',
                      '"brain, status and summary must wait for incoming", 0f, bodyInk(p, tag), .03f',
                      '"arrival must start the completion spring"',
                      'middle > 0f && middle < coverage(end, success, tag)'):
            self.assertIn(token, reasoning)
        for body in (show, held, pending, reasoning):
            for forbidden in ('Thread.sleep', 'SystemClock.sleep', 'catch (', 'captureToImage()'):
                self.assertNotIn(forbidden, body)

    def test_motion_regression_requires_physical_extent_and_following_content(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        chain = source[source.index('private fun verifyLiveChain('):source.index('fun testNewEdgesWaitForUpstreamIncoming(')]
        self.assertIn('val beforeSecondTool =', chain)
        self.assertIn('observe(listOf(t1, a, t2), beforeSecondTool)', chain)
        self.assertIn('completed reasoning geometry must settle before appending a tool', chain)
        self.assertIn('val beforeSecondTool = completedBounds.first().bottom', chain)
        self.assertIn('source.copy(blocks = source.blocks + tool("live-t2"))', chain)
        self.assertIn('testTag("motion-following")', chain)
        body = source[source.index('private fun bodyInk('):source.index('private fun operationY(')]
        self.assertIn('timeline?.intersect(raster) ?: raster', body)
        glyph = source[source.index('private fun glyph('):source.index('private fun changed(')]
        self.assertIn('timeline?.intersect(raster) ?: raster', glyph)
        self.assertIn('raster.top + j >= clip.bottom) background', glyph)
        self.assertIn('else pixel(p, i, j)', glyph)
        self.assertIn('(ceil(x).toInt() until floor(x + size).toInt()).map', glyph)
        self.assertIn('maxOf(row.top, clip.top)', body)
        self.assertIn('minOf(row.bottom, clip.bottom)', body)
        self.assertIn('row.left + with(density) { 18.dp.toPx() }', body)
        self.assertIn('minOf(row.right, clip.right)', body)
        physical = source[source.index('private fun physicalSample('):source.index('private fun terminalInk(')]
        self.assertIn('ui.onNodeWithTag("motion-following").fetchSemanticsNode()', physical)
        self.assertNotIn('singleOrNull()', physical)
        self.assertNotIn('following?.let', physical)
        self.assertIn('val reached = rail.isNotEmpty() && rail.all { it >= lineContrast * .9f }', physical)
        self.assertIn('val waiting = samples.filter { !it.reached }', physical)
        self.assertIn('val hidden = samples.filter { it.body <= maxOf(.03f, fullBody * .01f) }', physical)
        self.assertIn('waiting.forEachIndexed', physical)
        self.assertIn('samples.forEach { sample ->', physical)
        self.assertIn('fun testFirstFreshNodeReleasesHeightWithItsOwnEntrance()', source)
        self.assertIn('fun testQueuedNodePreventsFollowingNarrationFromReservingHeight()', source)

    def test_motion_regression_samples_shell_bottom_inset_on_every_frame(self):
        layout = (CHAT / 'WorkflowTimelineLayout.kt').read_text()
        for token in ('allocatedHeight by mutableIntStateOf(0)',
                      'clipRect(bottom = layout.allocatedHeight.toFloat())',
                      'item?.allocatedHeight = allocated',
                      'val sourceBottom =', 'val targetBottom =',
                      'val travel = ((frontier - start) / (end - start)).coerceIn(0f, 1f)',
                      'val occupied = sourceBottom + (targetBottom - sourceBottom) * travel',
                      'occupied.roundToInt().coerceAtMost(naturalTop)'):
            self.assertIn(token, layout)
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        for token in ('assertShellBottomInset(p, sample)', 'sample.bottomBandBlank',
                      'border and painted line must grow together',
                      'growing connector must retain the measured bottom inset',
                      'distance(p[i, y], background)', 'actual bottom border pixels must be visible',
                      'paintedBottom - sample.frontier',
                      'shell sampling must not advance the animation clock',
                      'testMixedLiveToolReasoningToolReasoningWaitsForEachFrontier',
                      'testLegacyLiveToolReasoningToolReasoningWaitsForEachFrontier'):
            self.assertIn(token, source)

    def test_queued_connectors_keep_their_duration_without_per_edge_eased_stops(self):
        motion = (CHAT / 'WorkflowNodeMotion.kt').read_text()
        lines = motion[motion.index('internal fun rememberWorkflowLineMotions'):motion.index('internal class WorkflowToolAppearance')]
        self.assertIn('tween(300, easing = LinearEasing)', lines)
        self.assertIn('snapshotFlow { upstream.value?.fraction() ?: 1f }.first { it >= 1f }', lines)
        self.assertNotIn('FastOutSlowInEasing', lines)
        layout = (CHAT / 'WorkflowTimelineLayout.kt').read_text()
        self.assertIn('if (!fullyVisible && (entrance?.settled == true', layout)
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        for token in ('fun testQueuedConnectorClocksKeepMovingThroughHandoffs()',
                      'fun testConnectorTailReachesToolWithoutEasedHold()',
                      'parts[it]?.outgoing?.progress?.value', 'repeat(80) { frame ->',
                      'upstream > 0f && upstream < 1f', 'moving.zipWithNext()',
                      'cadence must not bypass real upstream arrival',
                      'queued connector must take over within two frames',
                      'painted connector must not linger before the tool springs in'):
            self.assertIn(token, source)

    def test_connector_handoff_requires_prompt_complete_tool_pixels(self):
        motion = (CHAT / 'WorkflowNodeMotion.kt').read_text()
        layout = (CHAT / 'WorkflowTimelineLayout.kt').read_text()
        self.assertIn('if (!fullyVisible && line?.incoming != null && entrance?.arrived == true) fullyVisible = true', layout)
        self.assertIn('fullyVisible -> body.toFloat()', layout)
        appearance = motion[motion.index('internal fun rememberWorkflowToolAppearance'):motion.index('internal fun Modifier.workflowToolAppearance')]
        self.assertLess(appearance.index('first { it >= 1f }'), appearance.index('appearance.progress.snapTo(.12f)'))
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        for token in ('testPendingToolEntersWithinTwoFramesWithoutBottomClipping',
                      'testTerminalToolEntersWithinTwoFramesWithoutBottomClipping',
                      'sampling must not advance the animation clock',
                      'samples[visible].time - samples[arrived].time <= 2 * frameMillis',
                      'sample.bodyBottom <= sample.timelineBottom + 1f',
                      'sample.lowerInk > fullLowerInk * .01f',
                      'fullInk > 1f && fullLowerInk > 1f'):
            self.assertIn(token, source)

    def test_disabled_motion_consumes_connector_without_replaying_on_enable(self):
        motion = (CHAT / 'WorkflowNodeMotion.kt').read_text()
        lines = motion[motion.index('internal fun rememberWorkflowLineMotions'):motion.index('internal class WorkflowToolAppearance')]
        for token in ('LaunchedEffect(progress, enabled, alreadyReached)',
                      'owner.reachedInBackground(edge.from) && owner.reachedInBackground(edge.to)',
                      'if (!enabled || alreadyReached) progress.snapTo(1f)',
                      'else if (progress.value < 1f)',
                      'snapshotFlow { upstream.value?.fraction() ?: 1f }.first { it >= 1f }',
                      'val animate = remember(owner, edge) { owner.connect(edge) }',
                      'val visibleMotion = if (LocalWorkflowNodeMotionEnabled.current) motion else null',
                      '(visibleMotion ?: WorkflowLineMotion()).copy(spacingAfter = spacingAfter)'):
            self.assertIn(token, lines)
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkflowNodeMotionTest.kt').read_text()
        self.assertIn('fun testDisablingAnIncomingConnectorConsumesItWithoutReplay()', source)
        self.assertIn('disabled connector must be complete in its first displayed frame', source)
        self.assertIn('consumed connector must not retreat or replay', source)
        self.assertIn('disabled entrance must expose a complete connector', source)

    def test_android_regression_samples_every_join_and_rejects_stray_end_segments(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/WorkTimelineConnectorTest.kt').read_text()
        for token in ('verify(legacy = false)', 'verify(legacy = true)', 'listOf(false, true)',
                      'rows.zipWithNext()', 'for (y in from..to)', 'raster.captureToImage()',
                      'first/last step must not have a stray connector',
                      'tool-step-header:connector-first', 'reported-reasoning-header:connector:reasoning:connector-thought'):
            self.assertIn(token, source)


if __name__ == '__main__':
    unittest.main()
