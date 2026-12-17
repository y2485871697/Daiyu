"""Cross-page folding checks; preserve lazy catalog and side-effect boundaries."""
from pathlib import Path
import unittest

UI = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/ui'
CHAT = UI / 'screens/chat/conversation'


class DisclosureConsistencyContractTest(unittest.TestCase):
    def test_question_details_keep_their_session_but_use_shared_motion(self):
        source = (CHAT / 'QuestionCard.kt').read_text()
        self.assertIn('WorkflowExpandableContent(visibility, disclosure) {', source)
        self.assertIn('settingsDisclosureRotation(expanded, expandedDegrees = 180f)', source)
        self.assertIn('val session = remember(owner, binding)', source)
        self.assertIn('session.bind(record, value, canAnswer, submit)', source)
        self.assertNotIn('if (expanded) {', source)

    def test_readonly_child_details_remain_inside_shared_disclosure(self):
        source = (CHAT / 'ChildTaskToolContent.kt').read_text()
        child = source.split('internal fun ChildTaskDisclosure(', 1)[1]
        child_contract = child.split('\n}', 1)[0]
        self.assertNotIn('controls:', child_contract)
        self.assertNotIn('controls()', source)
        self.assertIn('WorkflowExpandableContent(visibility, disclosure, leadingSpace = 5.dp) {\n            details()\n        }', source)
        self.assertIn('settingsDisclosureRotation(expanded, expandedDegrees = 180f)', source)
        self.assertIn('var expanded by rememberSaveable(row.owner)', source)
        self.assertNotIn('if (expanded) details()', source)

    def test_tool_groups_and_both_work_headers_rotate_without_swapping_icons(self):
        source = (CHAT / 'ToolCategoryContent.kt').read_text()
        self.assertIn('WorkflowExpandableContent(visibility, disclosure, leadingSpace = 5.dp) { body() }', source)
        self.assertIn('settingsDisclosureRotation(expanded)', source)
        self.assertNotIn('Icon(if (expanded)', source)
        work = (CHAT / 'WorkProcessCard.kt').read_text()
        self.assertEqual(2, work.count('settingsDisclosureRotation(expanded)'))
        self.assertNotIn('Icon(if (expanded)', work)
        step = work.split('internal fun WorkStepRow(', 1)[1].split('private fun ToolDetailSection(', 1)[0]
        self.assertIn('WorkflowAnimatedDetail(visibility, disclosure, springMotion = true)', step)

    def test_usage_keeps_existing_content_motion_and_animates_both_arrows(self):
        source = (UI / 'screens/stats/UsageStatsScreen.kt').read_text()
        self.assertEqual(2, source.count('settingsDisclosureRotation(expanded)'))
        self.assertGreaterEqual(source.count('AnimatedVisibility(visible = expanded)'), 2)
        self.assertNotIn('imageVector = if (expanded)', source)

    def test_model_catalog_animates_lazy_items_without_composing_closed_catalogs(self):
        source = (CHAT / 'ChatModelPicker.kt').read_text()
        self.assertIn('settingsDisclosureRotation(open)', source)
        self.assertIn('val showRows = open || motion != null', source)
        self.assertIn('motion == null -> provider.models', source)
        self.assertIn('motion.fromEnd -> provider.models.takeLast(10)', source)
        self.assertIn('else -> provider.models.take(10)', source)
        self.assertIn('if (showRows) itemsIndexed(rows, key = { _, model -> "model:${provider.id}:${model.id}" })', source)
        self.assertNotIn('.animateItem(', source)
        self.assertIn('.pickerRowExtent(motion)', source)
        self.assertIn('layout(row.width, height)', source)
        self.assertIn('val canSelectRow = canSelect && open && !excluded', source)
        self.assertIn('Modifier.selectable(selected = selected, enabled = canSelectRow', source)
        self.assertIn('Modifier.toggleable(value = selected, enabled = canSelectRow', source)
        self.assertIn('if (open) Modifier else Modifier.clearAndSetSemantics {}', source)
        self.assertNotIn('SettingsExpandableContent(', source)
        self.assertIn('searchCollapsed = if (open)', source)
        self.assertIn('onSelectOtherProvider(provider.id, model.id)', source)


if __name__ == '__main__':
    unittest.main()
