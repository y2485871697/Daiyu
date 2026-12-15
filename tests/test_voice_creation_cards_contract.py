"""Creation presentation and callback guards; no network, recording or paid calls."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/kotlin/app/daiyu/android"


def block(text, marker):
    start = text.index("{", text.index(marker))
    depth = 0
    for index in range(start, len(text)):
        depth += (text[index] == "{") - (text[index] == "}")
        if depth == 0:
            return text[start + 1:index]
    raise AssertionError(marker)


class VoiceCreationCardsContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.panel = (SRC / "VoiceAccountPanel.kt").read_text()
        first = 'if (page == "CREATE" && step == 0)'
        if first not in cls.panel:
            first = 'if (page == "IMPORT" || (page == "CREATE" && step == 0))'
        cls.steps = [block(cls.panel, first)] + [
            block(cls.panel, f'if (page == "CREATE" && step == {step})') for step in (1, 2)]

    def test_creation_and_siblings_share_the_studio_gutter(self):
        scaffold = (SRC / "VoicePersonalScaffold.kt").read_text()
        self.assertIn('Column(Modifier.padding(horizontal = gutter).widthIn(', scaffold)
        self.assertNotIn('settingsStyle', scaffold)
        self.assertNotIn('settingsStyle', self.panel)
        self.assertNotIn('MiuixScaffoldPage', scaffold)
        self.assertIn('LocalSettingsPageStyle provides true', scaffold)

    def test_each_step_uses_independent_shared_cards_without_custom_paint(self):
        cards = [
            ['name', 'advanced', 'sync', 'manual', 'next-sample'],
            ['sample', 'next-confirm'],
            ['summary', 'consent', 'submit'],
        ]
        for step, ids in zip(self.steps, cards):
            for card in ids:
                container = 'Box' if card.startswith('next-') or card == 'submit' else 'StudioPanel'
                self.assertIn(f'item {{ {container}(Modifier.testTag("voice-create-{card}-card"))', step)
            for old in ('VoiceSettingsCard', 'TextButton(', '.background(', '.clip('):
                self.assertNotIn(old, step)
        self.assertIn('StudioLine("声音名称", name)', self.steps[2])
        self.assertIn('if (postpaid) "新建后付费音色" else creationSlotId', self.steps[2])

    def test_first_step_preserves_edit_selection_fallback_and_navigation(self):
        first = self.steps[0]
        for required in (
            'name = it.take(80); confirmation = null',
            'SettingsExpandableContent(advancedCreation)',
            'SettingsSwitchRow("新建后付费音色", postpaid, enabled = enabled)',
            'StudioItem("选择音色名额"',
            'if (resources.voices.state.value.any { it.account == account?.fingerprint &&',
            'else navigate("SYNC")',
            'if (busy) null else ({ manualId = !manualId })',
            'AccountField("名额 ID", manualSlotId, busy)',
            'if (!enabled || name.isBlank() || (!postpaid && (!creationSlotId.matches(Regex("S_[A-Za-z0-9_-]+")) || voices.firstOrNull { it.id == creationSlotId }?.canTrain == false))) null',
            'step = 1; agreed = false',
        ):
            self.assertIn(required, first)
        self.assertNotIn('voice-create-slots-card', first)
        self.assertNotIn('SettingsRadioRow(', first)
        self.assertNotIn('resources.voices.create(', first)

    def test_creation_sources_are_separate_and_visibility_is_mutually_exclusive(self):
        first = self.steps[0]
        self.assertIn('var manualSlotId by remember(frozenConfiguration.revision)', self.panel)
        self.assertIn('if (manualSlotId.isBlank()) item { StudioPanel', first)
        self.assertIn('if (!postpaid && manualSlotId.isBlank()) item { StudioPanel', first)
        self.assertIn('if (!postpaid && slotId.isBlank()) item { StudioPanel', first)
        self.assertIn('AccountField("名额 ID", manualSlotId, busy)', first)
        self.assertIn('manualSlotId = it; slotId = ""; postpaid = false', first)
        self.assertIn('if (it) { slotId = ""; manualSlotId = ""; manualId = false }', first)
        self.assertIn('val creationSlotId = manualSlotId.trim().ifBlank { slotId }', self.panel)

    def test_next_verifies_cloud_slot_before_recording_and_toasts_missing_id(self):
        first = self.steps[0]
        self.assertIn('if (postpaid) { clearPageFeedback(); step = 1; agreed = false }', first)
        self.assertIn('resources.voices.findTrainingSlot(speech!!, id, a, s, p)', first)
        self.assertIn('page == "CREATE" && step == 0 && !postpaid', first)
        self.assertIn('creationSlotId == id && ak == a && sk == s && project == p', first)
        self.assertIn('feedback.visit == origin', first)
        self.assertIn('Toast.makeText(context, message, Toast.LENGTH_SHORT).show()', first)
        self.assertIn('remote == null -> "没有该名额 ID"', first)
        self.assertIn('!remote.canTrain', first)
        self.assertLess(first.index('findTrainingSlot('), first.index('remote == null'))
        self.assertNotIn('readSample(', first)
        self.assertNotIn('resources.voices.create(', first)

    def test_picker_admission_is_separate_from_configuration_warning(self):
        host = (SRC / 'ProductionVoiceAccountPage.kt').read_text()
        self.assertIn('configurationCurrent = ::configurationCurrent,', host)
        self.assertIn('fun configurationCurrent() = if (standalone) runtime.accountCurrent(frozen) else runtime.current(frozen, profile)', host)
        self.assertIn('&& latestCurrent() },', host)
        self.assertIn('fun current() = latestCurrent(frozenConfiguration) && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)', self.panel)
        self.assertNotIn('if (!latestCurrent(frozenConfiguration)) item', self.panel)
        self.assertNotIn('checkCreationOnce', self.steps[1])
        final = self.steps[2]
        self.assertEqual(1, self.panel.count('resources.voices.checkCreationOnce('))
        self.assertLess(final.index('resources.voices.create('), final.index('resources.voices.checkCreationOnce('))
        self.assertIn('current() && page == "LIST" && feedback.visit == listVisit', final)

    def test_sample_selection_does_not_read_or_upload_audio(self):
        sample = self.steps[1]
        for required in ('"voice-training-sample"', 'if (!enabled || pickerPending) null',
                         'samplePicker.begin(frozenConfiguration.revision)', 'picker.launch("audio/*")',
                         '未能打开录音选择器', 'if (!enabled || sampleUri == null) null',
                         'step = 2; agreed = false'):
            self.assertIn(required, sample)
        self.assertNotIn('readSample(', sample)
        self.assertNotIn('resources.voices.create(', sample)

    def test_submission_executes_directly_with_consent_and_one_original_request(self):
        final = self.steps[2]
        for required in ('SettingsSwitchRow("我有权使用此录音并同意本次上传制作", agreed, enabled = enabled)',
                         'testTag("voice-training-submit")', 'if (!enabled || !agreed || sampleUri == null) null',
                         'execute("制作结果未知，请先在原音色菜单查询状态，以免重复提交。")', 'PersonalVoices.readSample(context, uri)',
                         'if (!current() || feedback.visit != origin) throw CancellationException("account_page_changed")',
                         'resources.voices.create(speech!!, sample, n, slot, confirmed = true)',
                         'finally { sample.clear(); sampleUri = null; agreed = false }'):
            self.assertIn(required, final)
        self.assertNotIn('ask(', final)
        self.assertEqual(1, final.count('resources.voices.create('))
        self.assertIn('录音读取失败，请检查文件格式、大小与访问权限。', final)
        self.assertLess(final.index('return@execute'), final.index('resources.voices.create('))
        self.assertIn('confirmation === pending && enabled', self.panel)
        self.assertIn('confirmation = null; operation?.cancel(); preview.stop()', self.panel)

    def test_all_creation_steps_omit_static_small_descriptions_but_keep_actual_values(self):
        for step in self.steps:
            self.assertNotIn('SettingsNote(', step)
        self.assertIn('voiceSlotSummary(voice)', self.panel)
        self.assertIn('personalVoiceSlotTitle(it.value, it.index)', self.steps[0])
        self.assertIn('if (sampleUri == null) "从设备选择单人录音" else sampleName', self.steps[1])
        self.assertNotIn('选择文件不会上传', self.steps[1])
        self.assertIn('StudioLine("声音名称", name)', self.steps[2])
        self.assertIn('if (postpaid) "新建后付费音色" else creationSlotId', self.steps[2])
        self.assertIn('AccountField("名额 ID", manualSlotId, busy)', self.steps[0])

    def test_creation_entry_and_return_do_not_reuse_another_pages_notice(self):
        begin = block(self.panel, 'fun beginFlow(target: String)')
        self.assertIn('navigate(target)', begin)
        self.assertIn('clearPageFeedback()', block(self.panel, 'fun navigate(target: String)'))
        back = block(self.panel, 'fun back()')
        self.assertIn('clearPageFeedback()', back)
        self.assertIn('page = parentPage', back)
        self.assertIn('if (notice.isNotBlank()) item { SettingsNote(notice) }', self.panel)
        self.assertIn('previewState.error?.let', self.panel)
        self.assertIn('if (lifecycleState == Lifecycle.State.RESUMED && !latestConfigurationCurrent()) item', self.panel)
        self.assertIn('catch (cancelled: CancellationException) { throw cancelled }', self.panel)

    def test_import_has_a_separate_card_and_query_only_path(self):
        self.assertIn('if (page == "IMPORT") item', self.panel)
        imported = block(self.panel, 'if (page == "IMPORT") item')
        for required in ('StudioPanel {', 'AccountField("备注名称（可空）", name, busy)',
                         'StudioItem("选取我的名额"',
                         'AccountField("已有音色 ID", existingId, busy)',
                         'if (!enabled || !DoubaoVoiceIdentity.isPersonal(existingId.trim())) null',
                         'resources.voices.importExisting(speech!!, id, n)'):
            self.assertIn(required, imported)
        self.assertNotIn('SettingsCard(', imported)
        self.assertNotIn('resources.voices.create(', imported)


if __name__ == '__main__':
    unittest.main()
