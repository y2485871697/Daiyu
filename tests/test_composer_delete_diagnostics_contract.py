"""Check the passive composer shrink probe's privacy, ordering and retention contracts."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'


class ComposerDeleteDiagnostics(unittest.TestCase):
    def test_callback_uses_existing_edit_and_marks_only_applied_draws(self):
        composer = (SRC / 'ui/screens/chat/conversation/ChatComposer.kt').read_text()
        change = composer.split('onValueChange = { value ->', 1)[1].split('enabled = state.enabled', 1)[0]
        self.assertEqual(1, change.count('editReferenceDraft('))
        self.assertIn('deleteTrace.observe(value.text.length < editingValue.text.length,', change)
        self.assertLess(change.index('deletion?.hostStart'), change.index('editReferenceDraft('))
        self.assertLess(change.index('editReferenceDraft('), change.index('deletion?.hostEnd'))
        self.assertIn('deletion?.accepted = accepted', change)
        self.assertIn('deleteTrace.applied(pendingDelete, editingValue.text == renderedValue.text)', composer)
        self.assertIn('drawContent(); deleteTrace.drawn()', composer)
        self.assertIn('if (!it.isFocused) deleteTrace.reset()', composer)
        self.assertIn('if (deletion == null && bodyChanged) deleteTrace.reset()', change)

    def test_timing_is_scoped_and_payload_is_content_free(self):
        probe = (SRC / 'diagnostics/ComposerDeleteTrace.kt').read_text()
        self.assertIn('if (!ChatGeometryTrace.active)', probe)
        self.assertIn('if (!shrinking) return null', probe)
        self.assertIn('try { block(edit) } finally {\n            replaceCurrent(previous)', probe)
        self.assertIn('if (edit.accepted) pending = edit', probe)
        self.assertIn('pending !== edit', probe)
        self.assertIn('if (edit.applied == 0L) return', probe)
        for key in ('gap_us', 'callback_us', 'host_us', 'writes', 'write_us', 'publishes',
                    'publish_us', 'superseded', 'to_apply_us', 'to_draw_us'):
            self.assertIn(f'"{key}" to ', probe)
        for forbidden in ('String', 'TextFieldValue', '.text', '.length', 'conversationId',
                          'selectionStart', 'selectionEnd', 'Log.', 'File(', 'postDelayed('):
            self.assertNotIn(forbidden, probe)
        host = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('ComposerDeleteTrace.draftWrite {\n                    if (id == null) controller.database.draft(value) else controller.database.draft(id, value)', host)
        self.assertIn('deletion.publishNs += System.nanoTime() - publishStart', host)

    def test_bounded_separate_export_and_clear(self):
        log = (SRC / 'diagnostics/FramePerformanceLog.kt').read_text()
        self.assertIn('draftDeleteFileBytes = minOf(maxFileBytes, 64L * 1024)', log)
        self.assertIn('writeRow(bytes, "draft-delete", draftDeleteFileBytes)', log)
        self.assertIn('.put("draft_delete", exportRows("draft-delete", draftDeleteFileBytes))', log)
        self.assertIn('"draft-delete"', log.split('fun clear() =', 1)[1].split('fun export()', 1)[0])
