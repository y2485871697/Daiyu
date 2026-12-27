"""检查助手选择点击及完成回调的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/AssistantPickerVisualTest.kt'


class AssistantPickerClickCompletionContractTest(unittest.TestCase):
    def body(self):
        text = SOURCE.read_text(encoding='utf-8')
        return text.split('fun testActionsKeepPreviewGeometryAndEditUsesOriginalId()', 1)[1].split('\n    fun ', 1)[0]

    def test_real_single_edit_click_completes_before_original_id_assertion(self):
        body = self.body()
        click = 'ui.onNodeWithTag("assistant-action-edit").performClick()'
        self.assertEqual(1, body.count(click))
        self.assertEqual(1, body.count('awaitVisualIdle()'))
        completion = 'ui.waitUntil(5_000) { ui.runOnIdle { edited != null } }'
        self.assertEqual(1, body.count(completion))
        self.assertEqual(2, body.count('ui.waitUntil'))
        readiness = 'ui.waitUntil(5_000) { ui.onAllNodesWithContentDescription("返回").fetchSemanticsNodes().size == 1 }'
        self.assertIn(readiness, body)
        self.assertLess(body.index(readiness), body.index(click))
        self.assertIn(click + '\n            awaitVisualIdle()\n            ' + completion +
                      '\n            assertEquals("visual-a", edited)', body)
        self.assertIn('performTouchInput { longClick() }\n            awaitUniqueTag("assistant-action-edit")\n            actionGeometry()\n            ' + click, body)
        self.assertEqual(2, body.count('actionGeometry()'))
        self.assertEqual(3, body.count('performTouchInput { longClick() }'))
        back = 'instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)'
        self.assertEqual(1, body.count(back))
        between = body.split(back, 1)[1].split('returnedCard.performTouchInput', 1)[0]
        for oracle in ('awaitDialogEnter(returnedCard)', 'assertNull(selected)', 'assertNull(edited)',
                       'assertNull(deleted)', 'assertFalse(dismissed)', 'awaitDialogTouchReady(returnedCard)'):
            self.assertIn(oracle, between)
        for forbidden in ['Thread.sleep', 'SystemClock.sleep', 'performSemanticsAction', 'awaitNodeWindowFocus', 'mainThread {']:
            self.assertNotIn(forbidden, body)

    def test_missing_action_identity_records_bounded_evidence_without_retrying_or_hiding_failure(self):
        source = SOURCE.read_text(encoding='utf-8')
        lookup = source.split('private fun layout(text: String)', 1)[1].split('private fun recordLayoutFailure', 1)[0]
        self.assertEqual(1, lookup.count('ui.onNodeWithText(text, useUnmergedTree = true)'))
        self.assertIn('catch (failure: AssertionError)', lookup)
        self.assertIn('recordLayoutFailure(text, failure)\n            throw failure', lookup)
        evidence = source.split('private fun recordLayoutFailure', 1)[1].split('private fun assertType', 1)[0]
        for token in ('visual-diagnostics/assistant-actions', 'fixtureDescription', 'target=$text',
                      'density=${density.get()}', 'selected=$selected', 'edited=$edited',
                      'deleted=$deleted', 'dismissed=$dismissed', 'maxDepth = 24', 'tree.take(65_536)',
                      'instrumentation.uiAutomation.takeScreenshot()', 'screen.recycle()',
                      'exceptionOrNull()?.let(failure::addSuppressed)'):
            self.assertIn(token, evidence)
        for forbidden in ('Thread.sleep', 'SystemClock.sleep', 'repeat(', 'performClick', 'performTouchInput'):
            self.assertNotIn(forbidden, lookup + evidence)

    def test_real_single_selection_click_completes_before_original_oracles(self):
        body = SOURCE.read_text(encoding='utf-8').split(
            'fun testSearchStillFiltersRealProfilesAndSelectionUsesOriginalId()', 1)[1].split('\n    }', 1)[0]
        click = 'ui.onNodeWithTag("assistant-item-visual-b").performClick()'
        completion = 'ui.waitUntil(5_000) { ui.runOnIdle { selected != null } }'
        self.assertEqual(1, body.count(click))
        self.assertEqual(1, body.count(completion))
        self.assertEqual(3, body.count('ui.waitUntil'))
        self.assertIn(click + '\n        ' + completion +
                      '\n        assertEquals("visual-b", selected)\n        assertFalse(dismissed)', body)
        self.assertIn('hasTestTag("assistant-item-visual-b")', body)
        self.assertIn('hasTestTag("assistant-item-visual-a")', body)
        self.assertIn('ui.onNodeWithTag("assistant-done").performClick()', body)
        for forbidden in ['Thread.sleep', 'SystemClock.sleep']:
            self.assertNotIn(forbidden, body)

    def test_action_rows_are_sampled_in_one_stable_native_frame(self):
        source = SOURCE.read_text(encoding='utf-8')
        helper = source.split('private fun actionGeometry(): List<Rect>', 1)[1].split('private fun layout(', 1)[0]
        self.assertIn('awaitDialogEnter(ui.onNodeWithTag("assistant-action-edit", useUnmergedTree = true))', helper)
        self.assertLess(helper.index('awaitDialogEnter('), helper.index('fetchSemanticsNode()'))
        self.assertLess(helper.index('fetchSemanticsNode()'), helper.index('awaitStableWindowFrame(view)'))
        self.assertIn('rows.forEach { assertSame(root, it.root) }', helper)
        self.assertIn('rows.any { !it.layoutInfo.isPlaced || !it.layoutInfo.coordinates.isAttached }', helper)
        for token in ('ViewCompat.getRootWindowInsets(view)', 'WindowInsetsCompat.Type.ime()',
                      'insets == null || insets.isVisible(ime) || insets.getInsets(ime).bottom != 0',
                      'Rect(node.positionInRoot, Size(node.size.width.toFloat(), node.size.height.toFloat()))',
                      'rows.map { it.boundsInRoot }.takeIf { bounds ->',
                      'bounds.none { it.isEmpty } && bounds == unclipped'):
            self.assertIn(token, helper)
        self.assertLess(helper.index('insets.getInsets(ime).bottom != 0'), helper.index('val unclipped ='))
        self.assertNotIn('localBoundingBoxOf', helper)
        self.assertIn('lastGeometry = bounds to unclipped', helper)
        self.assertIn('Assistant action rectangles (clipped, unclipped)=$lastGeometry density=${density.get()}; $lastViewport', helper)
        self.assertIn('catch (failure: AssertionError)', helper)
        self.assertIn(', failure)', helper)
        self.assertIn('val (copy, edit, delete) = actionGeometry()', self.body())
        self.assertNotIn('bounds("assistant-action-', self.body())

    def test_geometry_wait_does_not_filter_on_the_expected_oracle(self):
        source = SOURCE.read_text(encoding='utf-8')
        helper = source.split('private fun actionGeometry(): List<Rect>', 1)[1].split('private fun layout(', 1)[0]
        for forbidden in ['48f', '6f', '.6f', 'return unclipped', 'Thread.sleep', 'SystemClock.sleep', 'performSemanticsAction', 'repeat(', 'ui.waitUntil']:
            self.assertNotIn(forbidden, helper)

    def test_theme_scale_geometry_and_original_selection_oracles_remain(self):
        body = self.body()
        for oracle in [
            'for (dark in listOf(false, true)) for (scale in listOf(1f, .8f))',
            'ui.onNodeWithContentDescription("关闭").assertDoesNotExist()',
            'ui.onNodeWithContentDescription("返回").assertHasClickAction()',
            'for (row in listOf(copy, edit, delete)) assertEquals(48f, dp(row.height), .6f)',
            'assertEquals(6f, dp(edit.top - copy.bottom), .6f)',
            'assertEquals(6f, dp(delete.top - edit.bottom), .6f)',
            'assertEquals(copy.left, edit.left, .6f)',
            'assertEquals(copy.right, delete.right, .6f)',
            'assertType(text(R.string.assistant_actions_title), 18.sp, 26.sp)',
            'assertType("Visual A", 15.sp, 22.sp)',
            'assertType("First description", 12.sp, 18.sp)',
            'assertType(text(R.string.ui_edit_assistant), 14.sp, 20.sp)',
            'assertEquals(if (dark) Color(0xFFDF9CA9) else Color(0xFFAE687A),',
            'ui.onNodeWithText(text(R.string.assistant_back_to_list)).performClick()',
            'val returnedCard = ui.onNodeWithTag("assistant-item-visual-a", useUnmergedTree = true)',
            'returnedCard.assertIsDisplayed()',
            'awaitDialogTouchReady(returnedCard)',
            'returnedCard.performTouchInput { longClick() }',
            'assertNull(selected)',
            'assertEquals("visual-a", edited)',
        ]:
            self.assertIn(oracle, body)


if __name__ == '__main__':
    unittest.main()
