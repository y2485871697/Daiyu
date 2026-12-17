"""Model selection and explicit switch requests have separate production entry points."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / 'app/src/main/kotlin/app/daiyu/android'
UI = MAIN / 'ui/screens/settings'


class ModelSelectionSwitchStateContract(unittest.TestCase):
    def test_compression_model_selection_keeps_automatic_independent(self):
        screen = (UI / 'CompressionSettingsScreen.kt').read_text()
        page = screen.split('ModelPriorityPage(', 1)[1].split('\n}', 1)[0]
        self.assertIn('automatic = value.automatic', page)
        self.assertIn('custom = value.summaryModel != null', page)
        self.assertIn('onAutomatic = { save(value.copy(automatic = it)) }', page)
        custom, apply = page.split('onCustom = ', 1)[1].split('onApply = { requested ->', 1)
        self.assertIn('save(value.copy(summaryModel = value.priorities.firstOrNull()?.binding?.takeIf { use }))', custom)
        self.assertIn('val settings = value.copy(summaryModel = queue.firstOrNull()?.binding,', apply)
        self.assertIn('priorities = queue)', apply)
        self.assertNotIn('automatic =', custom + apply)
        self.assertIn('added.forEach { choice -> source.withModel(choice)', apply)
        self.assertIn('check(provider.protocol in summaryProtocols)', apply)

    def test_disabled_compression_selection_retains_the_confirmed_binding(self):
        screen = (UI / 'CompressionSettingsScreen.kt').read_text()
        self.assertIn('is CompressionSettingsEditor.Outcome.Saved -> outcome.snapshot', screen)
        self.assertIn('completed to snapshot?.displaySettings(source)', screen)
        self.assertIn('val binding = settings.summaryModel ?: return settings', screen)
        self.assertIn('if (settings.priorities.isNotEmpty()) return settings', screen)
        self.assertIn('return settings.copy(priorities = listOf(item))', screen)
        editor = (MAIN / 'context/CompressionSettingsEditor.kt').read_text()
        self.assertIn('priorities = it.settings.priorities.toList()', editor)
        readback = editor.split('compressionStore().save(request.settings)', 1)[1]
        self.assertIn('val settings = compressionStore().snapshot()', readback)
        self.assertLess(readback.index('check(settings == request.settings)'), readback.index('Outcome.Saved('))
        self.assertIn('val value = confirmed ?: ProductionCompressionSettings()', screen)
        self.assertIn('val existing = value.priorities.associateBy { it.key }', screen)
        store = (MAIN / 'context/ProductionCompressionSettings.kt').read_text()
        self.assertIn('.putPriorities(settings.priorities)', store)
        self.assertIn('priorities = json.readPriorities()', store)

    def test_unconfigured_switch_waits_for_nonempty_batch_before_enabling(self):
        page = (UI / 'ModelPriorityPage.kt').read_text()
        switch = page.split('SettingsSwitchRow(customLabel,', 1)[1].split('if (custom) item(', 1)[0]
        self.assertIn('if (use && entries.isEmpty()) picker = -1 else onCustom(use)', switch)
        self.assertEqual(switch.count('onCustom('), 1)
        self.assertNotIn('onApply(', switch)
        picker = page.split('picker?.let { index ->', 1)[1].split('apiIndex?.let', 1)[0]
        self.assertIn('val selected = entries.getOrNull(index)?.key', picker)
        self.assertIn('multiple = selected == null', picker)
        self.assertIn('if (canAct && choices.isNotEmpty())', picker)
        self.assertIn('choices.distinctBy { it.key }.filterNot { it.key in excluded }.map { it.priorityEntry() }', picker)
        self.assertIn('if (selected == null && added.isNotEmpty()) onApply(entries + added)', picker)
        self.assertNotIn('onCustom(', picker)
        self.assertNotIn('onAutomatic(', picker)

    def test_title_separates_choose_from_explicit_enable_and_persists_the_intent(self):
        panel = (MAIN / 'title/TitleModelSettingsPanel.kt').read_text().split('ModelPriorityPage(', 1)[1]
        self.assertIn('automatic = settings.automatic', panel)
        self.assertIn('onAutomatic = onAutomatic, onCustom = onCustom', panel)
        self.assertIn('onApply = onApply', panel)
        screen = (MAIN / 'title/TitleModelSettingsScreen.kt').read_text()
        self.assertIn('onAutomatic = { value -> save { owner.prepareAutomatic(it, value) } }', screen)
        self.assertIn('onCustom = { value -> save { owner.prepareCustom(it, value) } }', screen)
        self.assertIn('onApply = { entries -> save { owner.prepareApply(it, source, entries) } }', screen)
        editor = (MAIN / 'title/TitleModelSettingsEditor.kt').read_text()
        self.assertIn('it.setAutomatic(settings.revision, value)', editor)
        self.assertIn('it.setCustom(settings.revision, value)', editor)
        self.assertIn('check(current.revision == settings.revision)', editor)
        self.assertIn('store.replace(current.revision, entries)', editor)
        store = (MAIN / 'title/TitleModelSettingsStore.kt').read_text()
        self.assertIn('update(it, automatic = automatic)', store)
        self.assertIn('update(it, enabled = enabled)', store)
        self.assertIn('update(it, enabled = entries.isNotEmpty(), entries = entries)', store)
        self.assertIn('automatic: Boolean = current.automatic', store)
        self.assertIn('enabled: Boolean = current.enabled, entries: List<TitleModelEntry> = current.entries', store)
        self.assertIn('require(!settings.enabled || entries.isNotEmpty())', store)

    def test_vision_preserves_switch_state_without_changing_pet_selection(self):
        screen = (UI / 'IndependentModelScreen.kt').read_text()
        self.assertIn('onChoose = { if (!busy) { selectionEnabled = record?.enabled == true; picker = true } }', screen)
        self.assertIn('if (it) { selectionEnabled = true; picker = true } else disable()', screen)
        self.assertIn('val enabled = slot == IndependentModelSettings.Slot.PET || selectionEnabled', screen)
        self.assertIn('store.save(slot, settings, assistantId, enabled, images)', screen)
        self.assertLess(screen.index('val enabled = slot'), screen.index('source.withModel(choice)'))

    def test_dismissal_does_not_save_or_enable(self):
        self.assertIn('onDismiss = { picker = false }', (UI / 'IndependentModelScreen.kt').read_text())
        page = (UI / 'ModelPriorityPage.kt').read_text()
        self.assertIn('onDismiss = { picker = null }', page)
        self.assertIn('onDismiss = { apiIndex = null }', page)
        self.assertIn('val rows = editing ?: entries', page)
        self.assertIn('remove = { editing = rows.filterIndexed { i, _ -> i != index } }', page)
        self.assertIn('move = { editing = rows.priorityMove(index, index + it) }', page)
        self.assertIn('ActionLabel("取消", available) { editing = null }', page)
        self.assertIn('val leave = { if (editing != null) editing = null else onBack() }', page)
        self.assertIn('PageBackHandler(enabled = editing != null, onBack = { editing = null })', page)
        self.assertIn('ActionLabel("完成", available) { if (rows != entries) onApply(rows) editing = null }', ' '.join(page.split()))


if __name__ == '__main__':
    unittest.main()
