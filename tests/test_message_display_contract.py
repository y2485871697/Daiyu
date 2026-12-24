"""Display-only startup wiring; behavioral SQLite and Activity tests execute in cloud."""
from pathlib import Path
import unittest
import re
ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'

class MessageDisplayContract(unittest.TestCase):
    def test_pane_does_not_require_authoritative_history(self):
        host = (APP / 'MainActivity.kt').read_text()
        reader = host.split('internal var paneConversationReader:', 1)[1].split('private var paneSelectionJob', 1)[0]
        self.assertIn('controller.database.initialChatDisplay(conversation.id, timing)', reader)
        database = (APP / 'storage/ConversationDatabase.kt').read_text()
        self.assertIn('readDisplayMessages(id, Long.MAX_VALUE, 50, latestRunOnly = true, minimumTailRows = 12, timing = timing)', database)
        self.assertIn('controller.database.visibleConversation(ConversationId(id), timing)', reader)
        self.assertNotIn('database.conversations(', reader)
        self.assertNotIn('database.messages(', reader)
        self.assertIn('private var displayWindow by mutableStateOf<', host)
        self.assertIn('displayWindow = prepared?.display', host)
        self.assertIn('shown = prepared?.messages.orEmpty().toMutableList()', host)
        self.assertIn('capturedDisplay !== displayWindow', host)
        self.assertIn('dataRevision = revision.data', host)
        self.assertIn('titleRevision = revision.title', host)
        self.assertIn('displayWindow?.let { window -> ChatTurnMapper.mapDisplay(window,', host)
        self.assertNotIn('if (displayWindow != null) return', host.split('private fun refreshTimeline(projection: TimelinePublication)', 1)[1].split('private var messageMediaCommitRevision', 1)[0])
        self.assertIn('controller.timelineHistory(snapshot.conversation.id, anchors)', host)
        self.assertIn('timelineEntries = prepared?.timeline?.entries.orEmpty()', host)
        self.assertIn('timelineReadRevision = prepared?.timeline?.revision ?: -1L', host)
        self.assertIn('timelineReadAnchors = prepared?.timeline?.anchors', host)
        self.assertIn('projection.displayRows(it).withStoppedRuns(savedTimeline)', host)
        self.assertIn('timelineReadAnchors == anchors', host)
        self.assertIn('currentTimelineAnchors() != anchors', host)

    def test_unanswered_tail_selects_the_latest_answer_before_payload_reads(self):
        store = (APP / 'storage/MessageDisplayStore.kt').read_text()
        selection = store.split('val inScope = if (!latestRunOnly)', 1)[1].split('timing?.finishMetadata()', 1)[0]
        self.assertIn('metadata.indexOfLast { it.role == Message.ASSISTANT_ROLE }', selection)
        self.assertIn('if (assistant < 0) metadata', selection)
        self.assertIn('metadata[first - 1].run == run', selection)
        self.assertIn('metadata.subList(first, metadata.size)', selection)
        self.assertNotIn('payload', selection)
        self.assertIn('fun payloadText(value: JSONObject, row: Metadata)', store)
        self.assertIn('row.bytes < SQLiteText.CHUNK_BYTES', store)
        self.assertIn('deferredRows = metadata.size - ids.size', store)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ConversationPaneSwitchActivityTest.kt').read_text()
        self.assertIn('testUnansweredTailShowsLatestAnswerAndUserBeforeOlderDisplayReadCompletes', device)
        self.assertIn('assertLatestBodyVisibleBeforeOlderRead(unansweredTail = true)', device)

    def test_projection_cannot_supply_protocol_or_capabilities(self):
        dto = (APP / 'storage/MessageDisplayWindow.kt').read_text()
        self.assertNotIn('protocolItems', dto)
        mapper = (APP / 'ui/screens/chat/conversation/ChatTurnMapper.kt').read_text()
        display = mapper.split('internal fun mapDisplay(', 1)[1].split('private data class RenderMessage', 1)[0]
        self.assertNotIn('Message(', display.replace('RenderMessage(', ''))
        self.assertNotIn('MessageHistory.expand', display)
        self.assertIn('originals[Triple(', display)
        self.assertIn('owners[TurnOwner(', display)
        self.assertIn('require(displayRows.window === window)', display)
        self.assertIn('val ordered = displayRows.ordered', display)
        self.assertIn('window.rows[entry.sourcePhysicalIndex].second', display)
        self.assertIn('reconnects, childTaskNames, ordered)', display)
        order = (APP / 'timeline/StoppedTimeline.kt').read_text().split('internal class DisplayTimelineRows', 1)[1]
        self.assertIn('part.role == Message.USER_ROLE', order)
        self.assertIn('add(Triple(row.conversationId, row.runId, part.messageId))', order)
        self.assertIn('Triple(row.conversationId, row.runId, row.id) !in supplements', order)
        self.assertNotIn('MessageHistory.expand', order)

    def test_cache_invalidates_in_transaction_and_hit_never_reads_protocol(self):
        store = (APP / 'storage/MessageDisplayStore.kt').read_text()
        for event in ['BEFORE UPDATE ON messages', 'AFTER INSERT ON messages', 'BEFORE DELETE ON messages']:
            self.assertIn(event, store)
        self.assertIn('check(db.inTransaction())', store)
        self.assertIn('reader.skipValue()', store)
        miss = store.split('val projection = hit ?: run {', 1)[1]
        self.assertIn('if (hasCandidate(row.role, blocks))', miss)
        self.assertNotIn('retainCoordinates', store)
        self.assertIn('repairHistory(db, row.id, segments, projections)', miss)
        self.assertIn('"messages", "protocol"', miss)
        self.assertNotIn('"messages", "protocol"', store.split('val projection = hit ?: run {', 1)[0])
        self.assertIn('val version = value.getInt("version")', store)
        self.assertIn('version in 3..4', store)
        self.assertIn('JSONObject().put("version", 4)', store)
        self.assertIn('encodedBlocks == "assistant-history"', store)
        self.assertIn('row.coordinateBlocks != historyBlocks', store)
        self.assertIn('projections.length() == 0', store)
        self.assertIn('value.getJSONArray("projections")', store)
        self.assertIn('coordinateBlocks = blocks', store)
        self.assertIn('coordinateBlocks = it.blocks', store)
        self.assertNotIn('block.put("text"', store)
        db = (APP / 'storage/ConversationDatabase.kt').read_text()
        schema = re.search(r'null,\s*(\d+)\)', db)
        self.assertIsNotNone(schema)
        self.assertGreaterEqual(int(schema.group(1)), 32)
        upgrade = db.split('override fun onUpgrade(', 1)[1]
        self.assertLess(upgrade.index('MessageDisplayStore.install(db)'), upgrade.rindex('migrateVideoBlocks(db)'))
        canonical = db.split('internal fun storedMessage(', 1)[1].split('internal fun videoInputs(', 1)[0]
        self.assertIn('requireNotNull(text("protocol"))', canonical)
        self.assertIn('MessageHistoryCodec.validate(message, decodeReuse?.historyReceipts)', canonical)
        self.assertIn('decodeColumns().also(::validateRead)', canonical)
        self.assertIn('decodeReuse.read(columns, ::decodeColumns, ::validateRead)', canonical)
        reuse = (APP / 'storage/CommitMessageDecodeReuse.kt').read_text()
        self.assertIn('validate(hit.message)', reuse)
        self.assertIn('snapshot(decode()).also(validate)', reuse)
        self.assertNotIn('SQLiteMessageVideoStore', canonical)

    def test_display_reads_frozen_identity_for_the_exact_reply_without_authority(self):
        store = (APP / 'storage/MessageDisplayStore.kt').read_text()
        self.assertIn('AssistantReplyIdentities.read(db, conversation, projection.runId, projection.id)', store)
        self.assertIn('projection.copy(assistantIdentity = identity)', store)
        mapper = (APP / 'ui/screens/chat/conversation/ChatTurnMapper.kt').read_text()
        display = mapper.split('internal fun mapDisplay(', 1)[1].split('private data class RenderMessage', 1)[0]
        self.assertIn('originals[Triple(message.conversationId, message.runId,', display)
        self.assertIn(']?.assistantIdentity', display)
        device = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/ConversationPaneSwitchActivityTest.kt').read_text()
        case = device.split('fun testPreparedDisplayDoesNotReparseToolsOrHydrateAuthorityBehindDrawer()', 1)[1].split('\n    fun ', 1)[0]
        self.assertIn('AssistantReplyIdentity("default", "代鱼")', case)
        self.assertLess(case.index('.single().assistantIdentity'), case.index('getDeclaredMethod("dismissSidebar")'))
        self.assertIn('assertEquals(0, hydrationReads.get())', case)

    def test_cloud_regressions_are_wired(self):
        check = (ROOT / '.github/workflows/chat-workflow-checks.yml').read_text()
        self.assertIn('--tests app.daiyu.android.storage.MessageDisplayStoreTest', check)
        self.assertIn('--tests app.daiyu.android.ui.screens.chat.conversation.StreamingHistoryRefreshTest', check)
        test = (ROOT / 'app/src/androidTest/kotlin/app/daiyu/android/RestoredMarkdownActivityTest.kt').read_text()
        self.assertIn('testDisplayPublishesRealBodyAndDraftWhileAuthorityReadIsBlocked', test)
        self.assertIn('assertEquals(scroll, state().scrollRequest!!.serial)', test)
        self.assertIn('assertEquals(keys, state().turns.map { it.listKey })', test)

if __name__ == '__main__':
    unittest.main()
