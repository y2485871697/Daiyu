"""Keep live Markdown's offscreen layout and terminal SQLite cleanup off the UI hot path."""
from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'
CHAT = APP / 'ui/screens/chat/conversation'


class ChatLivePrefetchContract(unittest.TestCase):
    def test_same_lazy_state_suppresses_pending_prefetch_through_live_playback(self):
        chat = (CHAT / 'ChatMessageList.kt').read_text()
        self.assertIn('tail.status == RunStatus.RUNNING || replyPlayback?.control?.pending(tail) == true', chat)
        self.assertIn('val rowPrefetch = remember { ChatRowPrefetchStrategy() }', chat)
        self.assertIn('SideEffect { rowPrefetch.setLiveReply(liveReply) }', chat)
        self.assertIn('rememberLazyListState(initialFirstVisibleItemIndex = initialIndex, '
                      'initialFirstVisibleItemScrollOffset = restoreOffset, prefetchStrategy = rowPrefetch)',
                      ' '.join(chat.split()))
        strategy = (CHAT / 'ChatRowPrefetchStrategy.kt').read_text()
        self.assertIn('if (value) cancel()', strategy)
        self.assertIn('request?.cancel()', strategy)
        self.assertLess(strategy.index('if (liveReply || delta == 0f) return'), strategy.index('request = schedulePrefetch(next)'))
        self.assertIn('if (next != index || nextForward != forward)', strategy)
        self.assertIn('index != adjacent(layoutInfo, forward)) cancel()', strategy)

    def test_terminal_summary_close_does_not_block_handler_or_release_store_early(self):
        ctl = (APP / 'ChatController.kt').read_text()
        cleanup = ctl.split('private fun cleanupRun(', 1)[1].split('internal fun canRetryQuestionCleanup(', 1)[0]
        self.assertIn('''if (summary == null) closeDevices.run()
                else lifetime.writer.execute {''', cleanup)
        self.assertLess(cleanup.index('if(lifetime.result==null) return'), cleanup.index('else lifetime.writer.execute {'))
        writer = cleanup.split('else lifetime.writer.execute {', 1)[1]
        self.assertLess(writer.index('closeSummaryPreparationSafely(summary)'), writer.index('handler.post(closeDevices)'))
        self.assertLess(writer.index('if(!lifetime.deviceCleanup.drained) return'), writer.index('lifetime.writer.shutdown()'))
        self.assertLess(writer.index('lifetime.writer.shutdown()'), writer.index('mainRuns.remove('))
