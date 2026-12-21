"""Source ownership and admission contracts; these do not simulate Compose or a provider."""
from pathlib import Path
import unittest

CHAT = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'


class MediaBarContract(unittest.TestCase):
    def test_one_owner_and_no_overlay_for_folded_editor(self):
        screen = (CHAT / 'ChatScreen.kt').read_text()
        composer = (CHAT / 'ChatComposer.kt').read_text()
        self.assertIn('mediaLayer?.takeIf { it.panel.expanded }?.floating', screen)
        bar = composer.index('MediaParameterBar(mediaLayer, workspacePointers)')
        self.assertLess(composer.index('chat-composer-divider'), bar)
        self.assertLess(bar, composer.index('ComposerReferenceChips('))
        self.assertIn('!mediaLayer.panel.expanded', composer[:bar])
        self.assertIn('TextOverflow.MiddleEllipsis', composer.split('internal fun ComposerChip(', 1)[1])

    def test_summary_detaches_without_opening_workspace_or_sending(self):
        panel = (CHAT / 'MediaParameterPanel.kt').read_text()
        gesture = panel.split('private fun Modifier.detachGesture', 1)[1].split('@Composable', 1)[0]
        for fragment in ('pointers.reserveMediaDrag()', 'PointerEventType.Release', 's.expanded = true'):
            self.assertIn(fragment, gesture)
        self.assertNotIn('s.lookup()', gesture)
        self.assertNotIn('onSend', panel)
        self.assertNotIn('来源', panel)
        self.assertIn('if (busy) s.cancel() else s.lookup()', panel)
        self.assertNotIn('s.picker', panel)
        self.assertIn('同步生成参数', panel)
        self.assertIn('media-target-name', panel)

    def test_requery_does_not_destroy_selection_before_validation(self):
        state = (CHAT / 'MediaParameterFloat.kt').read_text()
        lookup = state.split('fun lookup()', 1)[1].split('private fun unavailable', 1)[0]
        self.assertIn('MediaRegistryStore.load(app, force = true)', lookup)
        self.assertNotIn('MediaCapabilityLookup', state)
        self.assertNotIn('readSavedChildProviderModel', state)
        for assignment in ('confirmed =', 'caps =', 'expanded =', 'clear()'):
            self.assertNotIn(assignment, lookup)
        self.assertIn('!checking && !querying && confirmed?.wire != null', state)
        self.assertIn('previous?.takeIf { it in data }', state)
        choose = state.split('fun choose(', 1)[1].split('@Composable', 1)[0]
        checkpoints = ['validation?.cancel()', 'confirmed = null', 'val option = choice ?: return',
                       'MediaWirePlan.resolve(', 'ensureActive()', 'confirmed = MediaSelection(']
        order = [choose.index(c) for c in checkpoints]
        self.assertEqual(sorted(order), order)

    def test_only_supported_axes_are_selectable(self):
        controls = (CHAT / 'MediaParameterControls.kt').read_text()
        for fragment in ('s.target.video && axes.durations.isNotEmpty()', 'caps.available(s.ratio, s.resolution, it)',
                         'times.getOrNull(step - 1)', 'caps.available(s.ratio, value, s.duration)',
                         'caps.available(ratio, s.resolution, s.duration)', 'value == MediaOption.FOLLOW_IMAGE',
                         'caps.fixedSizeOnly', 'first.dropLast(1) + current'):
            self.assertIn(fragment, controls)
        self.assertNotRegex(controls, r'"\d+:\d+"|"\d+p"')
