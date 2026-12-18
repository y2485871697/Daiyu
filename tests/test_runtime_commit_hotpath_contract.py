"""Production wiring for bounded reuse; Android behavior is checked by JVM DB fixtures."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
STORE = ROOT / 'app/src/main/kotlin/app/daiyu/android/storage/SQLiteRuntimeStore.kt'


class RuntimeCommitHotpathContract(unittest.TestCase):
    def setUp(self):
        self.source = STORE.read_text()
        self.commit = self.source.split('private fun commit(', 1)[1].split(
            '@Synchronized override fun readCommittedCheckpoint', 1)[0]

    def test_lease_decode_reuse_keeps_fresh_sql_validation_and_clears_at_boundaries(self):
        self.assertIn('private val messageDecodeReuse = CommitMessageDecodeReuse()', self.source)
        self.assertIn('val decodeReuse = messageDecodeReuse', self.commit)
        self.assertIn('database.runtimeMessage(db, m, decodeReuse)', self.commit)
        self.assertIn('database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)', self.commit)
        self.assertIn('messageDecodeReuse.clear()', self.commit)
        close = self.source.split('@Synchronized override fun close()', 1)[1]
        self.assertIn('messageDecodeReuse.close()', close)
        database = (ROOT / 'app/src/main/kotlin/app/daiyu/android/storage/ConversationDatabase.kt').read_text()
        stored = database.split('internal fun storedMessage(', 1)[1].split('internal fun videoInputs', 1)[0]
        self.assertIn('StoredMessageColumns(', stored)
        self.assertIn('decodeReuse.read(columns, ::decodeColumns, ::validateRead)', stored)
        self.assertIn('MessageHistoryCodec.validate(message, decodeReuse?.historyReceipts)', stored)

    def test_utf8_writer_is_reused_but_cleared_at_failure_terminal_and_close(self):
        self.assertIn('private val checkpointJsonWriter = CheckpointJsonWriter(checkpointBuffers = checkpointReuse)', self.source)
        self.assertRegex(self.commit, r'RunCheckpointCodec\.encodeUtf8\(checkpoint, checkpointJsonWriter,\s*'
                         r'historyReceipts = messageDecodeReuse\.historyReceipts, projection = projection\)')
        self.assertLess(self.commit.index('try {'), self.commit.index('RunCheckpointCodec.encodeUtf8('))
        self.assertIn('if (checkpoint.phase == ExecutionPhase.TERMINAL) {', self.commit)
        failure = self.commit.split('catch (failure: Throwable)', 1)[1]
        self.assertIn('checkpointJsonWriter.clear()', failure)
        self.assertIn('throw failure', failure)
        close = self.source.split('@Synchronized override fun close()', 1)[1].split('companion object', 1)[0]
        self.assertIn('checkpointJsonWriter.clear()', close)

    def test_heap_pressure_only_abandons_optional_copies_after_output(self):
        self.assertLess(self.commit.index('checkpointJsonWriter.trimBeforeCheckpoint()'),
                        self.commit.index('CheckpointPreservation.freeze(input)'))
        writer = (STORE.parent / 'CheckpointJsonWriter.kt').read_text()
        drop = writer.split('private fun dropStrings()', 1)[1].split('internal fun trimBeforeCheckpoint()', 1)[0]
        for cache in ['utf8Strings', 'utf8Lengths', 'quoted']:
            self.assertIn(cache + '.clear()', drop)
        for active in ['releaseColumns', 'endAppend', 'checkpointBuffers', 'projected']:
            self.assertNotIn(active, drop)
        self.assertLess(writer.index('if (recycled == null) allowCopy(size + padding)'),
                        writer.index('val result = recycled ?: ByteArray(size + padding)'))
        fragment = writer.split('scanStringUtf8(source, exact, onReplacement', 1)[1].split('bytesTotal += length', 1)[0]
        self.assertLess(fragment.index('emit(bytes, start, length)'), fragment.index('try {'))
        self.assertLess(fragment.index('chunks.add(bytes.copyOfRange('), fragment.index('catch (failure: OutOfMemoryError)'))
        self.assertIn('pressure.pause()', fragment)
        self.assertIn('chunks.clear(); pool?.clear(); dropStrings()', fragment)
        self.assertIn('if (chunks != null && pressure?.paused != true) {', writer.split('bytesTotal += length', 1)[1])

    def test_each_event_still_encodes_and_commits_before_reuse_publication(self):
        self.assertIn('CheckpointPreservation.freeze(input)', self.commit)
        self.assertIn('c.getLong(1) == checkpoint.revision - 1', self.commit)
        self.assertIn('CAST(payload AS BLOB)=CAST(? AS BLOB)', self.commit)
        self.assertIn('writeCheckpoint(db, checkpoint, encoded, prior?.first)', self.commit)
        writer = self.source.split('private fun writeCheckpoint(', 1)[1].split(
            '@Synchronized override fun close()', 1)[0]
        self.assertIn('INSERT INTO runtime_checkpoints($columns) VALUES(?,?,?,?,?,?,?,CAST(? AS TEXT))', writer)
        self.assertIn('payload=CAST(? AS TEXT)', writer)
        self.assertIn("WHERE message_id=? AND owner=? AND revision=? AND phase!='TERMINAL' AND process_owner=?", writer)
        self.assertIn('statement.bindBlob(8, encoded)', writer)
        self.assertIn('check(statement.executeInsert() != -1L)', writer)
        self.assertIn('check(statement.executeUpdateDelete() == 1)', writer)
        self.assertLess(self.commit.index('writeCheckpoint(db, checkpoint, encoded, prior?.first)'),
                        self.commit.index('database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)'))
        self.assertLess(self.commit.index('database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)'),
                        self.commit.index('checkpointReuse.committed(checkpoint, processOwner, encoded, frame, projection?.result, linked = frameWrite != null)'))
        self.assertLess(self.commit.index('writeCheckpoint(db, checkpoint, encoded, prior?.first)'),
                        self.commit.index('frameWrite?.verify(db)'))
        self.assertLess(self.commit.index('frameWrite?.verify(db)'),
                        self.commit.index('database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)'))
        self.assertLess(self.commit.index('database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)'),
                        self.commit.index('runningFrames[messageKey] = frameWrite.frame'))
        self.assertNotIn('runCatching', self.commit)
        self.assertNotIn('launch(', self.commit)

    def test_saved_screenshot_read_does_not_queue_behind_the_run(self):
        controller = (ROOT / 'app/src/main/kotlin/app/daiyu/android/ChatController.kt').read_text()
        reader = controller.split('internal fun loadToolScreenshot(', 1)[1].split('@Synchronized internal fun hasBrowserVisual', 1)[0]
        self.assertIn('screenshotExecutor.execute', reader)
        self.assertNotIn('try { executor.execute', reader)
        self.assertIn('generationReaders++', reader)
        self.assertIn('generationReaders--', reader)
        self.assertIn('committedScreenshotOnWorker(owner, callId)', reader)
        self.assertIn('screenshotExecutor.shutdown()', controller)


if __name__ == '__main__':
    unittest.main()
