"""Wiring checks: a publish or a retained page is not the selected chat's first draw."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'


class SidebarSwitchDiagnosticsContractTest(unittest.TestCase):
    def test_regular_switch_measures_read_index_preparation_and_publication_separately(self):
        activity = (SRC / 'MainActivity.kt').read_text()
        switch = activity.split('private fun selectPaneConversation(id: String, target:', 1)[1]
        switch = switch.split('private fun prepareHistoryThumbnails', 1)[0]
        self.assertIn('if (!initial && sidebarVisible && target == null) SidebarSwitchTrace', switch)
        stages = ['SidebarSwitchTrace(id, lifecycleTraceId)', 'paneState = paneState.copy(selectedConversationId = id)',
                  'read(id)', 'stage("recent_read"', 'createHistoryIndex(', 'stage("old_history_ready"',
                  'preparePaneSnapshot(', 'stage("recent_prepared"', 'prepareHistoryThumbnails(',
                  'stage("publish_begin"', 'select(snapshot.conversation, snapshot)', 'published(editorGeneration, attempt)']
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
