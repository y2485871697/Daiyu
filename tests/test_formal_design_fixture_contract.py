"""Keep behavioral coverage when instrumented fixtures follow the chosen product design."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
TESTS = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'


def method(source, name):
    body = source.split('fun ' + name + '(', 1)[1]
    return body.split('\n    fun ', 1)[0].split('\n    private fun ', 1)[0]


class FormalDesignFixtureContractTests(unittest.TestCase):
    def test_bodyless_provider_confirmation_still_checks_cancel_and_hit_targets(self):
        source = (TESTS / 'ProviderSettingsLayoutActivityTest.kt').read_text()
        body = method(source, 'testProviderTopBarHasSeparateSaveAndDeleteIconsAndCancelKeepsConfiguration')
        for token in ('providerSave().assertContentDescriptionEquals("保存配置").assertIsNotEnabled()',
                      'providerDelete().assertIsEnabled()', 'listOf(saveTouch, deleteTouch)',
                      'minOf(target.width, target.height) >= 48f * density - 1f',
                      'deleteTouch.right <= saveTouch.left', 'delete.performClick()',
                      'ui.onNodeWithText("不会自动切换", substring = true).assertDoesNotExist()',
                      'listOf("dialog-confirm", "dialog-cancel")',
                      'touch.width / density >= 48f', 'touch.height / density >= 48f',
                      'node("dialog-cancel").performTouchInput { click() }',
                      'assertEquals(before, fixture.controller.providers.snapshot())',
                      'assertEquals(settingsBefore, fixture.settings.load())',
                      'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, body)

    def test_confirmed_provider_delete_retains_enabled_neighbor_without_switching(self):
        source = (TESTS / 'ProviderSettingsLayoutActivityTest.kt').read_text()
        body = method(source, 'testConfirmedFooterDeletionClearsCurrentProviderAndReturnsToDirectory')
        for token in ('enabled = true', 'assertTrue(survivor.enabled)',
                      'node("dialog-confirm").performClick()',
                      'assertEquals(listOf(survivor), providers.snapshot().providers)',
                      'assertNull(fixture.controller.providers.snapshot().activeSlotId)',
                      'backToChat(activity)', 'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, body)
        self.assertEqual(2, body.count('assertEquals(listOf(survivor), providers.snapshot().providers)'))
        self.assertEqual(2, body.count('assertNull(fixture.controller.providers.snapshot().activeSlotId)'))

    def test_settings_nested_model_touch_waits_ime_geometry_and_picker_enter(self):
        source = (TESTS / 'SubAgentSettingsProfileSheetTest.kt').read_text()
        body = method(source, 'openDraftModelPicker')
        order = ('val field = ui.onNodeWithContentDescription("草稿模型").scrollToVisible()',
                 'awaitNodeWindowFocus(field)', 'dismissIme()',
                 'awaitImeFrame(field, visible = false)', 'awaitNodeTouchReady(field)',
                 'field.assertIsEnabled().performClick()', 'ui.waitUntil(5_000)',
                 'ui.onAllNodesWithTag("chat-model-picker").fetchSemanticsNodes().size == 1',
                 'awaitDialogEnter(node("chat-model-picker"))')
        positions = [body.index(token) for token in order]
        self.assertEqual(sorted(positions), positions)
        self.assertIn('openDraftModelPicker()', method(source, 'chooseDraftModel'))
        self.assertIn('openDraftModelPicker()', method(source, 'testSettingsAddAndDirectEditsPersistOnlyTheSelectedPresetInDarkTheme'))
        for token in ('assertIsEnabled().performClick()', 'assertIsSelected()', 'dismissNestedChoice()', 'assertSheet()'):
            self.assertIn(token, method(source, 'chooseDraftModel'))

    def test_settings_draft_cancel_keeps_invalid_and_valid_transactional_paths(self):
        source = (TESTS / 'SubAgentSettingsProfileSheetTest.kt').read_text()
        invalid = method(source, 'testSettingsAddDraftOutsideDiscardsAllChangesIncludingInvalidParallel')
        for token in ('chooseDraftModel()', 'val tier = SubAgentTaskTier.entries.last()',
                      'performTextReplacement("-1")', 'confirm().assertIsNotEnabled()',
                      'dismissForm()', 'nameField("子代理 2").assertExists()',
                      'assertEquals(before, repository.snapshot(owner))'):
            self.assertIn(token, invalid)
        valid = method(source, 'testAddingKeepsCancelAndDoesNotExposeDeleteOrWriteConfiguration')
        for token in ('chooseDraftModel()', 'performTextReplacement("3")',
                      'confirm().assertIsEnabled()', 'hasText("取消")',
                      'node("subagent-config-window").assertDoesNotExist()',
                      'assertEquals(before, repository.snapshot(owner))'):
            self.assertIn(token, valid)

    def test_menu_delete_keeps_cancellation_owner_isolation_and_exact_survivor(self):
        source = (TESTS / 'SubAgentSettingsProfileSheetTest.kt').read_text()
        menu = method(source, 'openExistingActions')
        self.assertIn('hasText("配置") and hasClickAction()).assertDoesNotExist()', menu)
        for label in ('重命名', '删除'):
            self.assertIn('hasText("' + label + '") and hasClickAction()).assertIsDisplayed()', menu)
        body = method(source, 'testSettingsMenuDeleteCancelPreservesAllAndConfirmRemovesOnlyTarget')
        for token in ('node("dialog-cancel").assertIsEnabled().performTouchInput { click() }',
                      'assertEquals(before, repository.snapshot(owner))',
                      'node("dialog-confirm").assertIsEnabled().performTouchInput { click() }',
                      'assertEquals(before.copy(profiles = listOf(neighbor)), repository.snapshot(owner))',
                      'assertEquals(otherBefore, repository.snapshot(otherOwner))',
                      'assertEquals(conversationBefore, repository.snapshot(conversation))',
                      'assertEquals(presetsBefore.map { if (it.id == owner.value) it.copy(config = before.copy(profiles = listOf(neighbor)).group()) else it },',
                      'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, body)

    def test_direct_edits_keep_real_clicks_exact_persistence_and_owner_isolation(self):
        source = (TESTS / 'SubAgentSettingsProfileSheetTest.kt').read_text()
        body = method(source, 'testSettingsAddAndDirectEditsPersistOnlyTheSelectedPresetInDarkTheme')
        for token in ('openGroup(dark = true)', 'awaitNodeWindowFocus(confirmButton)',
                      'dismissIme()', 'awaitImeFrame(confirmButton, visible = false)',
                      'awaitNodeTouchReady(confirmButton)', 'confirmButton.assertIsEnabled().performClick()',
                      'assertEquals(3, added.parallelLimit)',
                      'ui.onNodeWithContentDescription("设置Existing worker任务分工").scrollToVisible().performClick()',
                      'ui.onNodeWithContentDescription("Existing worker模型").scrollToVisible().performClick()',
                      'node("chat-model-option:${alternate.id}").assertIsEnabled().performClick()',
                      'assertEquals(added, repository.snapshot(owner).profiles.single { it.id == added.id })',
                      'assertEquals(otherBefore, repository.snapshot(otherOwner))',
                      'assertEquals(conversationBefore, repository.snapshot(conversation))',
                      'assertEquals(presetsBefore.map { if (it.id == owner.value) it.copy(config = expected.group()) else it },',
                      'assertEquals(expected, reopened.snapshot(owner))', 'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, body)

    def test_rename_uses_real_menu_and_preserves_cancel_and_rebuilt_repository(self):
        source = (TESTS / 'SubAgentSettingsProfileSheetTest.kt').read_text()
        body = method(source, 'testSettingsRenameCancelThenConfirmPersistsOnlyTheSelectedProfile')
        for token in ('hasText("重命名") and hasClickAction()).performClick()',
                      'performTextReplacement("Discarded rename")',
                      'node("dialog-cancel").performTouchInput { click() }',
                      'assertEquals(before, repository.snapshot(owner))',
                      'performTextReplacement("  Renamed worker  ")',
                      'if (it.id == original.id) it.copy(name = "Renamed worker") else it',
                      'assertEquals(neighbor, repository.snapshot(owner).profiles.single { it.id == neighbor.id })',
                      'assertEquals(expected, reopened.snapshot(owner))',
                      'assertEquals(otherBefore, reopened.snapshot(otherOwner))',
                      'assertEquals(conversationBefore, reopened.snapshot(conversation))'):
            self.assertIn(token, body)

    def test_full_workflow_unmount_resets_inner_state_but_explicit_reopen_still_works(self):
        source = (TESTS / 'ui/screens/chat/conversation/ReasoningWorkflowTest.kt').read_text()
        helper = method(source, 'awaitWorkflowDetailUnmounted')
        self.assertIn('ui.waitUntil(5_000)', helper)
        self.assertIn('ui.mainClock.advanceTimeByFrame()', helper)
        self.assertIn('ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()', helper)
        self.assertNotIn('Thread.sleep', helper)
        order = method(source, 'testWorkflowOrderIndependentDisclosureAndNoDuplicateTopCard')
        reset = order.split('awaitWorkflowDetailUnmounted(second)', 1)[1]
        for token in ('assertDisclosure(first, expanded = false)', 'assertDisclosure(second, expanded = false)',
                      'ui.onNodeWithTag(second).performClick()', 'assertDisclosure(second, expanded = true)',
                      'ui.onNodeWithText("answer").assertIsDisplayed()'):
            self.assertIn(token, reset)
        tools = method(source, 'testRunningFlowStartsExpandedAndFullClosureResetsInnerDisclosure')
        self.assertEqual(2, tools.count('awaitWorkflowDetailUnmounted("tool-step:t1")'))
        for token in ('manual full closure resets tool disclosure', 'terminal full closure resets tool disclosure',
                      'tool can explicitly reopen after reset', 'updated terminal receipt'):
            self.assertIn(token, tools)
        protocol = method(source, 'testProtocolTailAndThoughtCompletionKeepOneExpandedWorkflow')
        reset = protocol.split('awaitWorkflowDetailUnmounted("work-reasoning:r1")', 1)[1]
        for token in ('assertDisclosure("reported-reasoning-header:$key:reasoning:r1", expanded = false)',
                      'assertDisclosure("reported-reasoning-header:$key:reasoning:r2", expanded = false)',
                      'ui.onNodeWithTag("reported-reasoning-header:$key:reasoning:r1").performClick()',
                      'ui.onNodeWithTag("reported-reasoning-header:$key:reasoning:r2").performClick()'):
            self.assertIn(token, reset)
