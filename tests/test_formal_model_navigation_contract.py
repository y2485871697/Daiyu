"""Require real model-editor navigation without weakening selection or persistence checks."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'


class FormalModelNavigationContractTests(unittest.TestCase):
    def test_native_search_disclosure_is_clicked_before_locating_its_child_switch(self):
        source = (DEVICE / 'ResponsesSearchSettingsActivityTest.kt').read_text()
        body = source.split('private fun openCurrentModelSearchEditor(expandNative: Boolean = true)', 1)[1].split('private fun changeSearchDraft', 1)[0]
        order = ('awaitDialogEnter(node("catalog-model-editor"))',
                 'scrollToDescendant(hasTestTag("catalog-model-search-expand"))',
                 'node("catalog-model-search-expand").assertIsDisplayed().assertIsEnabled()',
                 '.performTouchInput { click(center) }', 'awaitUniqueTag("settings-switch:原生搜索")',
                 'scrollToDescendant(hasTestTag("settings-switch:原生搜索"))')
        cursor = 0
        for token in order:
            position = body.find(token, cursor)
            self.assertGreaterEqual(position, cursor, token)
            cursor = position + len(token)
        collapsed = body.split('if (!expandNative) {', 1)[1].split('}', 1)[0]
        self.assertIn('scrollToDescendant(hasTestTag("settings-switch:搜索工具"))', collapsed)
        self.assertIn('return id', collapsed)
        self.assertNotIn('catalog-model-search-expand', collapsed)
        self.assertNotIn('settings-switch:原生搜索', collapsed)
        self.assertLess(body.index('return id'), body.index('hasTestTag("catalog-model-search-expand")'))
        editor = source.split('private fun editCurrentModelSearch(enabled: Boolean, expandNative: Boolean = true)', 1)[1].split('fun testSearchIsModelScoped', 1)[0]
        self.assertIn('openCurrentModelSearchEditor(expandNative)', editor)
        self.assertIn('changeSearchDraft(enabled, nativeOptionExpected = expandNative)', editor)
        production = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/settings/CatalogModelEditorDialog.kt').read_text()
        self.assertIn('mutableStateOf(false)', production)
        self.assertIn('SettingsExpandableContent(showNativeSearch && searchExpanded)', production)
        for token in ('node("dialog-cancel").assertIsDisplayed().assertIsEnabled().performTouchInput { click(center) }',
                      'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, source)

    def test_search_toggle_follows_current_row_shape_after_unsupported_protocol_changes(self):
        source = (DEVICE / 'ResponsesSearchSettingsActivityTest.kt').read_text()
        body = source.split('private fun changeSearchDraft(', 1)[1].split('private fun awaitModelSearchEditorClosed', 1)[0]
        for token in ('hasTestTag("settings-switch:搜索工具")',
                      'hasTestTag("settings-switch:搜索工具:toggle")',
                      'val switch = if (ui.onAllNodes(independent)', 'independent else row',
                      'scrollToDescendant(switch)', 'val expected = (independent or row)',
                      'SemanticsProperties.ToggleableState, before',
                      'SemanticsProperties.ToggleableState, after',
                      'ui.onNode(expected).assertIsDisplayed().assertIsEnabled()'):
            self.assertIn(token, body)
        self.assertEqual(1, body.count('performTouchInput { click(center) }'))
        self.assertLess(body.index('scrollToDescendant(switch)'), body.index('performTouchInput'))
        self.assertLess(body.index('performTouchInput'), body.index('val expected ='))

    def test_badges_distinguish_saved_native_preference_from_tool_search_and_reopen(self):
        source = (DEVICE / 'LocalCatalogModelsActivityTest.kt').read_text()
        body = source.split('fun testModelBadgesUseExplicitNamesAndKeepOnlyTheCurrentModelCheck()', 1)[1].split('fun testContextUnits', 1)[0]
        order = ('"badge configuration saved"', 'ui.onNodeWithText("原生搜索").assertExists()',
                 'node("settings-switch:原生搜索").assertIsOn().performClick().assertIsOff()',
                 'it.openAiWebSearchEnabled && !it.preferNativeSearch',
                 'ui.onNodeWithText("搜索工具").assertExists()',
                 'node("settings-switch:原生搜索").assertIsOff()',
                 'node("dialog-cancel").performClick()', 'assertEquals(current, fixture.settings.load().model)',
                 'assertEquals(0, fixture.opens.get())')
        cursor = 0
        for token in order:
            cursor = body.index(token, cursor) + len(token)
        self.assertIn('ui.onNodeWithContentDescription("当前模型").assertExists()', body)

    def test_empty_catalog_and_no_matches_assert_exact_text_on_the_unique_child(self):
        source = (DEVICE / 'ui/screens/settings/ProviderModelSelectionDialogTest.kt').read_text()
        for text in ('没有匹配的模型', '远端模型目录为空'):
            self.assertIn('node("provider-model-empty").onChild().assertIsDisplayed().assertTextEquals("' + text + '")', source)
        body = source.split('fun testEmptyCatalogCannotConfirm()', 1)[1].split('\n    fun ', 1)[0]
        for tag in ('dialog-confirm', 'provider-model-select-all', 'provider-model-invert'):
            self.assertIn('node("' + tag + '").assertIsNotEnabled()', body)
        body = source.split('fun testNoMatchesKeepsCountAndDisablesOnlyVisibleBulkActions()', 1)[1].split('\n    fun ', 1)[0]
        for token in ('node("provider-model-count").assertTextEquals("1/3")',
                      'node("dialog-confirm").assertIsEnabled()',
                      'assertTrue(confirmations.isEmpty())', 'assertEquals(1, dismissals)'):
            self.assertIn(token, body)
