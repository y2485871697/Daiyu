import unittest
from pathlib import Path

APP = Path(__file__).resolve().parents[1] / 'app/src/main/kotlin/app/daiyu/android'


class HistoryShapeContract(unittest.TestCase):
    def test_accepted_marker_preserves_evidence_before_any_projection(self):
        src = (APP / 'references/MessageReferenceReader.kt').read_text()
        gate = src.split('fun forRun(', 1)[1]
        prior, projection = gate.split('val index = frozen.map', 1)
        for check in ('role == Message.USER_ROLE', 'MessageQuote.PREFIX in it.text',
                      'marker(row.role, row.blocks)', 'row.historySegments.any { marker(it.role, it.blocks) }',
                      'return MessageReferenceReader(owner, frozen, originals)'):
            self.assertIn(check, prior)
        self.assertNotIn('SharedReceiptProtocol', prior)
        self.assertIn('row.role != Message.ASSISTANT_ROLE', projection)
        self.assertIn('segment.role != Message.ASSISTANT_ROLE', projection)
        self.assertEqual(2, projection.count('protocolItems = emptyList()'))
        self.assertIn('History(MessageHistory.expand(originals())', src)
        self.assertIn('ColdHistoryList.positions(blocks) { block -> when (block)', src)
        self.assertIn('block.copy(result = null)', src)
        self.assertIn('block.copy(text = "")', src)
        self.assertIn('return listOf(blocks.invocationOnly())', src)

    def test_counts_do_not_inflate_payloads_or_serialize_history(self):
        shape = (APP / 'context/HistoryShape.kt').read_text()
        self.assertLess(shape.index('blocks.bodyUnits'), shape.index('for (block in blocks)'))
        for costly in ('protocolItems', '.historySegments', 'toByteArray', 'JSONObject', 'toString(', 'rawQuery', '.id.value'):
            self.assertNotIn(costly, shape)
        shared = (APP / 'context/SharedReceiptProtocol.kt').read_text()
        for term in ('val units = original.length', 'val bodyUnits get() = body.units', 'fun invocationOnly() = tool'):
            self.assertIn(term, shared)
        db = (APP / 'storage/ConversationDatabase.kt').read_text().split('internal fun matchesStoredHistory(', 1)[1].split('internal fun videoInputs', 1)[0]
        self.assertEqual(1, db.count('db.rawQuery('))
        self.assertIn('bytes - ChatHistoryPayload.ROW_OVERHEAD', db)
        self.assertLess(db.index('val complete = !cursor.moveToNext()'), db.index('Code.HISTORY_VERIFIED_BYTES'))

    def test_join_only_already_frozen_messages(self):
        ctx = (APP / 'context/ContextPreparationCoordinator.kt').read_text()
        for term in ('freezeContextMessages(pending)', 'freezeContextMessages(history.messages)',
                     'Collections.unmodifiableList(this.history.messages + frozen.pendingMessages)',
                     'physical = freezeContextMessages(it)'):
            self.assertIn(term, ctx)
        self.assertNotIn('freezeContextMessages(this.history.messages +', ctx)
