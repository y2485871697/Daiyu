"""Voice disclosure and account-action presentation, without network or storage writes."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'app/src/main/kotlin/app/daiyu/android'


def block(text, marker):
    start = text.index('{', text.index(marker))
    depth = 0
    for i in range(start, len(text)):
        depth += (text[i] == '{') - (text[i] == '}')
        if depth == 0:
            return text[start + 1:i]
    raise AssertionError(marker)


class VoiceDisclosureButtonsContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.panel = (SRC / 'VoiceAccountPanel.kt').read_text()
        cls.components = (SRC / 'VoiceSettingsComponents.kt').read_text()

    def test_advanced_keeps_its_title_and_shared_bidirectional_motion(self):
        advanced = block(self.panel, 'StudioPanel(Modifier.testTag("voice-create-advanced-card"))')
        self.assertIn('SettingsRow("高级：新建后付费音色"', advanced)
        self.assertNotIn('收起高级设置', advanced)
        self.assertIn('settingsDisclosureRotation(advancedCreation)', advanced)
        self.assertIn('SettingsExpandableContent(advancedCreation)', advanced)
        self.assertIn('SettingsSwitchRow("新建后付费音色", postpaid, enabled = enabled)', advanced)
        self.assertNotIn('if (advancedCreation) SettingsSwitchRow', advanced)

    def test_import_modes_reset_id_and_creation_keeps_manual_disclosure(self):
        imported = block(self.panel, 'if (page == "IMPORT") item')
        self.assertIn('StudioImportMode(manualId, enabled)', imported)
        self.assertIn('manualId = manual; existingId = ""; confirmation = null', imported)
        self.assertIn('AccountField("已有音色 ID", existingId, busy)', imported)
        for marker in ('StudioPanel(Modifier.testTag("voice-create-manual-card"))',):
            with self.subTest(marker=marker):
                content = block(self.panel, marker)
                self.assertIn('SettingsRow("备用方式：从控制台复制 ID"', content)
                self.assertIn('settingsDisclosureRotation(manualId)', content)
                self.assertIn('SettingsExpandableContent(manualId)', content)
                self.assertNotIn('if (manualId) {', content)
                self.assertIn('manualId = !manualId', content)
                self.assertIn('if (current()) uriHandler.openUri(', content)
                self.assertIn('AccountField(', content)
        self.assertEqual(1, self.panel.count('SettingsExpandableContent(manualId)'))

    def test_clone_account_uses_only_toolbar_check_and_keeps_shared_pill_intact(self):
        self.assertIn('internal fun VoiceAccountSaveButton(', self.components)
        button = self.components.split('internal fun VoiceAccountSaveButton(', 1)[1].split('\ninternal fun ', 1)[0]
        for token in ('assistantPreviewPalette()', 'color = colors.primary', 'textColor = colors.onPrimary',
                      'ButtonDefaults.textButtonColorsPrimary(', '.fillMaxWidth().testTag(tag)',
                      'minHeight = 50.dp, cornerRadius = 16.dp', 'enabled = enabled'):
            self.assertIn(token, button)
        self.assertNotIn('Color(0x', button)
        form = (SRC / 'DoubaoAccountForm.kt').read_text()
        toolbar = block(form, 'private fun AccountToolbar(')
        self.assertEqual(1, form.count('testTag("voice-account-save")'))
        self.assertLess(toolbar.index('Text(title,'), toolbar.index('testTag("voice-account-save")'))
        self.assertIn('Icon(DaiyuIcons.Check, "保存"', toolbar)
        self.assertIn('enabled = canSave && !busy', toolbar)
        self.assertIn('if (busy) CircularProgressIndicator(', toolbar)
        for obsolete in ('VoiceAccountSaveButton(', 'Text("保存', 'TextButton(', '.background('):
            self.assertNotIn(obsolete, toolbar)
        self.assertNotIn('VoiceAccountSaveButton(', form)
        self.assertIn('DoubaoAccountForm(accountKey,', self.panel)
        self.assertIn('DoubaoAccountForm(accountKeyDraft,', (SRC / 'VoiceSettingsPanel.kt').read_text())
        self.assertNotIn('voice-sync-save', self.panel)
        self.assertNotIn('SettingsRow("保存账户信息"', self.panel)

    def test_sync_save_still_fetches_projects_before_encrypted_save(self):
        form = (SRC / 'DoubaoAccountForm.kt').read_text()
        storage = block(form, 'suspend fun VoiceAccountResources.saveDoubaoAccess(')
        ordered = ['require(draft.valid(target.key))', 'if (draft.empty) return null',
                   'VoiceAccountIdentity.from(target.speech())', 'projects.list(a, s)',
                   'currentCoroutineContext().ensureActive()', 'withContext(Dispatchers.IO)',
                   'preferences.save(identity.fingerprint, a, s, selected.name)']
        self.assertEqual(sorted(storage.index(s) for s in ordered), [storage.index(s) for s in ordered])
        self.assertNotIn('voices.create(', storage)
        self.assertNotIn('preferences.clear(', storage)


if __name__ == '__main__':
    unittest.main()
