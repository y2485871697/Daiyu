"""Keep candidate fixtures aligned with the live controls and persistence boundaries."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'
MAIN = ROOT / 'app/src/main/kotlin/app/daiyu/android'


class CandidateCurrentFixtureContractTests(unittest.TestCase):
    def test_native_search_fixture_has_a_supported_model_before_controller_creation(self):
        fixture = (DEVICE / 'RunControlFixture.kt').read_text()
        self.assertLess(fixture.index('settings.save(initialSettings)'), fixture.index('controller=ChatController('))
        search = (DEVICE / 'ResponsesSearchSettingsActivityTest.kt').read_text()
        for token in ('initialSettings = app.daiyu.android.storage.ModelSettings(',
                      '"https://api.openai.com/v1", "gpt-4o-search-preview"',
                      'awaitModelSearchEditorClosed()', 'assertEquals(0, fixture.opens.get())',
                      'assertEquals(before.endpoint, fixture.settings.load().endpoint)'):
            self.assertIn(token, search)

    def test_retained_cache_choice_does_not_call_a_detached_haptic_modifier(self):
        source = (MAIN / 'ui/screens/settings/ProviderSettingsComponents.kt').read_text()
        for token in ('val select: () -> Unit =', 'visit == menuVisit && expanded && currentEnabled',
                      'lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)',
                      'this[RetainedProviderChoice] = select', 'onClick = select'):
            self.assertIn(token, source)
        device = (DEVICE / 'RequestBodyFieldsActivityTest.kt').read_text()
        body = device.split('fun testPausedCacheChoiceCannotChangeTheDraftOrSaveAfterReopening()', 1)[1]
        self.assertIn('.config[app.daiyu.android.ui.screens.settings.RetainedProviderChoice]', body)
        self.assertNotIn('.config[SemanticsActions.OnClick].action', body)
        for token in ('realPauseResume(activity, atPause =', 'assertEquals(initial, draft)',
                      'assertNull(saved); assertEquals(0, saveCount)',
                      'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, body)

    def test_preset_commits_preserve_neighbors_not_the_old_target_snapshot(self):
        source = (DEVICE / 'SubAgentSettingsProfileSheetTest.kt').read_text()
        for method, expected in (
            ('testSettingsMenuDeleteCancelPreservesAllAndConfirmRemovesOnlyTarget', 'before.copy(profiles = listOf(neighbor))'),
            ('testSettingsRenameCancelThenConfirmPersistsOnlyTheSelectedProfile', 'expected'),
            ('testSettingsAddAndDirectEditsPersistOnlyTheSelectedPresetInDarkTheme', 'expected'),
        ):
            body = source.split('fun ' + method + '()', 1)[1].split('\n    fun ', 1)[0]
            self.assertIn('if (it.id == owner.value) it.copy(config = ' + expected + ') else it', body)
            self.assertIn('assertEquals(otherBefore, repository.snapshot(otherOwner))', body)
            self.assertIn('assertEquals(conversationBefore, repository.snapshot(conversation))', body)
        self.assertIn('SemanticsProperties.Selected', source)

    def test_skill_removal_targets_the_shared_native_delete_confirmation(self):
        source = (DEVICE / 'SkillInstallScreenTest.kt').read_text()
        self.assertNotIn('"skills-confirm-remove"', source)
        self.assertIn('ready("dialog-confirm")', source)
        self.assertIn('config[RetainedSkillRemovalCancel]', source)
        self.assertIn('mainThread { oldCancel() }', source)
        self.assertIn('assertTrue(skills.user.list().isEmpty())', source)

    def test_cas_checks_the_current_complete_schema_without_changing_cas_behavior(self):
        source = (DEVICE / 'assistants/AssistantProfileCasDatabaseTest.kt').read_text()
        self.assertIn('"enabled_skill_ids", "position", "auto_memory_write_enabled"', source)
        self.assertNotIn('assertEquals(9,', source)
        for token in ('stale { first.compareAndSet(original,', 'stale { first.compareAndSet(saved,',
                      'assertNull(restored.read(original.id))', 'assertEquals(1, winners.get())'):
            self.assertIn(token, source)
