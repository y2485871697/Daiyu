"""Rendering-only cloud inventory and tool-receipt routing."""
import json
from pathlib import Path
import tempfile
import unittest
from test_record_tool_tests_scope import recorder
from test_speech_platform_discovery import SpeechPlatformDiscoveryTest

CLASSES = (
    'app.daiyu.android.ui.screens.chat.conversation.ReasoningWorkflowTest',
    'app.daiyu.android.ui.screens.chat.conversation.ReconnectBoundaryPlacementTest',
)

class WorkflowBodySmokeScopeTests(unittest.TestCase):
    def test_leading_body_is_rendered_before_the_workflow_and_reconnect_preserves_its_role(self):
        chat_dir = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
        content = (chat_dir / 'AssistantWorkflowContent.kt').read_text()
        self.assertIn('index < firstStep -> AssistantContentRole.LEADING', content)
        self.assertIn('AssistantContentRole.WORKFLOW -> {', content)
        self.assertIn('ordered.copy(work = work, steps = steps, plainNarration = narration)', content)
        renderer = (chat_dir / 'ChatMessageList.kt').read_text().split('private fun AssistantTextContent(', 1)[1]
        self.assertLess(renderer.index('MessageContent(ordered.leading,'), renderer.index('AssistantWorkflow(it, ordered.steps,'))
        self.assertIn('remember(ordered.leading, ordered.body) { ordered.bodyTypingSources() }', (chat_dir / 'ChatMessageList.kt').read_text())
        collector = (chat_dir / 'ArchiveRenderPages.kt').read_text().split('fun AssistantWorkflowContent.bodyTypingSources()', 1)[1].split('\n}', 1)[0]
        self.assertLess(collector.index('for (item in leading)'), collector.index('for (item in body)'))
        self.assertEqual(2, collector.count('if (item is MessageContentUi.Text)'))
        reconnect = (chat_dir / 'ReconnectParts.kt').read_text()
        self.assertIn('source.content.assistantContentRoles(running)', reconnect)
        self.assertIn('ReconnectContent(windowed, roles[index])', reconnect)
        self.assertIn('orderedWorkflowContent(items, displayed.map { it.role }', reconnect)

    def test_later_workflow_waits_for_the_earlier_body_and_gets_its_own_key(self):
        chat_dir = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
        chat = (chat_dir / 'ChatMessageList.kt').read_text()
        background = (chat_dir / 'BackgroundReplyBody.kt').read_text()
        self.assertIn('sectionComplete = !last', chat)
        self.assertIn('if (it && !last && index > passedThrough) passedThrough = index', chat)
        self.assertIn('if (historicalSections || index < reopenedSections || index < backgroundSections || index <= passedThrough + 1) key(sectionKey)', chat)
        self.assertIn('var passedThrough by rememberSaveable(turn.listKey, revealResetEpoch)', chat)
        self.assertIn('workflowSectionKey(turn.listKey, index)', chat)
        self.assertIn('workflowSectionKey(rowKey, index)', background)
        self.assertIn('val first = prefix.resume(rowKey, sections)', background)
        self.assertIn('for (index in first..sections.lastIndex) { if (!advanceSection(index, sections[index])) break',
                      ' '.join(background.split()))
        self.assertIn('scope?.backgroundSectionCount(turn.listKey, sections)', chat)
        self.assertIn('backgroundBodyComplete = index + 1 < backgroundSections', chat)
        self.assertIn('if (released && content.pending.isEmpty()) { if (index < sections.lastIndex) { '
                      'visualScope.finishBackgroundSection(displayKey, section) '
                      'prefix.complete(index, section, bodyLane, sources.mapIndexedNotNull { i, item -> '
                      'if (item.kind == DetachedLane.BODY) item.source to display[i].length else null '
                      '}) } return true', ' '.join(background.split()))
        self.assertIn('showActions = showActions && last,', chat)
        self.assertIn('AssistantTurnSection(SectionReplies(sectionTurn, actionTurn), actions,', chat)
        self.assertIn('val actionTurn = replies.owner', chat)

    def test_each_assistant_row_can_render_its_own_actions(self):
        chat_dir = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'
        chat = (chat_dir / 'ChatMessageList.kt').read_text()
        self.assertIn('ReconnectedAssistantTurn(turn, reconnectPartsByKey[turn.listKey]', chat)
        reconnected = (chat_dir / 'ReconnectedAssistantTurn.kt').read_text()
        ordinary_row = reconnected.split('if (current.parts.isEmpty()) {', 1)[1].split('return', 1)[0]
        self.assertIn('AssistantTurn(turn, bindings, speaking', ordinary_row)
        self.assertIn('showActions = true, actionTurn = turn', ordinary_row)
        self.assertIn('actionSlotOwner = true', ordinary_row)
        self.assertIn('actionSlotOwner = index == parts.parts.lastIndex', reconnected)
        self.assertIn('showActions = index == parts.parts.lastIndex && actionsReady', reconnected)

    def test_recorder_requires_exact_scope_and_accepts_reverse_order(self):
        self.assertEqual(CLASSES, recorder.WORKFLOW_BODY_PLATFORM_CLASSES)
        for names in (CLASSES, tuple(reversed(CLASSES))):
            cmd, scope = recorder.command_for('python3', dict(SMOKE_MODE='smoke', SMOKE_TEST_CLASSES=','.join(names)))
            self.assertEqual('workflow-body-targeted', scope)
            self.assertNotIn('discover', cmd)
        for names in (CLASSES[:-1], CLASSES + CLASSES[:1], CLASSES + ('unknown.Test',)):
            self.assertEqual('full', recorder.command_for('python3', dict(SMOKE_MODE='smoke', SMOKE_TEST_CLASSES=','.join(names)))[1])

    def test_inventory_reads_only_the_exact_workflow_body_sources(self):
        helper = SpeechPlatformDiscoveryTest()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            helper.fixture(root)
            for name in CLASSES:
                path = root / 'app/src/androidTest/kotlin' / (name.replace('.', '/') + '.kt')
                path.parent.mkdir(parents=True, exist_ok=True)
                package, _, short = name.rpartition('.')
                path.write_text(f'package {package}\nclass {short} : TestCase() {{\n fun testOne() {{}}\n}}\n')
            chosen = []
            for shard in range(4):
                result = helper.select(root, shard, classes=','.join(reversed(CLASSES)))
                self.assertEqual(0, result.returncode, result.stderr)
                inventory = json.loads((root / 'smoke/instrumentation-shards.json').read_text())
                selection = json.loads((root / 'smoke/selection.json').read_text())
                self.assertEqual('targeted', inventory['discovery_scope'])
                self.assertEqual(set(CLASSES), set(inventory['all_classes']))
                chosen.extend(selection['selected_classes'])
            self.assertCountEqual(CLASSES, chosen)
            path.unlink()
            result = helper.select(root, classes=','.join(CLASSES))
            self.assertNotEqual(0, result.returncode)
            self.assertIn('Unknown instrumentation test class', result.stderr)
