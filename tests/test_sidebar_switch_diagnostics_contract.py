"""Wiring checks: a publish or a retained page is not the selected chat's first draw."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'


class SidebarSwitchDiagnosticsContractTest(unittest.TestCase):
    def test_regular_switch_publishes_before_reading_the_archive(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        switch = activity.split('private fun selectPaneConversation(id: String, target:', 1)[1]
        switch = switch.split('private fun prepareHistoryThumbnails', 1)[0]
        self.assertIn('val sidebarSwitch = !initial && sidebarVisible && target == null', switch)
        self.assertIn('if (sidebarSwitch) SidebarSwitchTrace', switch)
        stages = ['SidebarSwitchTrace(id, lifecycleTraceId)', 'paneState = paneState.copy(selectedConversationId = id)',
                  'read(id)', 'stage("recent_read"',
                  'preparePaneSnapshot(', 'stage("recent_prepared"', 'prepareHistoryThumbnails(',
                  'stage("publish_begin"', 'select(snapshot.conversation, snapshot)', 'published(editorGeneration, attempt)',
                  'val asyncIndex', 'runInterruptible(Dispatchers.IO) { readHistoryIndex(snapshot.conversation.id, before, timestamps) }']
        offsets = [switch.index(stage) for stage in stages]
        self.assertEqual(offsets, sorted(offsets))
        self.assertIn('if (!published) switchTrace?.finish("not_published"', switch)

    def test_first_draw_requires_committed_target_owner_and_editor_generation(self):
        host = (SRC / 'ui/screens/chat/conversation/ChatPageHost.kt').read_text()
        self.assertIn('val authorized = visit === front && requested && active && parentAuthorized', host)
        self.assertIn('if (authorized && routeVisible && resumed', host)
        self.assertLess(host.index('drawLayer(layer)'), host.index('onPresentedDraw?.invoke()'))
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
        self.assertIn('if (closed.get() || drawnOwner != owner || shownGeneration != generation) return', trace)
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
        self.assertIn('if (sidebarVisible && retainedPage == "chat")', sampling)
        self.assertIn('sidebarSwitchTrace?.listDraw(switchDrawOwner, pageGeneration, describe)', sampling)
        host = (SRC / 'ui/screens/chat/conversation/ChatPageHost.kt').read_text()
        self.assertIn('onSidebarSwitchListDraw.takeIf { authorized && routeVisible && resumed }', host)
        messages = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text()
        list_draw = messages.split('LazyColumn(state = listState, userScrollEnabled', 1)[1]
        paint = list_draw.split('if (!initialPositionPending) {\n                        drawContent()', 1)[1]
        self.assertLess(paint.index('switchListDraw?.invoke'), paint.index('val receipt = replyDraw.value'))
        snapshot = list_draw.split('switchListDraw?.invoke {', 1)[1].split('val receipt = replyDraw.value', 1)[0]
        for signal in ('item.offset', 'item.size', 'firstVisibleItemScrollOffset', 'pendingSettled',
                       'pendingRunning', 'currentOcclusionPx', 'tail.followDiagnostic', 'userMessageEntrance?.progress'):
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
                      'now > motionUntil', 'now < nextMotionAt'):
            self.assertLess(motion.index(guard), motion.index('val details = describe()'))
        self.assertLess(motion.index('details == lastMotion'), motion.index('log("list_draw_geometry", details)'))
        self.assertNotIn('invalidate(', motion)
        first = trace.split('fun firstDraw(', 1)[1].split('fun observeWindowSubmission(', 1)[0]
        self.assertIn('if (closed.get()) return false', first)
