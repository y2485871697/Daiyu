"""Keep durable receipt decoding off the UI publisher without weakening snapshot validation."""
from pathlib import Path
import unittest
ROOT = Path(__file__).resolve().parents[1]
class ReceiptSnapshotContract(unittest.TestCase):
    def test_one_receipt_and_one_segment_projection_per_publication(self):
        host = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        publish = host.split('private fun publishChat(rowsChanged:', 1)[1].split('private fun requestScroll', 1)[0]
        self.assertEqual(1, publish.count('currentToolReceiptKey()'))
        self.assertIn('prepareToolReceipts(currentReceipts)', publish)
        self.assertIn('checkNotNull(publication).history', publish)
        self.assertIn('ChatTurnMapper.Publication(projection.timelineRows())', publish)
        batch = host.split('fun timelineRows(): ChatTimelineRows {', 1)[1].split('fun displayRows(', 1)[0]
        self.assertIn('val window = currentShownWindow()', batch)
        self.assertIn('val messages = window.messages', batch)
        self.assertIn('ChatTimelineRows(messages, window.timelinePrefix).also { batch = it }', batch)
        self.assertIn('batch?.takeIf { it.messages === messages }', host)
        self.assertIn('displayBatch?.takeIf { it.window === window }', host)
        self.assertIn('displayWindow?.let { displayRows(it).anchorKeys() }', host)
        self.assertIn('?: timelineRows().anchorKeys()', host)
        self.assertIn('projection.timelineRows(), validateFlat = receiptsReady', publish)
        mapping = publish.split('fun mapPublishedTurns()', 1)[1].split('val remapTurns', 1)[0]
        self.assertIn('RetainedToolOutcomes.committedReader(', mapping)
        self.assertIn('else mapPublishedTurns()', publish)
        rows = (ROOT / 'app/src/main/kotlin/app/daiyu/android/timeline/StoppedTimeline.kt').read_text()
        self.assertIn('sources?.map { it.message } ?: MessageHistory.expand(messages)', rows)
        mapper = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatTurnMapper.kt').read_text()
        self.assertIn('TimelineAnchor.forEachExpandedKey(history)', rows)
        self.assertIn('timeline?.history ?: MessageHistory.expand(messages)', mapper)
        self.assertIn('val rowKeys = timeline?.preparedKeys', mapper)
        self.assertIn('val segment = prepared?.segment ?: nextSegment?.get(owner) ?: 0', mapper)
        self.assertIn('ChatTurnMapper.map(publication ?:', publish)
        self.assertNotIn('MessageHistory.expand(shown', publish)
        self.assertIn('val retainedReceipts = if (displayWindow != null) null', publish)
        self.assertIn('val retainedDisplayReceipts = if (displayWindow == null) null', publish)

    def test_all_payload_queries_share_a_transaction_and_outer_ownership_is_preserved(self):
        text = (ROOT / 'app/src/main/kotlin/app/daiyu/android/storage/SQLiteRuntimeStore.kt').read_text()
        read = text.split('private fun read(db: SQLiteDatabase, messageId: String, purpose: ReadWork = ReadWork.FRAME_GENERAL,\n            borrowFrom: Message? = null,\n        ): Stored?', 1)[1].split('private val leases', 1)[0]
        self.assertIn('val ownTransaction = !db.inTransaction()', read)
        self.assertIn('db.beginTransactionReadOnly()', read)
        self.assertIn('else db.beginTransactionNonExclusive()', read)
        self.assertLess(read.index('val raw = try'), read.index('SQLiteText.read('))
        self.assertLess(read.index('SQLiteText.read('), read.index('if (ownTransaction) db.endTransaction()'))
        sequence = ['val raw = try', 'length(CAST(payload AS BLOB))', 'val bytes = metadata[6].toInt()',
                    'if (bytes >= SQLiteText.CHECKPOINT_STREAM_BYTES)',
                    'SQLiteText.withCheckpointReader(db, messageId, bytes) { reader ->\n                        RunCheckpointCodec.parseStorage(reader, borrowFrom)',
                    'SQLiteText.read(', 'RunCheckpointCodec.parseText(text)',
                    'RunCheckpointCodec.decodeWithRecovery(payload, bytes)',
                    'RunningHistoryFrame.read(db, messageId, key, logical, limit)', 'metadata to decoded',
                    'if (ownTransaction) db.endTransaction()', 'val (metadata, decoded) = raw']
        indexes = [read.index(item) for item in sequence]
        self.assertEqual(indexes, sorted(indexes))
        self.assertIn('检查点元数据不匹配', read)
    def test_missing_receipt_does_not_invent_a_live_execution(self):
        host = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        self.assertIn('RetainedToolOutcomes.pendingProjection(message, block,', host)
        projection = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/RetainedToolOutcomes.kt').read_text()
        pending = projection.split('fun pendingProjection(', 1)[1].split('fun projectionReader(database:', 1)[0]
        self.assertIn('if (block.result == null) {', pending)
        self.assertIn('ToolReceiptUi(WorkStepState.UNKNOWN, ToolActivityUi.UNKNOWN)', pending)
        self.assertIn('block.invocation.id !in liveState.activeToolCalls', pending)
        self.assertIn('status != RunStatus.RUNNING', pending)
        self.assertNotIn('WorkStepState.OK', pending)
        self.assertNotIn('JSONObject', pending)
    def test_both_display_paths_prefer_exact_committed_evidence_without_waiting_for_io(self):
        host = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        visible = host.split('val currentReceipts =', 1)[1].split('val visibleChildNames', 1)[0]
        self.assertIn('controller.activeFor(selected?.id)?.let(controller::committedToolReceipts)', visible)
        self.assertIn('currentReceipts.sources)', visible)
        for path, committed, retained in (
            ('visibleToolReceipts', 'committedReceipts(WorkStepOwnerUi(', 'retainedReceipts?.invoke(message, block)'),
            ('visibleDisplayReceipts', 'committedReceipts(owner, block)', 'retainedDisplayReceipts?.invoke(owner, block)'),
        ):
            with self.subTest(path=path):
                body = visible.split(f'val {path} =', 1)[1].split('\n                val ', 1)[0]
                self.assertLess(body.index(committed), body.index(retained))
                self.assertLess(body.index(retained), body.index('RetainedToolOutcomes.pendingProjection('))
        source = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/RetainedToolOutcomes.kt').read_text()
        reader = source.split('fun committedReader(', 1)[1].split('internal class Snapshot', 1)[0]
        for fence in ('it.conversation == message.conversationId.value', 'it.run == message.runId.value',
                      'it.message == message.id.value', 'identity != owner || block.result == null',
                      'positions[block] ?: return@reader null', 'committed[Result(block.invocation, block.result, index)]'):
            self.assertIn(fence, reader)
        self.assertIn('ToolDisposition.SUCCEEDED, ToolDisposition.FAILED, ToolDisposition.NOT_EXECUTED ->', reader)
        self.assertIn('else -> null', reader)
        self.assertNotIn('ToolDisposition.UNKNOWN', reader)
        self.assertNotIn('database', reader)

    def test_display_fallback_uses_same_exact_live_aware_unknown_projection(self):
        activity = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ToolActivityUi.kt').read_text()
        self.assertNotIn('READING', activity)
        self.assertNotIn('读取结果', activity)
        host = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        display = host.split('val visibleDisplayReceipts =', 1)[1].split('val visibleChildNames', 1)[0]
        self.assertIn('retainedDisplayReceipts?.invoke(owner, block)', display)
        self.assertIn('if (receiptsReady && block.result != null) null else', display)
        self.assertIn('RetainedToolOutcomes.pendingProjection(source.status, block,', display)
        self.assertIn('liveState = live?.let(controller::runState)', display)
        self.assertNotIn('ToolActivityUi.RUNNING', display)
        self.assertNotIn('WorkStepState.OK', display)

    def test_the_ui_publisher_keeps_database_reads_on_the_worker(self):
        text = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        publish = text.split('private fun publishChat(rowsChanged:', 1)[1].split('private fun requestScroll', 1)[0]
        self.assertNotIn('RetainedToolOutcomes.projectionReader(controller.database', publish)
        self.assertIn('toolReceiptSnapshot?.displayReader(loaded, currentReceipts, controller::runState, controller::runStopping)', publish)
        self.assertIn('retainedReceipts?.invoke(message, block)', publish)
        self.assertIn('if (receiptsReady) questionCards =', publish)
        prepare = text.split('private fun prepareToolReceipts(key: ToolReceiptKey)', 1)[1].split('private fun publishChat()', 1)[0]
        self.assertIn('withContext(Dispatchers.IO)', prepare)
        self.assertIn('!key.canDisplayFor(currentToolReceiptKey())', prepare)
        self.assertIn('!key.canDisplayFor(currentToolReceiptKey())) publishChat()', prepare)
        self.assertIn('toolReceiptRequested != key', prepare)
    def test_display_projection_consumes_receipts_without_forging_authoritative_messages(self):
        host = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        display_call = host.split('return displayWindow?.let { window -> ChatTurnMapper.mapDisplay(window,', 1)[1].split('?: ChatTurnMapper.map(', 1)[0]
        self.assertIn('toolReceipt = visibleDisplayReceipts', display_call)
        mapper = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/screens/chat/conversation/ChatTurnMapper.kt').read_text()
        display = mapper.split('internal fun mapDisplay(', 1)[1].split('private data class RenderMessage', 1)[0]
        # One lookup per occurrence, not independent samples of a changing live owner.
        self.assertEqual(1, display.count('toolReceipt('))
        self.assertIn('fun receipt(message: RenderMessage, block: MessageBlock.Tool) = toolReceipt(\n'
                      '            WorkStepOwnerUi(message.conversationId.value, message.runId.value, message.id.value), block)', display)
        self.assertIn('mapRows(history, owners, { _, _ -> null }, { _, _ -> null },', display)
        self.assertNotIn('receipt(message, block)', display)
        self.assertEqual(1, display.count('::receipt, { timestamp'))
        assistant = mapper.split('private fun mapAssistant(', 1)[1]
        self.assertEqual(1, assistant.count('activity(message, block)'))
        self.assertIn('mappedSteps = steps', assistant)
        self.assertIn('steps?.next() ?: workStep(message, block,', mapper)
        step = mapper.split('private fun workStep(', 1)[1].split('private fun displayText(', 1)[0]
        self.assertEqual(1, step.count('toolState(message, block)'))
        self.assertIn('val receipt = projection?.state ?: toolState(message, block)', step)
        self.assertIn('else receipt ?: when (confirmedError)', step)
        self.assertIn('else projection?.activity ?: ToolActivityUi.from(receipt', step)
        self.assertIn('awaitingDispatch = !(projection?.dispatched', step)
        self.assertIn('renderKey = toolRenderKey(message, block, occurrence)', step)
        self.assertNotIn('Message(', display.replace('RenderMessage(', ''))

    def test_pane_prepares_matching_receipts_before_first_publish_and_retains_async_update_guards(self):
        host = (ROOT / 'app/src/main/kotlin/app/daiyu/android/MainActivity.kt').read_text()
        prepare = host.split('private suspend fun preparePaneSnapshot(', 1)[1].split('private fun retainedConversation', 1)[0]
        self.assertNotIn('RetainedToolOutcomes.Snapshot.read(', prepare)
        self.assertIn('toolReceiptReader(snapshot.messages.map { it.second }, snapshot.display)', prepare)
        self.assertIn('toolReceipts = toolReceipts', prepare)
        select = host.split('private fun select(conversation: Conversation?, prepared:', 1)[1].split('private fun sendDraft(', 1)[0]
        self.assertLess(select.index('installPreparedToolReceipts(prepared)'), select.index('refresh()'))
        self.assertIn('key?.canDisplayFor(currentToolReceiptKey()) == true', host)
        self.assertIn('toolReceiptKey?.canDisplayFor(key) == true', host)
        self.assertNotIn('adoptPreparedToolReceipts', host)
        self.assertIn('RetainedToolOutcomes.Snapshot.read(controller.database, rows, display)', host)
        worker = host.split('private fun prepareToolReceipts(key: ToolReceiptKey): Boolean', 1)[1].split('private fun completeToolReceipts(', 1)[0]
        for fragment in ('val rows = currentShownWindow().messages', 'val display = displayWindow', 'val read = toolReceiptReader',
                         'toolReceiptRead?.cancel()', 'toolReceiptRequested?.canDisplayFor(key) == true',
                         'withContext(Dispatchers.IO)', 'read(rows, display)', 'completeToolReceipts(request, key, snapshot)',
                         'catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }',
                         'catch (_: Exception)', 'toolReceiptRequest === request'):
            self.assertIn(fragment, worker)
        complete = host.split('private fun completeToolReceipts(', 1)[1].split('private fun publishChat()', 1)[0]
        for fragment in ('!activityUsable()', 'toolReceiptRequest !== request', 'toolReceiptRequested != key',
                         '!key.canDisplayFor(currentToolReceiptKey())'):
            self.assertIn(fragment, complete)
        self.assertLess(complete.index('!key.canDisplayFor'), complete.index('toolReceiptKey = key'))
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ToolReceiptPauseActivityTest.kt').read_text()
        self.assertIn('testPaneReentryPreparesReceiptsBeforeDisplayAndAuthoritativeHistory', test)
        self.assertIn('previous page remains selected while receipt IO is blocked', test)
        self.assertIn('display consumes completed evidence without waiting for history', test)

    def test_body_growth_is_not_a_reason_to_decode_checkpoints_again(self):
        text = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ui/RetainedToolOutcomes.kt').read_text()
        source = text.split('internal fun sources(', 1)[1].split('internal class Snapshot', 1)[0]
        self.assertIn('filterIsInstance<MessageBlock.Tool>()', source)
        self.assertNotIn('MessageBlock.Text', source)
        self.assertIn('Result(block.invocation, block.result, sourcePosition)', text)
        evidence = (ROOT / 'app/src/main/kotlin/app/daiyu/android/storage/CheckpointDisplayEvidence.kt').read_text()
        self.assertIn('snapshot.message.runId.value != source.run', evidence)
        self.assertIn('snapshot.message.conversationId.value != source.conversation', evidence)
if __name__ == '__main__': unittest.main()
