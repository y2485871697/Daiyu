"""Wiring checks: a publish or a retained page is not the selected chat's first draw."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'


class SidebarSwitchDiagnosticsContractTest(unittest.TestCase):
    def test_terminal_visibility_diagnostics_match_occurrence_without_label_or_arguments(self):
        mapper = (SRC / 'ui/screens/chat/conversation/RunningTerminalTargets.kt').read_text()
        check = mapper.split('if (trace.active && previousTurns.isNotEmpty())', 1)[1].split('return if (changed)', 1)[0]
        for condition in ('before.owner == after.owner', 'before.renderKey == after.renderKey',
                          'before.toolName == after.toolName', 'before.isVisibleInWorkflow != after.isVisibleInWorkflow'):
            self.assertIn(condition, check)
        fields = check.split('trace.sample("terminal_projection_visibility",', 1)[1]
        self.assertIn('trace.replayOwnerId(after.renderKey)', fields)
        self.assertIn('targets.containsKey(block.invocation)', fields)
        for token in ('executionTargetLabel', '.arguments', 'to after.id', 'to after.renderKey', '.copy('):
            self.assertNotIn(token, fields)

    def test_regular_switch_publishes_before_reading_the_archive(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        switch = activity.split('private fun selectPaneConversation(id: String, target:', 1)[1]
        switch = switch.split('private fun prepareHistoryThumbnails', 1)[0]
        self.assertIn('val sidebarSwitch = !initial && sidebarVisible && target == null', switch)
        self.assertIn('if (sidebarSwitch) SidebarSwitchTrace', switch)
        stages = ['SidebarSwitchTrace(id, lifecycleTraceId)', 'paneState = paneState.copy(selectedConversationId = id)',
                  'stage("read"', 'stage("recent_read_begin"', 'read(id)', 'stage("recent_read"',
                  'preparePaneSnapshot(', 'stage("recent_prepared"',
                  'stage("publish_begin"', 'select(snapshot.conversation, snapshot)', 'published(editorGeneration, attempt)',
                  'val full = try', 'runInterruptible(Dispatchers.IO) {',
                  'readHistoryIndex(snapshot.conversation.id, before, timestamps, offer)']
        offsets = [switch.index(stage) for stage in stages]
        self.assertEqual(offsets, sorted(offsets))
        self.assertIn('if (!published) switchTrace?.finish("not_published"', switch)

    def test_deferred_history_stages_survive_first_draw_without_logging_payloads(self):
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        event = trace.split('fun historyWork(', 1)[1].split('fun presentation(', 1)[0]
        # First draw ends the watchdog, not the independent history budget.
        event = '\n'.join(line.partition('//')[0] for line in event.splitlines())
        self.assertNotIn('closed', event)
        for guard in ('if (attempt !in 0..1) return', 'if (elapsed >= HISTORY_WORK_LIMIT_MS) return'):
            self.assertLess(event.index(guard), event.index('log("history_work"'))
        for field in ('switch', 'attempt', 'since_click_ms', 'stage', 'rows'):
            self.assertIn(f'"{field}" to', event)
        self.assertNotIn('owner', event)
        frame = (SRC / 'diagnostics/FramePerformanceLog.kt').read_text()
        self.assertIn('writeRow(bytes, "sidebar-history-work", sidebarSwitchFileBytes)', frame)
        activity = (SRC / 'MainActivity.kt').read_text()
        stages = ('HistoryWork.LOCK_WAIT', 'HistoryWork.NEAR_INDEX_SCAN', 'HistoryWork.NEAR_INDEX_READY',
                  'onPreview(prepared)', 'HistoryWork.INDEX_SCAN', 'HistoryWork.INDEX_READY',
                  'onBatchPhase = archiveTrace', 'HistoryWork.NEAR_PREPARED',
                  'finally { sidebarArchiveTrace.remove() }', 'HistoryWork.READ_FAILED')
        offsets = [activity.index(stage) for stage in stages]
        self.assertEqual(sorted(offsets), offsets)

    def test_index_timing_is_numeric_and_bound_to_the_same_sidebar_attempt(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('IndexReadStats(timing = archiveTrace != null)', activity)
        self.assertIn('HistoryWork.INDEX_READY, index.rows.size, stats)', activity)
        self.assertIn('SidebarArchiveTrace(switchTrace, attempt)', activity)
        self.assertIn('trace.historyWork(stage, attempt, rows, stats)', activity)
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        self.assertIn('*(indexStats?.diagnosticFields() ?: emptyArray())', trace)
        stats = (SRC / 'storage/ChatHistoryIndex.kt').read_text().split('fun diagnosticFields()', 1)[1]
        for span in ('BEGIN', 'ROWS', 'SEGMENTS', 'SEGMENT_SQL', 'END', 'TOTAL'):
            self.assertIn(f'ns(Phase.{span})', stats)
        for forbidden in ('conversation', 'rowId', 'sourceId', 'payload', 'Throwable'):
            self.assertNotIn(forbidden, stats)
        text = (SRC / 'storage/SQLiteText.kt').read_text().split('internal fun <T> readStream', 1)[1].split('internal fun <T> readHistorySlab', 1)[0]
        self.assertEqual(2, text.count('indexStats.measure(IndexReadStats.Phase.SEGMENT_SQL)'))

    def test_sidebar_preparation_forks_before_timeline_and_joins_before_publication(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        switch = activity.split('private fun selectPaneConversation(id: String, target:', 1)[1]
        switch = switch.split('private fun prepareHistoryThumbnails', 1)[0]
        self.assertIn('onStage = switchTrace?.let { timing -> { stage: String -> timing.stage(stage, attempt) } }', switch)
        self.assertIn('stage("revision_retry", attempt, "reason=pane")', switch)
        self.assertIn('stage("revision_retry", attempt, "reason=timeline")', switch)
        self.assertIn('includeThumbnails = !initial,', switch)
        prepare = activity.split('private suspend fun preparePaneSnapshot(', 1)[1].split('private fun retainedConversation(', 1)[0]
        self.assertIn('PaneConversationSnapshot = coroutineScope {', prepare)
        self.assertIn('val parallel = snapshot.sidebarSwitch && includeThumbnails && snapshot.display != null', prepare)
        for start, operation, end in [('thumbnails_begin', 'prepareHistoryThumbnails(', 'thumbnails_ready'),
                                      ('tool_presentation_begin', 'prepare(id, snapshot, checkActive)', 'tool_presentation_ready')]:
            self.assertLess(prepare.index(f'onStage?.invoke("{start}")'), prepare.index(operation))
            self.assertLess(prepare.index(operation), prepare.index(f'onStage?.invoke("{end}")'))
        self.assertIn('if (cardsJob == null) toolCards() else null', prepare)
        self.assertNotIn('await() ?:', prepare)
        events = ['if (parallel) async(Dispatchers.Default) { toolCards() }',
                  'if (parallel) async(Dispatchers.IO) { thumbnails() }',
                  'onStage?.invoke("timeline_begin")', 'readPaneTimeline(snapshot, timing)',
                  'onStage?.invoke("markdown_begin")', 'prepareRestoredMarkdown(',
                  'onStage?.invoke("tool_receipts_begin")', 'toolReceiptReader(',
                  'onStage?.invoke("model_selection_begin")', 'controller.conversationModelEditing(',
                  'onStage?.invoke("model_selection_ready")', 'cardsJob.await()', 'mediaJob.await()',
                  'onStage?.invoke("snapshot_finalize_begin")', 'snapshot.copy(presentations = presentations,',
                  'preparedThumbnails = preparedThumbnails,']
        offsets = [prepare.index(event) for event in events]
        self.assertEqual(sorted(offsets), offsets)

    def test_timeline_retry_reuses_only_same_revision_and_skips_other_preparation(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        switch = activity.split('private fun selectPaneConversation(id: String, target:', 1)[1]
        self.assertIn('timelineRetry?.takeIf { it.first == revision }?.second', switch)
        self.assertIn('if (sidebarSwitch && snapshot.display != null && snapshot.indexedHistory == null)', switch)
        retry = switch.split('if (reuse != null) {', 1)[1].split('stage("recent_read_begin"', 1)[0]
        self.assertNotIn('read(id)', retry)
        self.assertNotIn('preparePaneSnapshot(', retry)
        stages = ['stage("timeline_refresh_begin"', 'val timeline = readPaneTimeline(reuse)',
                  'stage("timeline_refresh_ready"', 'return@withContext reuse.copy(timeline = timeline)']
        offsets = [retry.index(stage) for stage in stages]
        self.assertEqual(sorted(offsets), offsets)
        reader = switch.split('private fun readPaneTimeline(', 1)[1].split('private suspend fun preparePaneSnapshot(', 1)[0]
        stages = ['val revision = controller.timelineVersion(snapshot.conversation.id)', 'cost?.timelineVersionUs = lap()',
                  'val anchors = snapshot.display', 'cost?.timelineAnchorsUs = lap()',
                  'val events = try { controller.timelineHistory(snapshot.conversation.id, anchors) }',
                  'finally { cost?.timelineQueryUs = lap() }', 'RefreshTimeline(revision, anchors, events)']
        offsets = [reader.index(stage) for stage in stages]
        self.assertEqual(sorted(offsets), offsets)
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        for field in ['timeline_version_us', 'timeline_anchors_us', 'timeline_query_us', 'admission_us', 'selected_us']:
            self.assertIn(f'"{field}" to timing.', trace)

    def test_projection_readiness_is_bounded_and_can_follow_the_first_draw(self):
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        progress = trace.split('fun presentation(', 1)[1].split('fun listDraw(', 1)[0]
        self.assertLess(progress.index('if (drawnOwner != owner || shownGeneration != generation) return'),
                        progress.index('log("visible_projection_ready"'))
        self.assertIn('closed.get() && !firstDrawObserved', progress)
        self.assertIn('!closedBeforeDraw && !projectionReadyObserved', progress)
        self.assertIn('SystemClock.uptimeMillis() - started < LIMIT_MS', progress)
        self.assertIn('bit(1) && !bit(2) && !bit(4) && bit(8) && bit(16) && bit(32) && bit(128)', progress)
        self.assertIn('(bit(64) || bit(512)) && snapshot.missing == 0', progress)
        self.assertLess(progress.index('projectionReadyObserved = true'), progress.index('log("visible_projection_ready"'))
        self.assertLess(progress.index('log("visible_projection_ready"'), progress.index('if (closed.get()) return'))
        self.assertIn('firstDrawObserved = finish("first_draw"', trace)
        self.assertNotIn('invalidate(', progress)

    def test_first_draw_requires_committed_target_owner_and_editor_generation(self):
        host = (SRC / 'ui/screens/chat/conversation/ChatPageHost.kt').read_text()
        self.assertIn('val authorized = visit === front && requested && active && parentAuthorized', host)
        draw = host.split('}.drawWithContent {', 1)[1].split('val cap = ChatPageHostProbe.replayFlingCap', 1)[0]
        self.assertIn('Lifecycle.Event.ON_RESUME -> lifecycleState.value = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)', host)
        self.assertIn('Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> lifecycleState.value = false', host)
        self.assertIn('val resumed = lifecycleState.value', draw)
        self.assertIn('val presenting = authorized && routeVisible && resumed && size.width > 0f && size.height > 0f', draw)
        # The first-draw callback is not a layer-record event; require successful draw under both gates.
        self.assertRegex(draw, r'(?m)^([ ]*)if \(frame\.recorded\) \{\n'
                              r'\1    ReplayFrameProbe\.timed\(ReplayFrameProbe\.Area\.LAYER_SUBMIT\) \{ drawLayer\(layer\) \}\n'
                              r'\1    if \(presenting\) \{\n'
                              r'(?:\1        [^\n]*\n)*'
                              r'\1        onPresentedDraw\?\.invoke\(\)\n'
                              r'\1    \}')
        self.assertEqual(1, draw.count('onPresentedDraw?.invoke()'))
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        self.assertIn('if (drawnOwner != owner || shownGeneration != generation) return false', trace)

    def test_stall_probe_runs_off_main_and_has_bounded_lifetime_and_samples(self):
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        self.assertIn('worker.scheduleWithFixedDelay(::checkMain', trace)
        self.assertIn('main.post(pulse)', trace)
        self.assertIn('waiting >= STALL_MS && stackSamples < 2', trace)
        self.assertIn('main.looper.thread.stackTrace', trace)
        self.assertIn('if (now - started >= LIMIT_MS)', trace)
        self.assertIn('watchdog.cancel(false)', trace)
        self.assertIn('main.removeCallbacks(pulse)', trace)

    def test_reports_only_current_candidate_with_display_gates(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('sidebarSwitchTrace?.presentation(switchDrawOwner, pageGeneration, phase, snapshot)', activity)
        host = (SRC / 'ui/screens/chat/conversation/ChatPageHost.kt').read_text()
        self.assertIn('if (requested) onPresentationProgress?.invoke(ChatPresentationPhase.PAGE, snapshot)', host)
        self.assertIn('LocalChatPresentationProgress provides onPresentationProgress.takeIf { requested }', host)
        self.assertIn('(if (visit === front) 128L else 0L)', host)
        messages = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        self.assertIn('presentationProgress?.invoke(ChatPresentationPhase.LIST, it)', messages)
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        self.assertIn('if (drawnOwner != owner || shownGeneration != generation) return', trace)
        for gate in ('positionPending', 'scrollSettled', 'projectionMissing', 'committed', 'inputOwned'):
            self.assertIn(gate + '=', trace)
        self.assertIn('if (listSamples >= 16) return', trace)

    def test_window_submission_observation_is_distinct_from_draw_and_never_requests_frames(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        reporter = activity.split('private fun reportSidebarSwitchDraw', 1)[1].split('private fun cancelPaneConversationSelection', 1)[0]
        self.assertLess(reporter.index('trace.firstDraw('), reporter.index('trace.observeWindowSubmission('))
        self.assertIn('if (drawerOpen) trace.observeWindowSubmission', reporter)
        self.assertIn('chatState.conversationKey == owner && editorGeneration == generation && sidebarVisible', reporter)
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        observer = trace.split('fun observeWindowSubmission(', 1)[1].split('fun finish(', 1)[0]
        self.assertIn('Build.VERSION.SDK_INT < 29 || !view.isHardwareAccelerated', observer)
        self.assertIn('tree.registerFrameCommitCallback(callback)', observer)
        self.assertIn('tree.unregisterFrameCommitCallback(callback)', observer)
        self.assertIn('log("window_submission_unobserved"', observer)
        self.assertNotIn('invalidate(', observer)

    def test_list_motion_probe_reads_only_drawn_target_frames_without_observing_state(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        sampling = activity.split('val reportSwitchListDraw:', 1)[1].split('val pageImageLoader', 1)[0]
        self.assertIn('Snapshot.withoutReadObservation', sampling)
        self.assertIn('if (retainedPage == "chat")', sampling)
        self.assertNotIn('if (sidebarVisible', sampling)
        self.assertIn('sidebarSwitchTrace?.listDraw(switchDrawOwner, pageGeneration, describe)', sampling)
        host = (SRC / 'ui/screens/chat/conversation/ChatPageHost.kt').read_text()
        self.assertIn('if (!authorized || !routeVisible || onSidebarSwitchListDraw == null) null', host)
        self.assertIn('if (lifecycleState.value) onSidebarSwitchListDraw(describe)', host)
        self.assertIn('LocalSidebarSwitchListDraw provides listDraw', host)
        messages = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        list_draw = messages.split('LazyColumn(state = listState, flingBehavior = archiveFling, userScrollEnabled = pageActive && !initialPositionPending && !retainingRows && presentationActive', 1)[1]
        drawn = list_draw.split('if (!initialPositionPending) chatScrollTrace("daiyu.chat.list.draw") { drawContent() }', 1)[1]
        paint = drawn.split('if (!initialPositionPending) {', 1)[1]
        self.assertLess(paint.index('switchListDraw?.invoke'), paint.index('val receipt = replyDraw.value'))
        snapshot = paint.split('switchListDraw?.invoke describe@{', 1)[1].split('val receipt = replyDraw.value', 1)[0]
        probe_exit = snapshot.index('if (switchTrace?.historyProbeOnly == true) return@describe ""')
        self.assertLess(snapshot.index('switchTrace.firstHistoryFrame('), probe_exit)
        self.assertLess(probe_exit, snapshot.index('var pendingSettled'))
        self.assertLess(probe_exit, snapshot.index('switchTrace.recordSwitchGeometry('))
        for signal in ('item.offset', 'item.size', 'firstVisibleItemScrollOffset', 'pendingSettled',
                       'pendingRunning', 'currentOcclusionPx', 'tail.followDiagnostic', 'userMessageEntrance?.progress',
                       'handoffPointer.pressed', 'handoffPointer.totalY', 'canScrollBackward', 'prefix=$currentHistoryPrefix'):
            self.assertIn(signal, snapshot)
        for private_value in ('${item.key}', 'turn.text', 'turn.id', 'turn.finalText'):
            self.assertNotIn(private_value, snapshot)

    def test_geometry_sampling_survives_first_draw_but_stops_at_next_selection_or_budget(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        draw = activity.split('private fun reportSidebarSwitchDraw', 1)[1].split('private fun cancelPaneConversationSelection', 1)[0]
        self.assertNotIn('sidebarSwitchTrace = null', draw)
        cancel = activity.split('private fun cancelPaneConversationSelection', 1)[1].split('private fun selectPaneConversation', 1)[0]
        self.assertIn('sidebarSwitchTrace = null', cancel)
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        motion = trace.split('fun listDraw(', 1)[1].split('fun firstDraw(', 1)[0]
        for guard in ('drawnOwner != owner', 'shownGeneration != generation', 'motionSamples >= MOTION_SAMPLES',
                      'val motionOpen = now <= motionUntil', 'now < nextMotionAt'):
            self.assertLess(motion.index(guard), motion.index('val details = describe(this)'))
        self.assertLess(motion.index('details == lastMotion'), motion.index('log("list_draw_geometry", details)'))
        self.assertNotIn('invalidate(', motion)
        first = trace.split('fun firstDraw(', 1)[1].split('fun observeWindowSubmission(', 1)[0]
        self.assertIn('if (closed.get()) return false', first)

    def test_recorded_switch_retains_changes_inside_one_log_interval(self):
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        motion = trace.split('fun listDraw(', 1)[1].split('fun firstDraw(', 1)[0]
        self.assertIn('operator fun invoke(): String = invoke(null)', trace)
        # After the motion window, only the bounded first-swipe probe may run.
        gates = ['captureFirstHistorySwipe = firstDrawObserved && !firstHistoryDone && now - started <= FIRST_SWIPE_WINDOW_MS',
                 'val skipLog = !motionOpen || motionSamples >= MOTION_SAMPLES || now < nextMotionAt',
                 'historyProbeOnly = skipLog && (!motionOpen || !captureGeometry)',
                 'if (historyProbeOnly && !captureFirstHistorySwipe) return',
                 'if (!historyProbeOnly) drawOrdinal++', 'val details = describe(this)']
        positions = [motion.index(gate) for gate in gates]
        self.assertEqual(positions, sorted(positions))
        self.assertLess(motion.index('val details = describe(this)'), motion.index('if (skipLog) return'))
        self.assertIn('geometrySamples < GEOMETRY_SAMPLES && ChatGeometryTrace.active', trace)
        self.assertIn('const val GEOMETRY_SAMPLES = 96', trace)
        ordered = ['previousGeometry == fields.asList()', 'previousGeometry = fields.asList()',
                   'geometrySamples++', 'ChatGeometryTrace.sample("sidebar_switch_draw"']
        self.assertEqual([motion.index(s) for s in ordered], sorted(motion.index(s) for s in ordered))
        messages = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        draw = messages.split('switchListDraw?.invoke describe@{', 1)[1].split('val receipt = replyDraw.value', 1)[0]
        capture = draw.split('if (switchTrace?.captureGeometry == true)', 1)[1].split('"first=${listState', 1)[0]
        for key in ('history_prefix', 'anchor_offset_px', 'tail_offset_px', 'paint_window_y_px',
                    'inner_scroll_px', 'correction_posted', 'restore_sum_px', 'follow_sum_px', 'running'):
            self.assertIn('"' + key + '" to ', capture)
        for private in (' to currentTailKey', ' to reply?.id', ' to reply?.text', ' to item.key', ' to tail.followDiagnostic'):
            self.assertNotIn(private, capture)

    def test_switch_history_commits_and_exposed_rows_share_a_private_trace(self):
        source = (SRC / 'MainActivity.kt').read_text().split('fun traceHistoryPublication(stage: String)', 1)[1]
        stages = ['sidebarSwitchTrace !== switchTrace', 'switchTrace.historyPublished(chatState.conversationKey, editorGeneration',
                  'traceHistoryPublication("recent")', 'fun attachHistory(', 'val prefix = history.prefixSize(',
                  'if (history.preview && prefix <= chatState.indexedPrefixSize) return', 'indexedHistory = history', 'chatState = chatState.copy(indexedHistory = history, indexedPrefixSize = prefix)',
                  'if (history.preview) "near" else "index"', 'traceHistoryPublication(stage)',
                  'if (pendingNear.getAndSet(near) == null) selection.launch',
                  'val latest = pendingNear.getAndSet(null)', 'request.offer { attachHistory(latest) }', 'request.finish()', 'attachHistory(full)', 'displayWindow = expanded.display',
                  'publishChat()', 'traceHistoryPublication("expanded")']
        positions = [source.index(stage) for stage in stages]
        self.assertEqual(positions, sorted(positions))
        trace = (SRC / 'diagnostics/SidebarSwitchTrace.kt').read_text()
        events = trace.split('fun historyPublished(', 1)[1].split('fun presentation(', 1)[0]
        for signal in ('drawnOwner != owner', 'shownGeneration != generation', '!ChatGeometryTrace.active',
                       'elapsed >= LIMIT_MS', 'closed.get() && !firstDrawObserved', '"switch" to token',
                       '"deferred_rows" to deferred', '"history_prefix" to prefix', '"after_first_draw" to firstDrawObserved'):
            self.assertIn(signal, events)
        self.assertNotIn(' to owner', events)
        chat = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        capture = chat.split('if (switchTrace?.captureGeometry == true)', 1)[1].split('"first=${listState', 1)[0]
        for signal in ('visibleTop(layout)', 'layout.viewportEndOffset - currentOcclusionPx',
                       'it.size > 0 && it.offset + it.size > top && it.offset < bottom',
                       '"top_gap_px" to firstExposed?.let { (it.offset - top).coerceAtLeast(0) }',
                       '"first_indexed"', '"first_projected"', '"first_revealed"', '"live_turns"'):
            self.assertIn(signal, capture)

    def test_switch_draws_have_independent_retention_export_and_clear(self):
        log = (SRC / 'diagnostics/FramePerformanceLog.kt').read_text()
        self.assertIn('sidebarSwitchFileBytes = minOf(maxFileBytes, 128L * 1024)', log)
        self.assertIn('row.optString("event") == "sidebar_switch_draw" || row.optString("event") == "sidebar_switch_history"))\n'
                      '                                        writeRow(bytes, "sidebar-switch", sidebarSwitchFileBytes)', log)
        self.assertIn('.put("sidebar_switch_draws", exportRows("sidebar-switch", sidebarSwitchFileBytes))', log)
        self.assertIn('"sidebar-switch"', log.split('fun clear() =', 1)[1].split('fun export()', 1)[0])
