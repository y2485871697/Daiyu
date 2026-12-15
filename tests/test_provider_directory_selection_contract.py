"""Source wiring guards; JVM deletion and Android interaction tests cover behavior."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "app/src/main/kotlin/app/daiyu/android"
UI = MAIN / "ui/screens/settings"


class ProviderDirectorySelectionContractTest(unittest.TestCase):
    def test_catalog_revision_change_reuses_presentation_without_relaxing_draft_restore(self):
        route = (UI / "ProviderManagementRoute.kt").read_text()
        opening = route.split("fun open(", 1)[1].split("fun mutate(", 1)[0]
        compact = lambda text: " ".join(text.split())
        guard = opening.split("val sameSavedProvider =", 1)[1].split("val clearedDeletedModel =", 1)[0]
        self.assertEqual(
            "restore != null && restore.editor == editor && restore.editing == editing && "
            "restore.balanceConfiguration == balance && retained?.catalogIdentity == identity && catalog != null",
            compact(guard),
        )
        self.assertIn("if (clearedDeletedModel || sameSavedProvider) loaded.pageUi = checkNotNull(restore).pageUi", compact(opening))
        configuration = opening.split("val sameConfiguration =", 1)[1].split("if (newProtocol != null)", 1)[0]
        self.assertIn("restore.configurationRevision == loaded.configurationRevision", configuration)
        self.assertNotIn("sameSavedProvider", configuration)
        self.assertIn("val ready = if (sameConfiguration && retained != null) retained.also { it.resume() } else loaded", compact(configuration))
        self.assertIn("if (sameConfiguration) { ready.draft = checkNotNull(restore).draft.copy(", compact(configuration))

    def test_long_press_enters_selection_without_an_action_sheet(self):
        route = (UI / "ProviderManagementRoute.kt").read_text()
        page = (UI / "ProviderDirectoryPage.kt").read_text()
        self.assertNotIn("DaiyuChoiceSheet", route)
        self.assertNotIn("managing", route)
        self.assertIn("selectedSlots = setOf(it.slotId)", route)
        self.assertIn('onLongClickLabel = "选择提供商"', page)
        self.assertIn("if (selectedSlots == null) onOpen(registration)", page)
        self.assertIn("else onSelectionChange(", page)
        for fragment in ("clip(CircleShape)", "role = Role.Checkbox", "ToggleableState.On", "ToggleableState.Off"):
            self.assertIn(fragment, page)

    def test_selection_keeps_search_and_filters_and_empty_state_uses_the_remaining_space(self):
        page = (UI / "ProviderDirectoryPage.kt").read_text()
        for key in ("provider-hero", "provider-search", "provider-filter"):
            self.assertIn(f'\n            item("{key}") {{', page)
        for removed in ('item("provider-count")', 'provider-running', '主任务下次发送时使用新配置', '查看全部'):
            self.assertNotIn(removed, page)
        self.assertIn('onClick = onManage', page)
        self.assertIn('val empty = registry != null && rows.isEmpty()', page)
        self.assertIn('centerLastContentItem = empty', page)
        self.assertIn('testTag("provider-empty-message"), textAlign = TextAlign.Center', page)
        self.assertIn('notice?.let { item("provider-notice")', page)
        self.assertIn('centerLastContentItem = centerLastContentItem', (UI / 'SettingsScaffold.kt').read_text())
        scaffold = (MAIN / 'ui/components/MiuixScaffoldPage.kt').read_text()
        self.assertIn('centerLastContentItem: Boolean = false', scaffold)
        self.assertIn('if (centerLastContentItem) CenterLastContentItem else Arrangement.Top', scaffold)

    def test_selection_reserves_a_separate_toolbar_and_only_one_cancel(self):
        page = (UI / "ProviderDirectoryPage.kt").read_text()
        header, footer = page.split('if (selectedSlots != null) WidePageContent(fillHeight = false)', 1)
        self.assertIn('Modifier.weight(1f).fillMaxWidth(), listState = listState', header)
        self.assertIn('alternateTopBar = selectionBar', header)
        self.assertIn('AnimatedVisibility(visible = selectedSlots == null', header)
        self.assertIn('selectedSlots - visibleIds else selectedSlots + visibleIds', header)
        self.assertIn('val visibleIds = remember(rows) { rows.map { it.slotId }.toSet() }', header)
        for tag in ('provider-count-title', 'provider-select-all', 'provider-cancel-selection'):
            self.assertIn(f'testTag("{tag}")', header)
        self.assertNotIn('"完成"', page)
        self.assertNotIn('"取消"', footer)
        self.assertIn('border(1.8.dp, if (checked) fill else ring, CircleShape)', page)
        for fragment in ('testTag("provider-selection-actions")', 'navigationBarsPadding()',
                         'DirectoryAction("删除"', 'DirectoryAction("启用"', 'DirectoryAction("停用"',
                         'destructiveColors().container', 'enabled && selectedSlots.isNotEmpty()',
                         'selectedProviders.any { !it.enabled }', 'selectedProviders.any { it.enabled }'):
            self.assertIn(fragment, footer)
        self.assertNotIn('FloatingPageActionsLayout', page)

    def test_batch_toggle_uses_one_registry_change_and_checks_all_ids(self):
        route = (UI / 'ProviderManagementRoute.kt').read_text()
        self.assertIn('if (selection != null) setDirectoryEnabled(selection, targetEnabled)', route)
        self.assertIn('if (!targetEnabled && currentProvider != null)', route)
        self.assertIn('repo.setSelectedEnabled(revision, slots, targetEnabled, admit)', route)
        repo = (MAIN / 'storage/ProviderRepository.kt').read_text()
        change = repo.split('fun setSelectedEnabled(', 1)[1].split('fun delete(', 1)[0]
        self.assertEqual(1, change.count('registry.change(expectedRevision)'))
        self.assertIn('admit(); selected.forEach { requireProvider(old, it) }', change)
        self.assertIn('activeSlotId = old.activeSlotId.takeUnless { !enabled && it in selected }', change)

    def test_selection_cancel_pause_and_back_keep_the_directory(self):
        route = (UI / "ProviderManagementRoute.kt").read_text()
        self.assertIn("if (selectedSlots != null) { clearTransientPrompts(); return }", route)
        self.assertIn("fun clearTransientPrompts() { confirmation = null; selectedSlots = null }", route)
        self.assertIn("BackHandler(previewEnabled = selectedSlots == null", route)
        pause = route.split('if (event == Lifecycle.Event.ON_PAUSE)', 1)[1].split('} else if (event == Lifecycle.Event.ON_RESUME)', 1)[0]
        self.assertNotIn("clearTransientPrompts()", pause)
        self.assertIn("confirmation = null", pause)
        self.assertIn("permit.revoke()", pause)
        self.assertIn("selectedSlots = selectedSlots?.intersect(value.providers.map { it.slotId }.toSet())", route)
        self.assertIn("selectedSlots === selection", route)
        self.assertIn("if (selectedSlots === selected) mutate(expected, p, completed", route)

    def test_selection_resume_prunes_full_snapshot_and_has_real_home_regression(self):
        route = (UI / "ProviderManagementRoute.kt").read_text()
        self.assertIn("current(p) && enabled && registry === displayedRegistry && selection != null", route)
        self.assertIn("checkingRegistry = true; pendingOpen = true", route)
        runtime = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/SelectionPresentationLifecycleActivityTest.kt").read_text()
        for entry in ("testProviderHiddenSelectionSurvivesRepeatedPauseAndHomeWithOldButtonsRevoked",
                      "testProviderRevisionChangePrunesOnlyRemovedIdsWithoutSelectingNewRows",
                      "GLOBAL_ACTION_HOME", "Lifecycle.Event.ON_STOP", "RetainedListSelectionAction"):
            self.assertIn(entry, runtime)

    def test_deleted_current_model_reuses_only_presentation_not_old_config_or_grants(self):
        route = (UI / "ProviderManagementRoute.kt").read_text()
        for guard in ('restore.editing.copy(settings = restore.editing.settings.copy(model = "")) == editing',
                      'retained?.catalogIdentity == identity',
                      'catalog.models.none { it.id == restore.editing.settings.model }',
                      'if (clearedDeletedModel || sameSavedProvider) loaded.pageUi = checkNotNull(restore).pageUi'):
            self.assertIn(guard, route)
        page = (UI / "ProviderPageUiState.kt").read_text()
        self.assertIn('selectedModelIds = mutableStateOf<Set<String>?>(null)', page)
        self.assertNotIn('DialogActionLease', page)
        runtime = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/SelectionPresentationLifecycleActivityTest.kt").read_text()
        self.assertIn('testDeletingCurrentModelRetainsModelTabAndSurvivingSelection', runtime)

    def test_oauth_restoration_releases_the_registry_check_after_same_revision(self):
        route = (UI / "ProviderManagementRoute.kt").read_text()
        oauth = route.split("target.attachOAuth(auth)", 1)[1].split("} else discardOAuth(auth)", 1)[0]
        self.assertIn("checkingRegistry = false", oauth)
        self.assertIn("pendingOpen = false", oauth)
        self.assertIn("sameRegistry && current(permit)", route)

    def test_batch_delete_uses_the_existing_guarded_controller_and_one_cas(self):
        route = (UI / "ProviderManagementRoute.kt").read_text()
        self.assertIn("controller.mutateProviders(expected.revision, p.save, action)", route)
        self.assertIn("repo.deleteSelected(revision, selected, admit)", route)
        repo = (MAIN / "storage/ProviderRepository.kt").read_text()
        batch = repo.split("fun deleteSelected(", 1)[1].split("fun activate(", 1)[0]
        self.assertEqual(1, batch.count("registry.change(expectedRevision)"))
        for fragment in ("val selected = slotIds.toSet()", "require(selected.isNotEmpty())",
                         "selected.forEach { requireProvider(old, it) }", "it.slotId in selected", "it in selected"):
            self.assertIn(fragment, batch)
        self.assertNotIn("resolveStore", batch)

    def test_runtime_regressions_cover_selection_and_atomic_deletion(self):
        android = (ROOT / "app/src/androidTest/kotlin/app/daiyu/android/ProviderDirectorySelectionActivityTest.kt").read_text()
        for fragment in ("testLongPressSelectsInlineAndCancelBackAndPauseNeverWrite", "realPauseResume(activity)",
                         "testFilteredSelectAllAndEmptySelectionDoNotSelectHiddenProviders", "assertIsNotEnabled()",
                         "testConfirmedBatchDeletionUsesOneRevisionAndDoesNotSwitchCurrentProvider",
                         "assertEquals(before.revision + 1, after.revision)", "assertNull(after.activeSlotId)"):
            self.assertIn(fragment, android)


if __name__ == "__main__":
    unittest.main()
