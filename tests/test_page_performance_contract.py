"""Keep expensive projections off the frame path without changing execution authority."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / 'app/src/main/kotlin/app/daiyu/android'


class PagePerformanceContract(unittest.TestCase):
    def test_streaming_reuses_mounted_projections_independently_of_the_small_lru(self):
        source = (MAIN / 'ui/screens/chat/conversation/ToolPresentationCache.kt').read_text()
        self.assertIn('class Slot(block: MessageBlock.Tool) : WeakReference<MessageBlock.Tool>(block)', source)
        self.assertIn('buckets[System.identityHashCode(block)]?.firstOrNull { it.get() === block }', source)
        self.assertLess(source.index('slot?.presentation?.let { return it }'), source.index('val key = key(block)'))
        self.assertIn('mounted.retain { sources.containsKey(it) }', source)
        self.assertIn('val fixed: Map<Int, List<Slot>>, val live: List<Slot>', source)
        self.assertIn('slot.get()?.let { candidate.matches(it) } == true', source)
        self.assertIn('if (block == null || (block !in earlier && !live.containsKey(block))) mounted.remove(slot)', source)
        self.assertNotIn('private val mounted = IdentityHashMap', source)
        self.assertIn('mounted.clear()', source)
        mapper = (MAIN / 'ui/screens/chat/conversation/ChatTurnMapper.kt').read_text()
        self.assertIn('presentations?.retain(history)', mapper)
        runtime = (ROOT / 'app/src/test/kotlin/app/daiyu/android/ui/screens/chat/conversation/ToolPresentationCacheTest.kt').read_text()
        self.assertIn('mountedHistoryLargerThanTheLruBudgetDoesNotReparseOnEveryStreamChunk', runtime)

    def test_sidebar_navigation_does_not_republish_chat_before_changing_pages(self):
        source = (MAIN / 'MainActivity.kt').read_text()
        for entry in ('onOpenSettings', 'onOpenModelProviders', 'onOpenUsageStats', 'onOpenSkills', 'onOpenPermissions', 'onOpenAssistants'):
            body = source.split(entry + ' = {', 1)[1].split('}', 1)[0]
            self.assertIn('dismissSidebarState()', body)
            self.assertNotIn('dismissSidebar()', body)

    def test_avatars_and_terminal_annotations_are_prepared_on_workers(self):
        avatars = (MAIN / 'ui/screens/assistants/AssistantAvatarLoader.kt').read_text()
        self.assertIn('withContext(Dispatchers.IO) { assets.avatarBitmap(fileName) }', avatars)
        for name in ('AssistantEditScreen.kt', 'AssistantPickerDialogs.kt'):
            source = (MAIN / 'ui/screens/assistants' / name).read_text()
            self.assertIn('rememberAssistantAvatar(', source)
            self.assertNotIn('assets.avatarBitmap(', source)
        terminal = (MAIN / 'ui/screens/terminal/TerminalConsole.kt').read_text()
        self.assertIn('withContext(Dispatchers.Default) { prepareTerminalStyledOutput(text, color) }', terminal)

    def test_large_settings_lists_use_row_granularity_and_one_selection_index(self):
        skills = (MAIN / 'ui/screens/settings/SkillManagementScreen.kt').read_text()
        self.assertIn('itemsIndexed(entries', skills)
        self.assertNotIn('item(key = "skills-group:', skills)
        models = (MAIN / 'ui/screens/settings/LocalCatalogModelsScreen.kt').read_text()
        self.assertIn('remember(snapshot) { snapshot?.selectionIndex().orEmpty() }', models)
        self.assertIn('val ticket = selectionIndex[model.id]', models)
        self.assertNotIn('snapshot?.selectionFor(model.id)', models)
        usage = (MAIN / 'ui/screens/stats/UsageStatsScreen.kt').read_text()
        self.assertIn('itemsIndexed(provider.models', usage)
        self.assertIn('value = withContext(Dispatchers.Default)', usage)
        self.assertIn('val projection = key(projectionKey)', usage)
        self.assertNotIn('val projection = key(usage,', usage)

    def test_blocked_assistant_management_does_not_request_a_sheet_exit(self):
        picker = (MAIN / 'ui/screens/assistants/AssistantPickerDialogs.kt').read_text()
        self.assertIn('onLongClick = { if (canInteract()) finishSelection { if (canInteract()) actionProfileId = profile.id } }', picker)

    def test_cached_model_tickets_do_not_reuse_editor_or_confirmation_authority(self):
        models = (MAIN / 'ui/screens/settings/LocalCatalogModelsScreen.kt').read_text()
        self.assertIn('editorStale = false; editing = ticket.copy()', models)
        self.assertIn('confirmingDelete = deleting != null', models)
        self.assertIn('onDelete = { if (editing === selection && deleting == null && current() && currentEnabled && '
                      'request == null && matches(selection)) { deleting = selection.copy() } }', models)
        self.assertIn('if (editing === selection && deleting == null) saveForm(it, selection)', models)
        self.assertIn('if (request == null && deleting == null && editing === selection) editing = null', models)
        self.assertIn('if (deleting === selection) deleting = null', models)
        self.assertIn('if (deleting === selection && current() && matches(selection))', models)
        runtime = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/LocalCatalogModelsActivityTest.kt').read_text()
        self.assertIn('testCancelledEditorCallbacksCannotModifyOrDismissFreshEditor', runtime)
        editor = runtime.split('fun testCancelledEditorCallbacksCannotModifyOrDismissFreshEditor()', 1)[1].split('fun testOldConfirmationAfterPauseCannotModifyOrDismissFreshConfirmation()', 1)[0]
        self.assertIn('val oldSave = checkNotNull(node("dialog-confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action)', editor)
        self.assertIn('val oldCancel = checkNotNull(node("dialog-cancel").fetchSemanticsNode().config[SemanticsActions.OnClick].action)', editor)
        for callback in ('oldSave', 'oldCancel'):
            after = editor.split('mainThread { assertTrue(' + callback + '()) }', 1)[1]
            self.assertIn('node("catalog-model-editor").assertExists()', after)
            self.assertIn('node("dialog-confirm").assertIsEnabled()', after)
        self.assertIn('assertEquals(before, fixture.settings.localModelCatalogSnapshot())', editor)
        confirmation = runtime.split('fun testOldConfirmationAfterPauseCannotModifyOrDismissFreshConfirmation()', 1)[1].split('fun testUnsavedModelAddSurvivesRepeatedPauseWithoutWritingCatalog()', 1)[0]
        for fragment in ('realPauseResume(activity)', 'for (callback in listOf(stale, staleCancel))',
                         'mainThread { callback() }', 'node("delete-confirm-dialog").assertExists()',
                         'assertEquals(before, fixture.settings.localModelCatalogSnapshot())',
                         'awaitControl("fresh local delete completed")',
                         'assertEquals(before.models.filterNot { it.id == "extra-local" }'):
            self.assertIn(fragment, confirmation)
