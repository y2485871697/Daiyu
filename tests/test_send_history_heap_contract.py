import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'

class SendHistoryHeap(unittest.TestCase):
    def test_large_rows_cannot_fall_through_to_materializing_reader(self):
        text = (APP / 'storage/ConversationDatabase.kt').read_text()
        loop = text.split('internal fun matchesStoredHistory(', 1)[1].split('internal fun videoInputs', 1)[0]
        order = ['check(db.inTransaction())', 'ChatHistoryPayload.RAW_BYTES_SQL', 'ORDER BY seq',
                 'cursor.isNull(1)', 'cursor.getLong(1)', 'if (bytes >= SendHistoryRead.LARGE)',
                 'if (!provenSendRow(db, id, row, strictBlocks, local, bytes)) return@use false',
                 'continue', 'storedMessage(db, id, row.id.value', '!cursor.moveToNext()\n']
        self.assertEqual(sorted(loop.index(s) for s in order), [loop.index(s) for s in order])
        self.assertNotIn('row.historySegments.size == 1', loop)
        proof = text.split('internal fun provenSendRow(', 1)[1].split('internal fun matchesStoredHistory', 1)[0]
        for guard in ('SendHistoryRead.sameError', 'source.exactSendColumns(body, protocol, history)',
                      'SendHistoryRead.matchesAlternate', 'MessageHistoryCodec.validate(decoded',
                      'MessageImages.validate(decoded)', 'return decoded == row'):
            self.assertIn(guard, proof)
        self.assertNotIn('storedMessage(', proof)

    def test_alternate_stream_is_complete_and_independent(self):
        src = (APP / 'storage/SendHistoryRead.kt').read_text()
        for guard in ('SQLiteText.withReader', 'Strictness.STRICT', 'JsonToken.END_DOCUMENT',
                      'i == count', 'matches("blocks"', 'matches("protocol"', 'matches("history_segments"',
                      'ArchiveCodec.decodeBlock(value, tools)', 'store.decodeStoredBlock(value)',
                      'MessageHistoryCodec.decodeSegment(value, receipts)', 'MessageHistoryCodec.validate(row'):
            self.assertIn(guard, src)
        for forbidden in ('SQLiteText.read(', 'JSONArray(', 'readText()', 'OutOfMemoryError', 'System.gc('):
            self.assertNotIn(forbidden, src)
        handset = ROOT / 'app/src/performanceTest/kotlin/app/daiyu/android'
        self.assertIn('verifyLargeSendRead(target)', (handset / 'HistoryRefreshPressureTest.kt').read_text())
        self.assertIn('CREATE TRIGGER mutate', (handset / 'SendHistoryReadCheck.kt').read_text())
