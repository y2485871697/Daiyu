"""Protect exact presentation and identity oracles while refreshing old fixture selectors."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
TESTS = ROOT / 'app/src/androidTest/kotlin/app/daiyu/android'


class FormalEntryFixtureContractTests(unittest.TestCase):
    def test_directory_geometry_measures_actual_label_without_changing_tolerances(self):
        source = (TESTS / 'ProviderDirectoryResumeGeometryActivityTest.kt').read_text()
        self.assertIn('private val summary = "新增 OpenAi"', source)
        for token in ('assertEquals("$label left", expected.left, actual.left, 1f)',
                      'assertEquals("$label bottom", expected.bottom, actual.bottom, 1f)',
                      'assertEquals(expected.size, actual.size)', 'assertEquals(expected.lineEnds, actual.lineEnds)',
                      'val textBefore = textGeometry("provider-add", summary)',
                      'assertTextGeometry(textBefore, textGeometry("provider-add", summary))'):
            self.assertIn(token, source)

    def test_title_selection_assertion_uses_same_provider_identity_as_click(self):
        source = (TESTS / 'TitleModelSettingsActivityTest.kt').read_text()
        target = 'ui.onNode(hasTestTag("chat-model-option:$id") or hasTestTag("chat-model-option:$provider:$id"))'
        self.assertIn(target + '.performClick()', source)
        self.assertIn(target + '.assertIsSelected()', source)
        for token in ('source.key("title") == choice.key && stored?.model == choice.selection.record.id',
                      'assertSame(sheet, node("chat-selection-sheet").fetchSemanticsNode().root)',
                      'assertEquals(0, fixture.opens.get())'):
            self.assertIn(token, source)

    def test_workspace_reveal_reacquires_tag_and_keeps_single_real_open(self):
        source = (TESTS / 'OtherPagePositionActivityTest.kt').read_text()
        method = source.split('fun testSharedDirectoryRestoresOnlyAfterFreshGrantAndDirectoryReadAndDropsRevokedTree()', 1)[1]
        order = ('reveal("workspace-browse:0", "工作区")', 'awaitUniqueTag("workspace-browse:0")',
                 'node("workspace-browse:0").performClick()', 'queries.get() == 1')
        positions = [method.index(token) for token in order]
        self.assertEqual(sorted(positions), positions)
        self.assertEqual(1, method.count('node("workspace-browse:0").performClick()'))
        self.assertNotIn('Thread.sleep', method)

    def test_partial_reasoning_keeps_exact_reasoning_only_workflow_and_no_replay(self):
        source = (TESTS / 'ReasoningClosureTest.kt').read_text()
        method = source.split('fun testTruncatedAndCancelledStreamsPersistOnlyReportedPartialTextAndNeverReplay()', 1)[1].split('fun testReasoningFreeze', 1)[0]
        for token in ('assertTrue(result.status != RunStatus.COMPLETED)', 'assertEquals(0, toolCalls)',
                      'assertTrue(result.protocolItems.isEmpty())', 'assertEquals(result, restored)',
                      'assertTrue(turns.all { it.finalText.isEmpty() })',
                      'val work = checkNotNull(turn.workProcess)',
                      'assertEquals(turn.reportedReasoning, work.segments.mapNotNull { it.reasoning })',
                      'assertEquals(turn.reportedReasoning.size, work.segments.size)',
                      'assertTrue(work.segments.all { it.steps.isEmpty() })',
                      'fail("failed/cancelled session reposted")', 'assertEquals(1, opened)'):
            self.assertIn(token, method)
