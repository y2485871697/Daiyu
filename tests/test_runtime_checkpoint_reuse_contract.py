"""Guard production wiring; exercise its exact SQL with host SQLite, not Android."""
from pathlib import Path
import re
import sqlite3
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/kotlin/app/daiyu/android"
STORE = (APP / "storage/SQLiteRuntimeStore.kt").read_text()


class RuntimeCheckpointReuseContract(unittest.TestCase):
    def test_pressure_observes_both_original_monitor_entries_and_only_existing_rows(self):
        diag = (APP / 'diagnostics/RuntimeDiagnostics.kt').read_text()
        self.assertEqual(2, STORE.count('withCheckpointMonitor(this, pressure, beforeLock = {'))
        self.assertEqual(2, STORE.count('}) { CheckpointInterrupt.protect {'))
        self.assertIn('plan = prepareCommit(checkpoint, allowFrame = false)', STORE)
        self.assertIn('commit(plan, plan.value.supplements.single { it.id == supplement.id }, pressure)', STORE)
        protected = STORE.split('}) { CheckpointInterrupt.protect {', 1)[1].split('} }', 1)[0]
        self.assertIn('if (probe == null) commit(plan, null, pressure, checked, streamLarge)', protected)
        self.assertIn('probe.during(CheckpointPressure.VisitProbe.Work.CHECKPOINT) { commit(plan, null, pressure, checked, streamLarge) }', protected)
        self.assertEqual(2, diag.count('CheckpointPressure() else null'))
        self.assertIn('code == Code.STALL || (stage == Stage.CHECKPOINT_TRANSACTION && code == Code.END)', diag)
        self.assertLess(STORE.index('val preserved = prior.second'), STORE.index('pressure?.prior('))
        self.assertLess(STORE.index('pressure?.prior('), STORE.index('val previous = requireNotNull(read(db, m.id.value, borrowFrom = m)).value'))
        metrics = (APP / 'diagnostics/CheckpointPressure.kt').read_text()
        self.assertLess(metrics.index('pressure.entering()'), metrics.index('try { beforeLock()'))
        self.assertLess(metrics.index('try { beforeLock()'), metrics.index('return synchronized(monitor)'))
        self.assertLess(metrics.index('return synchronized(monitor)'), metrics.index('pressure?.acquired(System.nanoTime() - started)'))
        for forbidden in ('RuntimeDiagnostics.event', 'Thread.currentThread', 'RunCheckpoint', 'File(', 'getStackTrace'):
            self.assertNotIn(forbidden, metrics)

    def test_payload_proof_and_fallback_are_in_the_original_write_transaction(self):
        commit = STORE.split("private fun prepareCommit(input: RunCheckpoint", 1)[1].split(
            "if (contextChanged) contextUsageRevision++", 1)[0]
        self.assertLess(commit.index("transactions.run { db ->"), commit.index("CAST(payload AS BLOB)=CAST(? AS BLOB)"))
        self.assertIn("query.bindBlob(1, checkpointReuse.expectedPayload(m.id.value))", commit)
        self.assertIn("query.bindString(2, m.id.value)", commit)
        self.assertIn("SQLiteCursor(driver, table, query)", commit)
        self.assertIn("checkpointReuse.preservation(stamp, c.getInt(6) == 1)", commit)
        checks = ['val preserved = prior.second', 'if (preserved != null) preparations.preserve(preserved, checkpoint)',
                  'else {', 'val previous = requireNotNull(read(db, m.id.value, borrowFrom = m)).value', 'preparations.preserve(previous, checkpoint)',
                  'decodedPrior = previous.message','database.runtimeMessage(db, m, decodeReuse, decodedPrior, checkpointJsonWriter)']
        offset = 0
        for token in checks:
            offset = commit.index(token, offset) + len(token)
        self.assertIn("c.getType(1) == android.database.Cursor.FIELD_TYPE_INTEGER", commit)
        for field in ["c.getString(0) == checkpoint.owner", "c.getLong(1) == checkpoint.revision - 1",
                      "c.getString(2) != ExecutionPhase.TERMINAL.name", "c.getString(3) == processOwner",
                      "c.getString(4) == m.conversationId.value", "c.getString(5) == m.runId.value"]:
            self.assertIn(field, commit)

    def test_atomic_writes_and_cas_still_precede_cache_publication(self):
        commit = STORE.split("private fun prepareCommit(input: RunCheckpoint", 1)[1].split(
            "if (contextChanged) contextUsageRevision++", 1)[0]
        publish = commit.index("checkpointReuse.committed(checkpoint, processOwner, encoded, frame, projection?.result, linked = frameWrite != null)")
        for call in ["database.insertRuntimeSupplement", "database.writeRuntimeMessage", "ConversationUsageStore.record",
                     "CloudContextUsageStore.record", "publishRunCompression", "publishRunArchive"]:
            self.assertLess(commit.index(call), publish)
        self.assertIn("writeCheckpoint(db, checkpoint, encoded, prior?.first, evidence = plan.evidence)", commit)
        write = STORE.split("private fun writeCheckpoint(", 1)[1].split("@Synchronized override fun close()", 1)[0]
        self.assertIn("message_id=? AND owner=? AND revision=? AND phase!='TERMINAL' AND process_owner=?", write)
        self.assertIn("statement.bindLong(11, prior.revision)", write)
        self.assertIn("payload=CAST(? AS TEXT)", write)
        self.assertIn("statement.bindBlob(8, encoded)", write)
        self.assertIn("} catch (failure: Throwable) {\n            discardRun(checkpoint.message, checkpoint.owner)\n            throw failure", commit)
        cleanup = STORE.split("private fun discardRun(", 1)[1].split("@Synchronized override fun readCommittedCheckpoint", 1)[0]
        for token in ("runningFrames[id]?.belongsTo(message, owner, processOwner) == true",
                      "runningFrames.remove(id)", "checkpointReuse.discard(message, owner, processOwner)",
                      "checkpointJsonWriter.clear()", "messageDecodeReuse.retire(message)",
                      "messageDecodeReuse.limitPacking(checkpointReuse.availableForRows())"):
            self.assertIn(token, cleanup)
        for token in ("runningFrames.clear()", "checkpointReuse.clear()", "messageDecodeReuse.clear()"):
            self.assertNotIn(token, commit + cleanup)
        self.assertIn("runningFrames.clear()", STORE.split('@Synchronized override fun close()', 1)[1])
        post = commit.split("publishRunArchive(db, checkpoint)", 1)[1]
        # The only work between closing the transaction/measurement and the
        # original finish marker is a timestamp on the opt-in replay event.
        returned = "pressure?.replayEvent?.get()?.returned()"
        finished = "pressure?.transactionFinished(finishStart)"
        self.assertRegex(post, r"^\s*}\s*}\s*" + re.escape(returned) + r"\s*" + re.escape(finished))
        self.assertEqual(commit.count(returned), 1)
        self.assertEqual(commit.count(finished), 1)
        publication = [returned, finished, "val publishStart = pressure?.mark() ?: 0L",
                       "if (frameWrite != null) runningFrames[messageKey] = frameWrite.frame else runningFrames.remove(messageKey)",
                       "val frame = messageDecodeReuse.packPayload(checkpoint.message.id.value, encoded, copied)",
                       "checkpointReuse.committed(checkpoint, processOwner, encoded, frame, projection?.result, linked = frameWrite != null)"]
        positions = [post.index(token) for token in publication]
        self.assertEqual(sorted(positions), positions)
        close = STORE.split("@Synchronized override fun close()", 1)[1].split("companion object", 1)[0]
        self.assertLess(close.index("checkpointReuse.clear()"), close.index("lock.release()"))

    def test_cache_is_a_bounded_single_lease_projection_not_an_execution_authority(self):
        cache = (APP / "storage/RuntimeCheckpointReuse.kt").read_text()
        self.assertIn("maxBytes: Int = ChatCacheBudget.CHECKPOINT_BYTES", cache)
        budget = (APP / "storage/ChatCacheBudget.kt").read_text()
        self.assertIn("const val MIB = 1024 * 1024", budget)
        self.assertIn("const val CHECKPOINT_BYTES = 16 * MIB", budget)
        self.assertIn("exactPayload && it.stamp == stamp", cache)
        self.assertIn("checkpoint.phase == ExecutionPhase.TERMINAL || encoded.size > maxBytes", cache)
        self.assertIn("CheckpointPreservation.capture(checkpoint)", cache)
        for forbidden in ["hashCode(", "reconcileCheckpoint(", "readCommittedCheckpoint(", "mutableStateOf", "RunCheckpointCodec.decode"]:
            self.assertNotIn(forbidden, cache)

    def test_recovery_metadata_uses_the_same_strict_parse(self):
        codec = (APP / "storage/RunCheckpointCodec.kt").read_text()
        self.assertIn("fun decode(text: String): RunCheckpoint = decodeWithRecovery(text).checkpoint", codec)
        self.assertIn(".also(::validate), recoveryOwner)", codec)
        read = STORE.split("private fun read(db: SQLiteDatabase, messageId: String, purpose: ReadWork = ReadWork.FRAME_GENERAL,\n            borrowFrom: Message? = null,\n        ): Stored?", 1)[1].split("return Stored", 1)[0]
        self.assertIn("RunningHistoryFrame.read(db, messageId, key, logical, limit)", read)
        self.assertLess(read.index("metadata to decoded"), read.index("if (ownTransaction) db.endTransaction()"))
        self.assertIn("val (metadata, decoded) = raw", read)
        self.assertIn("val value = decoded.checkpoint", read)
        self.assertIn("RunCheckpointCodec.decodeWithRecovery(payload, bytes)", read)
        self.assertIn("return decodeWithRecovery(parseText(text), bytes.toInt(), resolveHistory)", codec)
        self.assertEqual(1, codec.count('CheckpointStringPool.unpack(parsed, MAX_BYTES)'))
        self.assertIn("MAX_BYTES - RECOVERY_RESERVE - bytes", codec)
        self.assertIn("MAX_BYTES - RECOVERY_RESERVE - (frame.canonicalBytes - 2)", codec)
        stream = codec.split('internal fun parseStorage(', 1)[1].split('internal fun decodeWithRecovery(', 1)[0]
        for required in ['Strictness.STRICT', 'preserveInt = true', 'JsonToken.END_DOCUMENT', 'tokens.finish()']:
            self.assertIn(required, stream)
        for forbidden in ['readText(', 'JSONTokener(', 'catch (']:
            self.assertNotIn(forbidden, stream)
        sqlite = (ROOT / 'app/src/main/kotlin/app/daiyu/android/storage/SQLiteText.kt').read_text()
        self.assertIn('const val CHECKPOINT_STREAM_BYTES = 128 * 1024', sqlite)
        self.assertIn('require(bytes in CHECKPOINT_STREAM_BYTES..RunCheckpointCodec.MAX_BYTES)', sqlite)
        large = read.split('if (bytes >= SQLiteText.CHECKPOINT_STREAM_BYTES)', 1)[1].split('} else {', 1)[0]
        self.assertIn('SQLiteText.withCheckpointReader(db, messageId, bytes) { reader ->\n                        RunCheckpointCodec.parseStorage(reader, borrowFrom)', large)
        self.assertNotIn('SQLiteText.read(', large)
        self.assertEqual(1, large.count('SQLiteText.withCheckpointReader('))
        self.assertEqual(1, large.count('RunCheckpointCodec.parseStorage('))
        self.assertIn('HistoryStringReader.Scratch(checkpoint = CheckpointReadStrings(borrowFrom))', stream)
        recovery = STORE.split('fun recoverPending(beforeQuestionRecovery:', 1)[1].split('recovered = true', 1)[0]
        gates = ['val priors = recoverable(database.readableDatabase)', 'priors.forEach { prepareQuestionRecovery',
                 'transactions.run { db ->', 'val ids = recoverableIds(db)', 'check(ids.size == priors.size)',
                 'priors.forEachIndexed', 'id == prior.value.message.id.value && read(db, id, borrowFrom = prior.value.message) == prior',
                 'priors.forEach { reconcile(db, it) }']
        self.assertEqual([recovery.index(g) for g in gates], sorted(recovery.index(g) for g in gates))
        self.assertIn("decoded.recoverySourceOwner", read)
        self.assertNotIn("JSONObject(payload)", read)
        for field in ["value.message.id.value == messageId", "value.message.conversationId.value == metadata[0]",
                      "value.message.runId.value == metadata[1]", "value.owner == metadata[2]",
                      "value.revision.toString() == metadata[3]", "value.phase.name == metadata[4]"]:
            self.assertIn(field, read)

    def test_native_history_receipt_reuse_is_the_same_lease_on_all_write_paths(self):
        history = (APP / "storage/MessageHistoryCodec.kt").read_text()
        database = (APP / "storage/ConversationDatabase.kt").read_text()
        archive = (APP / "context/ContextStorage.kt").read_text()
        codec = (APP / "storage/RunCheckpointCodec.kt").read_text()
        reuse = (APP / "storage/CommitMessageDecodeReuse.kt").read_text()
        self.assertIn("internal val historyReceipts = ScreenHistoryReceiptReuse()", reuse)
        self.assertIn("historyReceipts.clear()", reuse.split("fun clear()", 1)[1])
        fallback = database.split("private fun storedArray(raw: String)", 1)[1].split("private fun storedBlockArray", 1)[0]
        for guard in ("parser.nextValue()", "if (array !is JSONArray) throw org.json.JSONException(",
                      "while (parser.more())", "when (parser.next())", "else -> throw org.json.JSONException("):
            self.assertIn(guard, fallback)
        for call in ["MessageHistoryCodec.decode(verified?.history ?: storedArray(columns.history), receipts)",
                     "jsonStrings(storedArray(columns.protocol))", "return storedArray(raw)",
                     "decodeStoredMessage(compact, false, receipts = decodeReuse.historyReceipts, verified = candidate)",
                     "decodeStoredMessage(compact, strictBlocks, receipts = decodeReuse?.historyReceipts)",
                     "MessageHistoryCodec.validate(message, decodeReuse?.historyReceipts)",
                     "MessageHistoryCodec.encode(message.historySegments, decodeReuse?.historyReceipts)"]:
            self.assertIn(call, database)
        self.assertIn('val receipts = decodeReuse?.historyReceipts ?: if (coldTerminal) ScreenHistoryReceiptReuse(maxEntries = 1) else null', database)
        self.assertIn('MessageHistoryCodec.read(it, receipts)', database)
        self.assertIn('verified?.segments ?: history?.value, receipts, priorWriter)', database)
        self.assertIn('MessageHistoryCodec.validate(message, receipts)', database)
        self.assertIn('if (!exact("blocks", body) || !exact("protocol", protocol)) return null', database)
        for call in ["buildArray(messages, historyReceipts)", "MessageHistoryCodec.validate(message, historyReceipts)",
                     "MessageHistoryCodec.encode(message.historySegments, historyReceipts)"]:
            self.assertIn(call, archive)
        self.assertIn("ArchiveCodec.checkpointArray(rows, historyReceipts)", codec)
        self.assertIn("val root = buildRoot(value, historyReceipts, projection)", codec)
        self.assertLess(history.index("MessageHistory.validateSegment(segment)"),
                        history.index("reuse?.validate(segment.protocolItems, segment.blocks, index, ::proof)"))
        self.assertIn("MessageHistoryCodec.validate(message, decodeReuse?.historyReceipts)", database)

    def test_encoding_and_published_facts_use_the_same_frozen_input(self):
        commit = STORE.split("private fun prepareCommit(input: RunCheckpoint", 1)[1].split(
            "if (contextChanged) contextUsageRevision++", 1)[0]
        encoded = re.search(
            r"RunCheckpointCodec\.encodeUtf8\(\s*checkpoint,\s*checkpointJsonWriter,"
            r"\s*historyReceipts\s*=\s*messageDecodeReuse\.historyReceipts,\s*projection\s*=\s*projection\s*\)", commit)
        self.assertIsNotNone(encoded)
        self.assertLess(commit.index("projection = checkpointReuse.projectedHistory(checkpoint, processOwner)"), encoded.start())
        chain = ["CheckpointPreservation.freeze(input)", "RunningHistoryFrame.prepare(checkpoint, processOwner, null,",
                 "return PreparedCommit(checkpoint, CheckpointDisplayEvidence.prepare(checkpoint, displayHashes), frame)",
                 "private fun commit(plan: PreparedCommit", "val checkpoint = plan.value", "it.frame.stillCovers(checkpoint.history)"]
        positions = [commit.index(token) for token in chain] + [encoded.start()]
        self.assertEqual(positions, sorted(positions))
        self.assertIn("checkpointReuse.committed(checkpoint, processOwner, encoded, frame, projection?.result, linked = frameWrite != null)", commit)
        facts = (APP / "context/CheckpointPreservation.kt").read_text()
        for token in ["usageRequests = value.usageRequests.toList()", "usage = value.usage.toList()",
                      "it.copy(summaries = it.summaries.toList())"]:
            self.assertIn(token, facts)

    def test_prefix_is_prepared_outside_sql_and_old_storage_detaches_only_after_validation(self):
        commit = STORE.split('private fun prepareCommit(input:', 1)[1].split('@Synchronized override fun readCommittedCheckpoint', 1)[0]
        tokens = ['CheckpointPreservation.freeze(input)', 'if (supplement == null) checkpointReuse.appendCandidate',
                  'RunCheckpointCodec.stageAppend(checkpoint, checkpointJsonWriter,', 'transactions.run { db ->',
                  'checkpointReuse.preservation(stamp, c.getInt(6) == 1)', 'preparations.preserve(preserved, checkpoint)',
                  'val persisted = if (decodedPrior == null) database.runtimeMessage(db, m, decodeReuse,',
                  'compareExpected = prior?.second != null && supplement == null && m.status == RunStatus.RUNNING)',
                  'else database.runtimeMessage(db, m, decodeReuse, decodedPrior, checkpointJsonWriter)',
                  'check(persisted.status == RunStatus.RUNNING)',
                  'encoded = output.finish(checkpointReuse, prior)', 'writeCheckpoint(db, checkpoint, encoded, prior?.first, evidence = plan.evidence)',
                  'checkpointReuse.committed(checkpoint, processOwner, encoded, frame, projection?.result, linked = frameWrite != null)']
        offsets = [commit.index(token) for token in tokens]
        self.assertEqual(offsets, sorted(offsets))
        self.assertEqual(1, commit.count('output.finish('))
        cache = (APP / 'storage/RuntimeCheckpointReuse.kt').read_text()
        for token in ['bytes.size <= maxBytes - retainedBytes', 'entry.facts !== facts', 'entry.stamp != stamp',
                      'entry.encoded !== bytes', 'it !== entry && it.encoded === bytes']:
            self.assertIn(token, cache)
        payload = (APP / 'storage/CheckpointPayload.kt').read_text()
        self.assertLess(payload.index('cache.detachVerified'), payload.index('suffix.copyInto(result'))
        self.assertIn('TAIL_BYTES = 64 * 1024', payload)
        codec = (APP / 'storage/RunCheckpointCodec.kt').read_text()
        self.assertIn('writer.stageAppend(buildRoot(value, historyReceipts), MAX_BYTES - RECOVERY_RESERVE, previous)', codec)

    def test_wide_receipt_is_not_a_hash_or_a_working_buffer(self):
        commit = STORE.split('private fun commit(plan:', 1)[1].split('private fun discardRun(', 1)[0]
        steps = ['transactions.run { db ->', 'val found = cursor.use', 'wide.stamp == found.first',
                 'expected.matches(db, m.id.value, ByteArray(LargeSqlJson.SLAB))',
                 'wide.hint.get() ?: expected.rowHint()', 'found.first to wide.facts',
                 'preparations.preserve(preserved, checkpoint)', 'database.runtimeMessage(db, m, decodeReuse,',
                 'val encoded = output.finish(checkpointReuse, prior)',
                 'writeCheckpoint(db, checkpoint, encoded, prior?.first, evidence = plan.evidence)',
                 'directColumns = stream != null, releasedPayload = encoded.takeIf', 'publishRunArchive(db, checkpoint)',
                 'pressure?.transactionFinished(finishStart)', 'checkpointReuse.admitWide(']
        self.assertEqual(sorted(commit.index(t) for t in steps), [commit.index(t) for t in steps])
        src = (APP / 'storage/LargeSqlJson.kt').read_text()
        for token in ['query.getColumnLength(0) != size',
                      'query.readColumnBlob(0, actual, 0, count, offset) == count',
                      'java.util.Arrays.equals(slab, 0, count, actual, 0, count)',
                      'leaf.get() ?: return null', 'private val leaves: Array<WeakReference<String>>',
                      'reader.strictness = Strictness.STRICT', 'next == pinned.size',
                      'CheckpointStringPool.unpack(parsed, RunCheckpointCodec.MAX_BYTES)',
                      'db.lastChangedRowCount.toLong() == 1L', 'value.size <= released.size',
                      'stmt.bindBlob(next++, released, 0, value.size)', 'value.writeInto(released)']:
            self.assertIn(token, src)
        write = STORE.split('private fun writeCheckpoint(', 1)[1].split('@Synchronized override fun close()', 1)[0]
        steps = ['statement.bindBlob(8, encoded)', 'check(statement.executeUpdateDelete() == 1)',
                 'SELECT CAST(payload AS BLOB)=? FROM runtime_checkpoints WHERE message_id=?',
                 'it.bindBlob(1, encoded)', 'it.simpleQueryForLong() == 1L', 'CheckpointDisplayEvidence.write(']
        self.assertEqual(sorted(write.index(t) for t in steps), [write.index(t) for t in steps])
        self.assertNotIn('fun expression()', src)
        self.assertNotIn('||', src.split('val sql = "UPDATE messages', 1)[1].split('private val size:', 1)[0])
        self.assertNotIn('hashCode(', src)
        cache = (APP / 'storage/RuntimeCheckpointReuse.kt').read_text()
        self.assertIn('if (recipe.charge > maxBytes - retainedBytes - reserved - optionalBytes) return', cache)
        self.assertIn('if (wide?.stamp?.belongsTo(message, owner, process) == true) dropWide()', cache)

    def test_all_original_preservation_rejections_remain(self):
        facts = (APP / "context/CheckpointPreservation.kt").read_text()
        for code in ["main_request_coverage_dropped", "summary_usage_changed_after_handoff", "runtime_compaction_dropped",
                     "runtime_summary_admission_dropped", "runtime_summary_without_admission"]:
            self.assertIn(code, facts)
        preparation = (APP / "context/SQLitePreparationRuntime.kt").read_text()
        self.assertIn("CheckpointPreservation.capture(prior).preserve(next)", preparation)
        self.assertIn("internal fun preserve(prior: CheckpointPreservation, next: RunCheckpoint) = prior.preserve(next)", preparation)


