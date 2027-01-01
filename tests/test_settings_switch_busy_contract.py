"""Source wiring contracts; pixel and persistence behavior need Android execution."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'
SETTINGS = SRC / 'ui/screens/settings'


class SettingsSwitchBusyContractTest(unittest.TestCase):
    def test_busy_locks_row_but_does_not_override_switch_availability(self):
        text = (SETTINGS / 'SettingsUiComponents.kt').read_text()
        row = text.split('internal fun SettingsSwitchRow(', 1)[1].split('internal fun SettingsRadioRow(', 1)[0]
        self.assertIn('busy: Boolean = false', row)
        self.assertIn('enabled = enabled && !busy', row)
        switch = row.split('        Switch(', 1)[1]
        self.assertIn('enabled = enabled,', switch)
        self.assertIn('onCheckedChange = if (onRowClick != null && !busy) onCheckedChange else null', switch)
        self.assertIn('enabled = enabled && !busy, role = Role.Button, onClick = onRowClick', row)
        self.assertNotIn('enabled = true', row)
        self.assertNotIn('disabledChecked', row)

    def test_compression_load_and_save_have_distinct_presentation(self):
        text = (SETTINGS / 'CompressionSettingsScreen.kt').read_text()
        self.assertIn('mutableStateOf(false)', text.split('var saving', 1)[1].split('\n', 1)[0])
        flat = ' '.join(text.split())
        self.assertIn('editor.prepareLoad()?.let { submit(it, save = false) }', flat)
        self.assertIn('busy = true saving = save', flat)
        self.assertIn('enabled = confirmed != null && !busy, saving = busy && saving', flat)
        # Settings, new selections and effort changes all enter the same save lock.
        self.assertIn('if (current()) editor.prepareSave(CompressionSettingsEditor.SaveRequest(settings))'
                      '?.let { submit(it, save = true) }', flat)
        selection = flat.split('else editor.prepareSelection(settings)', 1)[1].split('val target =', 1)[0]
        self.assertIn('}?.let { submit(it, save = true) }', selection)
        self.assertIn('if (!busy) { val next = confirmed?.let { prepareEffort(it) } '
                      'if (next == null) requestedEffort = null else submit(next, save = true)', flat)
        self.assertIn('if (outcome is CompressionSettingsEditor.Outcome.Saved && settings != null) { '
                      'val next = prepareEffort(settings) if (next != null) { submit(next, save = true) return@onSuccess', flat)
        # A failed/uncertain write must not resubmit the queued effort.
        done = flat.split('is CompressionSettingsEditor.Outcome.Failed ->', 1)[1].split('DisposableEffect(editor)', 1)[0]
        self.assertNotIn('submit(', done)
        result, errors = done.split('}.onFailure {', 1)
        failure, rejected = errors.split('catch (_: RejectedExecutionException)', 1)
        for exit_path in (result, failure, rejected):
            self.assertIn('requestedEffort = null', exit_path)
            self.assertIn('busy = false saving = false', exit_path)

    def test_priority_page_passes_save_lock_to_both_switches_and_other_actions(self):
        text = (SETTINGS / 'ModelPriorityPage.kt').read_text()
        self.assertIn('saving: Boolean = false', text)
        self.assertIn('val locked = saving || editing != null || drag.active', text)
        self.assertIn('SettingsSwitchRow(automaticLabel, automatic, enabled || saving, busy = locked,', text)
        self.assertIn('onCheckedChange = onAutomatic', text)
        self.assertIn('SettingsSwitchRow(customLabel, custom, enabled || saving, busy = locked,', text)
        self.assertIn('val canAct = enabled && !saving', text)
        self.assertIn('drag.viewport(list, rows.size, canAct && custom && editing == null && picker == null && apiIndex == null)', text)
        self.assertIn('val available = canAct && !drag.active', text)
        self.assertIn('testTag("priority-add").clickable(enabled = available', text)
        self.assertIn('PriorityRow(entry, index, rows.size, editing != null, canAct,', text)
        self.assertIn('enabled = enabled, onClickLabel = "更换模型", onClick = change', text)
        row = ' '.join(text.split('private fun PriorityRow(', 1)[1].split())
        self.assertIn('Modifier.combinedClickable(enabled = enabled, onClickLabel = "更换模型", '
                      'onClick = change, onLongClickLabel = "调整思考深度", onLongClick = longClick)', row)
        self.assertIn('testTag("priority-protocol:$index").combinedClickable(enabled = enabled && !editing, '
                      'role = Role.Button, onClick = protocol, onLongClick = longClick', row)
        self.assertIn('if (canAct && !drag.active && picker == null && apiIndex == null) open(entry)', text)
        self.assertIn('selected = protocol == entry.endpoint, enabled = canAct', text)

    def test_compression_confirmation_owner_and_failure_guards_stay(self):
        text = (SETTINGS / 'CompressionSettingsScreen.kt').read_text()
        self.assertIn('if (!page.active || !currentOwner()) return@post', text)
        self.assertIn('if (!editor.isCurrent(completed)) return@onSuccess', text)
        self.assertIn('fun current() = page.active && currentOwner() && !busy && confirmed === value', text)
        self.assertIn('if (current()) editor.prepareSave(', text)
        self.assertIn('onApply = { requested -> if (current()) {', ' '.join(text.split()))
        self.assertLess(text.index('if (!editor.isCurrent(completed))'), text.index('confirmed = settings'))
        self.assertIn('if (outcome.writesMayHaveOccurred) confirmed = null', text)
        self.assertNotIn('confirmed = requested', text)
        self.assertIn('worker.shutdown()', text)
        self.assertIn('editor.revoke()', text)
        self.assertIn('无法确认设置是否已保存，请核对后重新保存。', text)
        self.assertNotIn('draft = requested', text)

    def test_title_load_stays_disabled_and_saving_is_separate(self):
        host = (SRC / 'title/TitleModelSettingsScreen.kt').read_text()
        panel = (SRC / 'title/TitleModelSettingsPanel.kt').read_text()
        self.assertIn('var busy by remember(owner) { mutableStateOf(true) }', host)
        self.assertIn('owner.prepareLoad()?.let { execute(it, false) }', host)
        self.assertIn('if (!ownerCurrent() || !owner.isCurrent(result)) return', host)
        self.assertIn('if (result.failed && saving)', host)
        self.assertLess(host.index('settings = result.settings'), host.index('busy = false'))
        self.assertIn('scope.launch { execute(work, true) }', host)
        self.assertIn('enabled = displayed != null && !busy, saving = displayed != null && busy', host)
        priority = panel.split('internal fun TitleModelSettingsPanel(', 1)[1]
        self.assertIn('saving: Boolean,', priority)
        self.assertIn('enabled = enabled, saving = saving', priority.split('ModelPriorityPage(', 1)[1])

    def test_independent_model_and_pet_preserve_initial_load_and_closed_host(self):
        text = (SETTINGS / 'IndependentModelScreen.kt').read_text()
        self.assertEqual(text.count('saving = true'), 2)
        self.assertEqual(text.count('finally { busy = false; saving = false }'), 2)
        load = text.split('LaunchedEffect(store, slot)', 1)[1].split('fun applyPetModel', 1)[0]
        self.assertNotIn('saving = true', load)
        self.assertIn('controls.enabled, !controls.busy || controls.saving', text)
        self.assertIn('busy = controls.saving', text)
        pet = (SETTINGS / 'PetSettingsScreen.kt').read_text()
        self.assertIn('enabled && (!model.busy || model.saving)', pet)
        self.assertIn('busy = model.saving', pet)
        self.assertIn('enabled = !snapshot.closed', pet)

    def test_voice_transient_work_uses_busy_without_changing_its_guards(self):
        text = (SRC / 'VoiceSettingsPanel.kt').read_text()
        calls = re.findall(r'SettingsSwitchRow\([^\n]+', text)
        self.assertEqual({call.split(chr(34))[1] for call in calls}, {'启用语音转文字', '启用语音对话', '云端朗读', '启用豆包实时通话'})
        self.assertTrue(all('busy = busy' in call for call in calls))
        self.assertIn('if (!current() || busy) return', text)

    def test_android_regressions_cover_pending_pixels_lock_load_failure_and_no_retry(self):
        text = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/settings/SettingsSwitchBusyAppearanceTest.kt').read_text()
        self.assertEqual(len(re.findall(r'fun test\w+\(', text)), 5)
        self.assertIn('listOf(false, true)) for (checked in listOf(false, true))', text)
        self.assertIn('differentPixels(before, captureScreenNode(untouched))', text)
        self.assertIn('StoreGate(fail = true)', text)
        self.assertIn('StoreGate(openingsToSkip = 1)', text)
        self.assertIn('assertEquals(previousCalls + 2, calls.get())', text)
        self.assertIn('original.addSuppressed(caught)', text)
        self.assertIn('assertNull(editor.prepareLoad())', text)
        uncertain = text.split('fun testCompressionUnconfirmedSaveRequiresFreshLoadWithoutAutomaticRetry()', 1)[1]
        self.assertIn('StoreGate(fail = true, openingsToSkip = 1)', uncertain)
        before, after = uncertain.split('reopen()', 1)
        self.assertIn('assertIsNotEnabled().performTouchInput', before)
        self.assertIn('assertEquals(afterFailure, calls.get())', before)
        self.assertIn('assertEquals(committed, store.snapshot().automatic)', before)
        self.assertIn('assertNull(editor.prepareLoad())', after)
        self.assertIn('assertEquals(afterFailure + 1, calls.get())', after.split('loaded.performClick()', 1)[0])
        self.assertIn('assertEquals(afterFailure + 3, calls.get())', after)
        self.assertIn('assertEquals(!committed, store.snapshot().automatic)', after)
        self.assertIn('finally { saving.release.countDown() }', text)
        self.assertNotRegex(text, r'Thread\.sleep|delay\(')


if __name__ == '__main__':
    unittest.main()
