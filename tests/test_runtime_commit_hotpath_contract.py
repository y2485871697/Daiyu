"""Production wiring for bounded reuse; Android behavior is checked by JVM DB fixtures."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
STORE = ROOT / 'app/src/main/kotlin/app/daiyu/android/storage/SQLiteRuntimeStore.kt'


class RuntimeCommitHotpathContract(unittest.TestCase):
    def setUp(self):
        self.source = STORE.read_text()
        self.prepare, commit = self.source.split('private fun prepareCommit(input:', 1)[1].split(
            'private fun commit(plan: PreparedCommit', 1)
        self.commit = commit.split(
            '@Synchronized override fun readCommittedCheckpoint', 1)[0]

    def test_lease_decode_reuse_keeps_fresh_sql_validation_and_clears_at_boundaries(self):
        self.assertIn('private val messageDecodeReuse = CommitMessageDecodeReuse()', self.source)
        self.assertIn('val decodeReuse = messageDecodeReuse', self.commit)
        self.assertIn('if (decodedPrior == null) database.runtimeMessage(db, m, decodeReuse, '
                      'compareExpected = prior?.second != null && supplement == null && m.status == RunStatus.RUNNING) '
                      'else database.runtimeMessage(db, m, decodeReuse, decodedPrior, checkpointJsonWriter)',
                      ' '.join(self.commit.split()))
        self.assertIn('beforeCheckpoint = persisted', self.commit)
        self.assertIn('database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)', self.commit)
        self.assertNotIn('messageDecodeReuse.clear()', self.commit)
        self.assertLess(self.commit.index('messageDecodeReuse.begin(checkpoint.message)'),
                        self.commit.index('messageDecodeReuse.prepare('))
        terminal = self.commit.split('if (checkpoint.phase == ExecutionPhase.TERMINAL) {', 1)[1].split('} catch', 1)[0]
        self.assertIn('messageDecodeReuse.retire(checkpoint.message)', terminal)
        self.assertIn('checkpointJsonWriter.clear()', terminal)
        self.assertLess(self.commit.index('checkpointReuse.committed('), self.commit.index('messageDecodeReuse.retire('))
        close = self.source.split('@Synchronized override fun close()', 1)[1]
        self.assertIn('messageDecodeReuse.close()', close)
        database = (ROOT / 'app/src/main/kotlin/app/daiyu/android/storage/ConversationDatabase.kt').read_text()
        stored = database.split('internal fun storedMessage(', 1)[1].split('internal fun videoInputs', 1)[0]
        runtime = database.split('internal fun runtimeMessage(', 1)[1].split('internal fun insertRuntimeSupplement', 1)[0]
        self.assertIn('return readMessageRow(db, expected.conversationId, expected.id.value, decodeReuse', runtime)
        self.assertIn('updated = if (compareExpected) expected else null, runtimePoint = RuntimeRowRead.Point.BEFORE', runtime)
        self.assertIn('require(it.runId == expected.runId && it.role == Message.ASSISTANT_ROLE)', runtime)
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
        self.assertIn('discardRun(checkpoint.message, checkpoint.owner)', failure)
        self.assertIn('checkpointJsonWriter.clear()', failure.split('private fun discardRun(', 1)[1])
        self.assertIn('throw failure', failure)
        close = self.source.split('@Synchronized override fun close()', 1)[1].split('companion object', 1)[0]
        self.assertIn('checkpointJsonWriter.clear()', close)

    def test_heap_pressure_only_abandons_optional_copies_after_output(self):
        # Freeze the input outside the monitor. Only the serialized writer may
        # release optional caches; do so before borrowing this run's buffers.
        self.assertNotIn('checkpointJsonWriter.', self.prepare)
        self.assertLess(self.commit.index('checkpointJsonWriter.trimBeforeCheckpoint()'),
                        self.commit.index('messageDecodeReuse.prepare('))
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
        # A null capture must emit and return BEFORE entering the optional copy
        # path. Pausing mid-scan must still prevent publication of partial bytes.
        fast, capture = writer.split('if (chunks == null) {', 1)[1].split('var bytesTotal = 0', 1)
        self.assertIn('scanStringUtf8(source, exact, emit = emit)', fast)
        self.assertLess(fast.index('scanStringUtf8('), fast.index('return'))
        self.assertNotIn('utf8Strings[', fast)
        self.assertLess(fragment.index('if (pressure?.paused != true) {'), fragment.index('chunks.add('))
        publish = capture.split('bytesTotal += length', 1)[1].split('retainedUtf8Bytes += bytesTotal', 1)[0]
        self.assertRegex(publish, r'if \(pressure\?\.paused != true\) \{\s*check\(bytesTotal == cacheBytes\)\s*'
                         r'utf8Strings\[checkNotNull\(key\)\] = Utf8String\(chunks, bytesTotal, lossless\)')

    def test_each_event_still_encodes_and_commits_before_reuse_publication(self):
        self.assertLess(self.prepare.index('CheckpointPreservation.freeze(input)'),
                        self.prepare.index('return PreparedCommit(checkpoint, CheckpointDisplayEvidence.prepare(checkpoint, displayHashes), frame)'))
        self.assertLess(self.commit.index('val checkpoint = plan.value'), self.commit.index('RunCheckpointCodec.encodeUtf8('))
        self.assertIn('c.getLong(1) == checkpoint.revision - 1', self.commit)
        self.assertIn('CAST(payload AS BLOB)=CAST(? AS BLOB)', self.commit)
        self.assertIn('writeCheckpoint(db, checkpoint, encoded, prior?.first, evidence = plan.evidence)', self.commit)
        writer = self.source.split('private fun writeCheckpoint(', 1)[1].split(
            '@Synchronized override fun close()', 1)[0]
        self.assertIn('INSERT INTO runtime_checkpoints($columns) VALUES(?,?,?,?,?,?,?,CAST(? AS TEXT))', writer)
        self.assertIn('payload=CAST(? AS TEXT)', writer)
        self.assertIn("WHERE message_id=? AND owner=? AND revision=? AND phase!='TERMINAL' AND process_owner=?", writer)
        self.assertIn('statement.bindBlob(8, encoded)', writer)
        self.assertIn('check(statement.executeInsert() != -1L)', writer)
        self.assertIn('check(statement.executeUpdateDelete() == 1)', writer)
        self.assertLess(self.commit.index('writeCheckpoint(db, checkpoint, encoded, prior?.first, evidence = plan.evidence)'),
                        self.commit.index('database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)'))
        self.assertLess(self.commit.index('database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)'),
                        self.commit.index('checkpointReuse.committed(checkpoint, processOwner, encoded, frame, projection?.result, linked = frameWrite != null)'))
        self.assertLess(self.commit.index('writeCheckpoint(db, checkpoint, encoded, prior?.first, evidence = plan.evidence)'),
                        self.commit.index('frameWrite?.verify(db)'))
        self.assertLess(self.commit.index('frameWrite?.verify(db)'),
                        self.commit.index('database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)'))
        self.assertLess(self.commit.index('database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)'),
                        self.commit.index('runningFrames[messageKey] = frameWrite.frame'))
        self.assertNotIn('runCatching', self.commit)
        self.assertNotIn('launch(', self.commit)

    def test_stopped_proof_reads_after_the_update_and_never_admits_a_terminal_key(self):
        database = (STORE.parent / 'ConversationDatabase.kt').read_text()
        write = database.split('internal fun writeRuntimeMessage(', 1)[1].split('private fun compactRunningColumns(', 1)[0]
        for token in ('message.status == RunStatus.STOPPED && message.error == null',
                      'prior.blocks == message.blocks && prior.protocolItems == message.protocolItems',
                      'stoppedTrimmed = if (stopWithSameBody) trimmed else null'):
            self.assertIn(token, write)
        self.assertLess(write.index('statement.executeUpdateDelete()'), write.index('stoppedTrimmed ='))
        check = database.split('val stopped = written?.takeIf', 1)[1].split('return@map actual', 1)[0]
        self.assertIn('decodeReuse?.stoppedRow(db, stopped, it, boundHistory, candidate)', check)
        self.assertIn('?: storedMessage(db, id, messageId, runtimePoint = RuntimeRowRead.Point.AFTER_MESSAGE)', check)
        self.assertIn('check(actual == stopped)', check)
        cache = (STORE.parent / 'CommitMessageDecodeReuse.kt').read_text()
        proof = cache.split('private fun matchesAssistant(', 1)[1].split('internal fun runningRow(', 1)[0]
        self.assertIn("CAST(rtrim(CAST(? AS TEXT),' ') AS BLOB)", proof)
        for column in ('blocks', 'protocol', 'history_segments'):
            self.assertIn('CAST(' + column + ' AS BLOB)=', proof)
        for token in ('entries.add(', 'textReads.remember(', 'packedRows[', 'return written'):
            self.assertNotIn(token, proof)
        checks = ['matchesAssistant(db, c, trimmed, newHistory)', 'proof.writer.matchesColumn(tree, newHistory)',
                  'MessageHistoryCodec.decode(tree, historyReceipts)', 'if (stopped != written) return null',
                  'MessageHistoryCodec.validate(stopped, historyReceipts)', 'MessageImages.validate(stopped)', 'return stopped']
        positions = [proof.index(token) for token in checks]
        self.assertEqual(positions, sorted(positions))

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
