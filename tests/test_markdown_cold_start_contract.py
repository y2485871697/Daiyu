"""检查冷启动时 Markdown 准备流程的源码连接。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation'


class MarkdownColdStartContract(unittest.TestCase):
    def test_pending_body_has_no_loading_status_or_raw_fallback(self):
        source = (BASE / 'MessageMarkdown.kt').read_text()
        pending = source.split('internal fun ProjectedMessageMarkdown(', 1)[1].split('internal fun ParsedMessageMarkdown(', 1)[0]
        self.assertIn('private class MarkdownBodyGeometry { var heightPx = 0 }', source)
        self.assertIn('remember(MarkdownParserIdentity(LocalMarkdownParser.current)) { MarkdownBodyGeometry() }', pending)
        self.assertIn('if (body == null) Box(Modifier.height(with(LocalDensity.current) { geometry.heightPx.toDp() }).then(modifier))', pending)
        self.assertIn('else Box(Modifier.onSizeChanged { geometry.heightPx = it.height }, propagateMinConstraints = true)', pending)
        ready = pending.split('else Box(', 1)[1].split('internal fun rememberMarkdownBodySnapshot', 1)[0]
        self.assertNotIn('heightPx.toDp()', ready)
        self.assertIn('ParsedMessageMarkdown(body.text, body.blocks, modifier,', ready)
        self.assertNotIn('MarkdownBodyLoading', source)
        self.assertNotIn('markdown-pending', source)
        self.assertNotIn('正在加载消息', source)
        self.assertNotIn('heightIn(min = 52.dp)', pending)
        self.assertNotIn('BasicText(text', pending)
        self.assertNotIn('MarkdownParser.parse', pending)
        self.assertNotIn('runBlocking', pending)

    def test_first_pending_completed_turn_has_no_premature_actions(self):
        source = (BASE / 'ChatMessageList.kt').read_text().split('internal fun AssistantTurn(', 1)[1]
        self.assertIn('val contentReady = hasNoBodyText || (projection?.sources == sources', source)
        self.assertIn('val generationComplete = (turn.status != RunStatus.RUNNING || requestComplete) && ordered.pending.isEmpty() && contentReady', source)
        self.assertIn('else -> actionResponseVisible && generationComplete && revealSettled', source)
        self.assertIn('SideEffect { onContentReady(contentReady) }', source)
        self.assertIn('else reveal.settled &&', source)
        self.assertIn('val revealSettled = textSettled && reasoningReady', source)
        self.assertIn('if (stoppedAtVisible) generationComplete && reveal.settledAtVisibleFrontier()', source)
        self.assertIn('SideEffect { onRevealSettled(revealSettled) }', source)
        self.assertIn(') = key(replies.section.listKey)', (BASE / 'ChatMessageList.kt').read_text())

    def test_android_regressions_cover_cold_final_mixed_and_append_paths(self):
        source = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ui/screens/chat/conversation/MessageMarkdownTest.kt').read_text()
        for name in ['testColdCompletedTurnsHideLoadingStatusAndPrematureActions',
                     'testColdMixedBodyHidesLoadingWithoutPublishingReadOrRawMarkdown',
                     'testColdPendingTurnReplacementCannotBorrowAnotherAnswersBodyOrActions',
                     'testEmptyProjectionDoesNotCountAsPreviouslyDisplayedBody']:
            self.assertIn(name, source)
        self.assertIn('onAllNodesWithText("正在加载消息…", useUnmergedTree = true).assertCountEquals(0)', source)
        self.assertNotIn('assertHeightIsAtLeast(52.dp)', source)
        self.assertIn('testAppendedBodyKeepsMarkdownGeometryThroughPendingParseAndCompletion', source)
        self.assertIn('testCachedChatReturnIsFormattedAndReadReadyWithoutWaitingForAnotherParse', source)


if __name__ == '__main__':
    unittest.main()