class RuntimePayloadProofSql(unittest.TestCase):
    """No product DB access; use the production query on an isolated in-memory DB."""

    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.execute("CREATE TABLE runtime_checkpoints(message_id TEXT PRIMARY KEY, owner TEXT, revision INTEGER, "
                        "phase TEXT, process_owner TEXT, conversation_id TEXT, run_id TEXT, payload TEXT)")
        self.query = re.search(r'"(SELECT owner,revision,phase,process_owner,conversation_id,run_id,CAST\(payload AS BLOB\).*?)"', STORE).group(1)

    def proof(self, stored, expected):
        self.db.execute("DELETE FROM runtime_checkpoints")
        self.db.execute("INSERT INTO runtime_checkpoints VALUES ('m','o',7,'STREAMING','p','c','r',?)", (stored,))
        return self.db.execute(self.query, (expected.encode("utf-8"), "m")).fetchone()[6]

    def test_exact_large_unicode_payload_matches(self):
        payload = '{"text":"' + "数🙂e\u0301" * 70_000 + '"}'
        self.assertEqual(1, self.proof(payload, payload))
        self.assertEqual(0, self.proof(payload, payload[:-2] + 'x"}'))

    def test_real_screenshot_sized_payload_is_still_proven_byte_for_byte(self):
        payload = "x" * 13_709_122
        self.assertEqual(1, self.proof(payload, payload))
        self.assertEqual(0, self.proof(payload, payload[:-1] + "y"))

    def test_text_collation_and_same_hash_are_not_payload_identity(self):
        for stored, expected in [("Aa", "BB"), ("JSON", "json"), ("é", "e\u0301"), ("x\x00a", "x\x00b"), ("x", "x ")]:
            with self.subTest(stored=stored, expected=expected):
                self.assertEqual(0, self.proof(stored, expected))

    def test_blob_binding_persists_text_without_changing_bytes_and_rollback_is_atomic(self):
        columns = re.search(r'val columns = "([^"]+)"', STORE).group(1)
        insert = re.search(r'"(INSERT INTO runtime_checkpoints[^"\n]+)"', STORE).group(1).replace('$columns', columns)
        raw = '{"value":"中🙂\\u0000"}'.encode('utf-8')
        args = ('m', 'c', 'r', 'o', 1, 'STREAMING', 'p', raw)
        self.db.execute(insert, args)
        self.db.commit()
        self.assertEqual(('text', raw), self.db.execute('SELECT typeof(payload),CAST(payload AS BLOB) FROM runtime_checkpoints').fetchone())
        self.db.execute('BEGIN')
        self.db.execute('UPDATE runtime_checkpoints SET payload=CAST(? AS TEXT)', (b'changed',))
        self.db.rollback()
        self.assertEqual(('text', raw), self.db.execute('SELECT typeof(payload),CAST(payload AS BLOB) FROM runtime_checkpoints').fetchone())

    def test_null_and_missing_rows_cannot_prove_identity(self):
        self.assertIsNone(self.proof(None, ""))
        self.assertIsNone(self.db.execute(self.query, ("", "missing")).fetchone())

    def test_same_metadata_changed_payload_and_rollback_are_visible(self):
        self.assertEqual(1, self.proof("committed", "committed"))
        self.db.commit()
        self.db.execute("BEGIN")
        self.db.execute("UPDATE runtime_checkpoints SET payload='changed' WHERE message_id='m'")
        self.assertEqual(0, self.db.execute(self.query, ("committed", "m")).fetchone()[6])
        self.db.rollback()
        row = self.db.execute(self.query, ("committed", "m")).fetchone()
        self.assertEqual(("o", 7, "STREAMING", "p", "c", "r", 1), row)


if __name__ == "__main__":
    unittest.main()
