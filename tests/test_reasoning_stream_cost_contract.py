"""Guard the production cost boundaries; not device frame measurements."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'


class ReasoningStreamCostContract(unittest.TestCase):
    def test_return_projection_keys_use_the_actual_published_list(self):
        chat = SRC / 'ui/screens/chat/conversation'
        main = (SRC / 'MainActivity.kt').read_text()
        screen = (chat / 'ChatScreen.kt').read_text()
        messages = (chat / 'ChatMessageList.kt').read_text()
        self.assertIn('remember(galleryKey, mediaLease, tailMedia, displayWindow, pageImageLoader', main)
        stream = (chat / 'StreamingTurns.kt').read_text()
        bridge = (SRC / 'ChatMediaPreviewBridge.kt').read_text()
        self.assertIn('val galleryKey = rememberGalleryCandidates(publishedTurns, galleryOpen)', main)
        self.assertIn('publishedTurns is StreamingTurns -> publishedTurns.galleryBasis', bridge)
        self.assertIn('else -> TurnSnapshotKey(publishedTurns)', bridge)
        self.assertIn('return remember(publication)', bridge)
        self.assertIn('if (galleryOpen) messageMediaSequence(publishedTurns) else emptyList()', bridge)
        self.assertIn('GalleryBasis(stamp, runMedia)', stream)
        self.assertIn('runMedia by lazy { mediaIn(tail) }', stream)
        self.assertIn('archive, prefix, galleryOpen, archivedMedia, bindings)', main)
        gallery = main.split('val mediaGallery = remember(', 1)[1].split('val pendingMediaGalleries', 1)[0]
        self.assertNotIn('chatState.', gallery)
        self.assertIn('val windowRows = remember(turnSnapshot, appliedRows) { ChatWindowRows(turns, appliedRows.basis) }', messages)
        self.assertIn('val boundaryRequests by remember(rowStructure)', messages)
        self.assertIn('remember(appliedRows, rowStructure, liveScope, tailOwner)', messages)
        self.assertIn('DisposableEffect(rowBasis, workflowAdmissions)', messages)
        self.assertIn('observed.publish(windowRows)', messages)
        self.assertIn('appliedRows.commit(rowBasis, rowViewports, workflowAdmissions)', messages)
        self.assertIn('val rowStructure = rowBasis.structure', messages)
        self.assertIn('remember(TurnSnapshotKey(state.turns), state.submissionPreview, state.acceptedMediaPreviews)', screen)
        self.assertIn('rememberUpdatedState(conversationKey to TurnSnapshotKey(displayedTurns))', screen)
        feed = (chat / 'ChatFeed.kt').read_text()
        self.assertIn('val turns = feed.turns', messages)
        self.assertIn('val turnSnapshot = feed.snapshot', messages)
        self.assertIn('val snapshot = TurnSnapshotKey(turns)', feed)
        self.assertIn('remember(TurnSnapshotKey(incomingTurns), TurnSnapshotKey(turns), joined)', feed)
        self.assertNotRegex(feed, r'remember(?:UpdatedState)?\(turns[,)]')
        self.assertNotRegex(messages, r'remember(?:UpdatedState)?\(turns[,)]')

    def test_completed_snapshot_not_streaming_text_drives_off_thread_receipt_read(self):
        main = (SRC / 'MainActivity.kt').read_text()
        source = (SRC / 'ui/screens/chat/conversation/CompletionRead.kt').read_text()
        owner = main.split('@Composable private fun completionReadAction()', 1)[1].split('private fun completionPageReadable()', 1)[0]
        self.assertIn('val window = if (readable) currentShownWindow() else null', owner)
        physical = (SRC / 'ChatPhysicalRows.kt').read_text().split('internal class StreamingRunInputs', 1)[0]
        self.assertIn('if (window != null && id != null) window.owners.completedIn(id) else emptySet()', owner)
        self.assertIn('if (message.role == Message.ASSISTANT_ROLE)', physical)
        self.assertIn('completed.getOrPut(message.conversationId)', physical)
        self.assertIn('completed[conversation].orEmpty()', physical)
        self.assertIn('published.runOwner.conversationId == expected.conversationId', owner)
        self.assertIn('published.runOwner.runId == expected.runId -> published.runRows', owner)
        self.assertIn('else -> published.earlierRows', owner)
        self.assertIn('expected.runId, it.id, it.segmentIndex).listKey', owner)
        self.assertIn('id?.value == it.conversationId && (it.messageId to it.runId) in completed', owner)
        self.assertIn('remember(TurnSnapshotKey(turns), expected)', owner)
        self.assertIn('val renderedRevealTurns = remember(TurnSnapshotKey(turns))', main)
        self.assertIn('message.status == RunStatus.COMPLETED', physical)
        self.assertIn('message.id.value to message.runId.value', physical)
        self.assertIn('CompletionReadOwner(id, generation, revision, completed)', owner)
        self.assertIn('rememberCompletionReceipt(owner)', owner)
        self.assertIn('chatActions(completionReadAction(), mediaParameters)', main)
        self.assertIn('onVisibleCompleted = onVisibleCompleted', main)
        self.assertIn('remember(owner) { mutableStateOf<Receipt?>(null) }', source)
        self.assertIn('LaunchedEffect(owner)', source)
        self.assertIn('withContext(Dispatchers.IO)', source)
        self.assertIn('catch (cancelled: CancellationException) { throw cancelled }', source)
        self.assertIn('(it.messageId to it.runId) in owner.completed', source)
        self.assertIn('if (owner == null) return@LaunchedEffect', source)
        self.assertNotIn('contentRevision', source)

    def test_ack_keeps_the_exact_receipt_and_two_measured_frames(self):
        main = (SRC / 'MainActivity.kt').read_text()
        read = main.split('@Composable private fun completionReadAction()', 1)[1].split('private fun completionPageReadable()', 1)[0]
        self.assertIn('it.ownerMessageId == expected.messageId && it.status == RunStatus.COMPLETED', read)
        self.assertIn('finalKey in visibleKeys', read)
        self.assertIn('acknowledgeCompletion(receipt, generation, revision)?.let', read)
        self.assertIn('pending.await() && receiptState.value == receipt) receiptState.value = null', read)
        writer = (SRC / 'ui/screens/chat/conversation/CompletionRead.kt').read_text().split('class CompletionReadWrites', 1)[1]
        self.assertIn('pending[receipt]?.let { return it }', writer)
        self.assertIn('withContext(Dispatchers.IO) { write() }', writer)
        self.assertIn('if (removed) onSuccess()', writer)
        self.assertIn('finally { pending.remove(receipt) }', writer)
        ack = main.split('private fun acknowledgeCompletion(', 1)[1].split('@Composable private fun DictationComposerEntry', 1)[0]
        for gate in ('completionPageReadable()', 'editorGeneration != generation', 'controller.dataRevision != revision', 'completionShown(receipt)'):
            self.assertIn(gate, ack)
        marker = (SRC / 'storage/ConversationCompletionMarkers.kt').read_text()
        self.assertIn('conversation_id=? AND message_id=? AND run_id=? AND token=?', marker)
        observer = (SRC / 'ui/screens/chat/conversation/ChatMessageList.kt').read_text().split('// Read confirmation observes', 1)[1].split('    SideEffect { onViewportReady(', 1)[0]
        self.assertNotIn('LaunchedEffect(userMessageEntrance, listState)', observer)
        self.assertEqual(2, observer.count('withFrameNanos { }'))
        self.assertIn('completedVisibleTurns(visibleKeys, currentAssistants, ::projectionReady, ::revealSettled)', observer)
        self.assertNotIn('currentTurns.filterIsInstance', observer)
        self.assertIn('val current = currentAssistants', observer)
        self.assertEqual(2, observer.count('measuredReplyKeys(layout, requireEnd = true)'))
        self.assertIn('it.listKey in stillVisible && current[it.listKey] == it', observer)
        self.assertIn('revealSettled(it)', observer)

    def test_timer_inputs_exclude_text_without_changing_domain_elapsed_arithmetic(self):
        source = (SRC / 'ui/screens/chat/conversation/ReportedReasoningCard.kt').read_text()
        self.assertIn('ReasoningElapsedTime(ownerKey, rememberReasoningTiming(reported)', source)
        self.assertIn('ReportedReasoning(it.itemId, "", it.elapsedMillis, it.activeSinceNanos)', source)
        self.assertIn('return remember(timing) { timing }', source)
        self.assertIn('checkNotNull(item.elapsedAt(now))', source)
        self.assertIn('delay(100L)', source)
        self.assertIn('rememberReasoningElapsed(reported, live, nanoTime)', source)

    def test_reveal_traversal_stays_at_active_leaf_and_preserves_node_budgets(self):
        source = (SRC / 'ui/screens/chat/conversation/MessageMarkdown.kt').read_text()
        host = source.split('private fun MarkdownBlocks(', 1)[1].split('private fun MarkdownBlockBody(', 1)[0]
        render, fallback = host.split('private fun rememberMarkdownBlockSlots(', 1)
        self.assertIn('it.blocks === blocks && it.slots.isNotEmpty()', render)
        self.assertIn('remember(NavigationInput(blocks)) { bodyRevealPlan(blocks, committed.latest) }', source)
        self.assertIn('val slots = fixed?.slots ?: prepared?.slots ?: rememberMarkdownBlockSlots(blocks)', render)
        # Block-list memoization must key the immutable list by its actual
        # publication identity; structural-equal handoffs must not retain old ASTs.
        self.assertIn('val slots = remember(NavigationInput(blocks))', fallback)
        identity = (SRC / 'ui/screens/chat/conversation/AssistantWorkflowContent.kt').read_text()
        self.assertIn('value === other.value', identity.split('internal class NavigationInput', 1)[1])
        self.assertIn('val length = markdownBlockLength(block)', fallback)
        self.assertNotIn('markdownBlockLength(', render)
        self.assertIn('for ((block, offset, length) in slots)', host)
        self.assertNotIn('visibility.value', host)
        self.assertIn('rememberMarkdownVisibility(visibility, offset, length)', host)
        self.assertIn('for ((index, item) in block.items.withIndex())', source)
        self.assertIn('derivedStateOf { visibility.value > 0 }', source)
        self.assertIn('if (!shown.value) return', source)
        self.assertIn('rememberMarkdownVisibility(visibility, offset, lengths[index])', source)
        self.assertIn('markdownBlocksLength(it.blocks).coerceAtLeast(1)', source)
        helper = (SRC / 'ui/screens/chat/conversation/MarkdownVisibility.kt').read_text()
        self.assertIn('(parent.value - start).coerceIn(0, length)', helper)
        self.assertNotIn('return@forEachIndexed', source)

    def test_long_workflow_reveal_limits_use_precomputed_source_ranges(self):
        source = (SRC / 'ui/screens/chat/conversation/MarkdownReveal.kt').read_text()
        target = source.split('internal class MarkdownTypingTarget(', 1)[1].split('internal class MarkdownTypingState', 1)[0]
        lookup = target.split('fun limit(id: String, visible: Int): Int {', 1)[1]
        precomputed = target.split('private val orderedRanges = buildList {', 1)[1].split('private fun rangeAt(', 1)[0]
        frame_methods = target.split('private fun rangeAt(', 1)[1]
        self.assertIn('add(PartRange(offset, part.length, MarkdownTextBoundaries(part.displayed)))', precomputed)
        self.assertIn('offset += part.length', precomputed)
        self.assertIn('putIfAbsent(part.source.id, orderedRanges[index])', precomputed)
        self.assertNotIn('MarkdownTextBoundaries(', frame_methods)
        self.assertNotIn('parts.', frame_methods)
        self.assertNotIn('for (', frame_methods)
        self.assertNotIn('.forEach', frame_methods)
        self.assertIn('if (range.start + range.length <= position.toLong()) low = middle + 1 else high = middle', frame_methods)
        self.assertIn('range.boundaries.floor((end.toLong() - range.start).toInt())', frame_methods)
        self.assertIn('range.boundaries.next(local)', frame_methods)
        self.assertIn('var offset = 0L', target)
        self.assertIn('val range = ranges[id] ?: return 0', lookup)
        self.assertNotIn('for (', lookup)
        self.assertNotIn('parts.', lookup)
        regression = (SRC.parents[4] / 'test/kotlin/app/daiyu/android/ui/screens/chat/conversation/MarkdownRevealInvalidationTest.kt').read_text()
        self.assertIn('longWorkflowAnimationFramesDoNotRescanCompletedSources', regression)
        self.assertIn('repeat(120)', regression)
        self.assertIn('0, sourceReads', regression)

    def test_context_strings_are_remembered_by_numbers_and_locale(self):
        helper = (SRC / 'ui/screens/chat/conversation/ChatContextUsage.kt').read_text()
        self.assertIn('remember(usage.inputTokens, usage.windowTokens, locale)', helper)
        self.assertIn('usage.label(locale) to usage.tokensLabel(locale)', helper)
        main = (SRC / 'MainActivity.kt').read_text()
        self.assertIn('rememberChatContextUsageLabels(contextUsage, usageLocale)', main)
        self.assertIn('contextUsageText = contextUsageLabels.first', main)
        self.assertIn('contextTokensText = contextUsageLabels.second', main)


if __name__ == '__main__':
    unittest.main()
