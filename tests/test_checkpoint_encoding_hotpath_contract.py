"""Hot-path wiring and bounded host SQLite proof; Android integration is separate."""
from pathlib import Path
import re
import tempfile
import sqlite3
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / 'app/src/main/kotlin/app/daiyu/android'


class CheckpointEncodingHotpathContract(unittest.TestCase):
    def test_blocks_proof_checks_exact_utf8_and_does_not_replace_message_validation(self):
        reuse = (APP / 'storage/CommitMessageDecodeReuse.kt').read_text()
        sql = re.search(r'"(SELECT CAST\(blocks AS BLOB\)=CAST\(\? AS BLOB\) FROM messages WHERE id=\?)"', reuse)[1]
        with sqlite3.connect(':memory:') as db:
            self.addCleanup(db.close)
            db.execute('CREATE TABLE messages(id TEXT PRIMARY KEY,blocks TEXT)')
            raw = '中🙂' * 120000 + 'Aa  '
            db.execute('INSERT INTO messages VALUES(?,?)', ('m', raw))
            for candidate in (raw, raw.rstrip(), raw.replace('Aa', 'BB'), raw + ' '):
                self.assertEqual(int(candidate == raw), db.execute(sql, (candidate, 'm')).fetchone()[0])
            db.execute("UPDATE messages SET blocks=CAST(X'FF' AS TEXT)")
            self.assertEqual(0, db.execute(sql, ('\ufffd', 'm')).fetchone()[0])
        database = (APP / 'storage/ConversationDatabase.kt').read_text()
        self.assertIn('decodeReuse?.verifiedBlocks(db, messageId) ?: requireNotNull(text("blocks"))', database)
        self.assertIn('decodeReuse.read(columns, ::decodeColumns, ::validateRead)', database)
        self.assertIn('if (stable || shortLink) checkpointBuffers?.takeRetired(size + padding) else null',
                      (APP / 'storage/CheckpointJsonWriter.kt').read_text())

    def test_message_row_append_wal_with_unchanged_protocol_and_history(self):
        # Compare only the message row on a file-backed WAL; Kotlin tests cover the binding path.
        source = (APP / 'storage/ConversationDatabase.kt').read_text()
        schema = re.search(r'"(CREATE TABLE messages\(seq [^"]+)"', source)[1]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'messages.db'
            db = sqlite3.connect(path)
            try:
                db.execute('pragma page_size=4096')
                self.assertEqual('wal', db.execute('pragma journal_mode=wal').fetchone()[0])
                db.execute('pragma wal_autocheckpoint=0')
                db.execute(schema)
                db.execute("insert into messages(id,conversation_id,run_id,role,blocks,status,protocol) "
                           "values('a','c','r','assistant','[]','RUNNING',?)", ('["' + 'p' * 120000 + '"]',))
                prefix = b'[{"type":"text","id":"b","text":"' + b'x' * 150000

                def wal(aligned):
                    for rev in range(11):
                        blocks = prefix + b'y' * (rev * 33) + b'"}]'
                        history = b'[{"message_id":"a","role":"assistant","blocks":' + blocks + b',"protocol":[]}]'
                        if aligned:
                            blocks += b' ' * (-len(blocks) % 4096)
                            history += b' ' * (-len(history) % 4096)
                        db.execute("update messages set status='RUNNING', error=null, blocks=cast(? as text), "
                                   "history_segments=cast(? as text) where id='a' and conversation_id='c' and run_id='r' "
                                   "and role='assistant' and status='RUNNING'", (blocks, history))
                        db.commit()
                        if rev == 0:
                            self.assertEqual(0, db.execute('pragma wal_checkpoint(truncate)').fetchone()[0])
                    return Path(str(path) + '-wal').stat().st_size

                before, after = wal(False), wal(True)
                self.assertGreater(after, 0)
                self.assertLess(after * 10, before, (before, after))
            finally:
                db.close()

    def test_multi_megabyte_append_trace_reduces_wal_with_every_revision_committed(self):
        # Real encoded size buckets only; the JSON below is entirely synthetic.
        sizes = [5668864] * 3 + [5693440] * 2 + [5758976] * 4 + [5775360] * 6
        prefix = b'{"history":["' + b'h' * 5400000 + b'"],"message":"'

        def replay(bucket):
            with tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / 'big.db'
                db = sqlite3.connect(path)
                try:
                    db.execute('pragma page_size=4096')
                    self.assertEqual('wal', db.execute('pragma journal_mode=wal').fetchone()[0])
                    db.execute('pragma wal_autocheckpoint=0')
                    db.execute('create table cp(id text primary key,rev integer,payload text)')
                    db.execute("insert into cp values('m',1,'')")
                    for rev, size in enumerate(sizes, 395):
                        suffix = b'","revision":' + str(rev).encode() + b'}'
                        raw = prefix + b'x' * (size - 130 - len(prefix) - len(suffix)) + suffix
                        data = raw + b' ' * (-len(raw) % bucket)
                        db.execute("update cp set id='m',rev=?,payload=cast(? as text) where id='m'", (rev, data))
                        db.commit()
                        self.assertEqual((rev, 1), db.execute('select rev,cast(payload as blob)=? from cp', (data,)).fetchone())
                        if rev == 395:
                            self.assertEqual(0, db.execute('pragma wal_checkpoint(truncate)').fetchone()[0])
                    return Path(str(path) + '-wal').stat().st_size
                finally:
                    db.close()

        before, after = replay(8192), replay(128 * 1024)
        self.assertGreater(after, 0)
        self.assertLess(after * 2, before, (before, after))

    def test_stable_running_layout_reduces_wal_for_small_appends(self):
        # Isolate SQLite's overflow-page behavior. The Kotlin tests exercise the real encoder.
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'checkpoints.db'
            db = sqlite3.connect(path)
            try:
                db.execute('pragma page_size=4096')
                self.assertEqual('wal', db.execute('pragma journal_mode=wal').fetchone()[0])
                db.execute('pragma wal_autocheckpoint=0')
                db.execute('create table cp(id text primary key, rev integer, payload text)')
                db.execute("insert into cp values('m',1,'')")
                history = b'"history":["' + b'h' * 600000 + b'"]'

                def wal(stable):
                    for rev in range(10, 16):
                        message = b'"message":"' + b'x' * rev + b'"'
                        fields = [history, message] if stable else [message, history]
                        data = b'{' + b','.join(fields) + b'}'
                        if stable:
                            data += b' ' * (-len(data) % 8192)
                        db.execute("update cp set id='m',rev=?,payload=cast(? as text) where id='m'", (rev, data))
                        db.commit()
                        if rev == 10:
                            self.assertEqual(0, db.execute('pragma wal_checkpoint(truncate)').fetchone()[0])
                    return Path(str(path) + '-wal').stat().st_size

                baseline, optimized = wal(False), wal(True)
                self.assertGreater(optimized, 0)
                self.assertLess(optimized * 10, baseline, (baseline, optimized))
            finally:
                db.close()

    def test_archive_builder_is_shared_but_only_checkpoint_avoids_the_wire_roundtrip(self):
        archive = (APP / 'context/ContextStorage.kt').read_text()
        codec = (APP / 'storage/RunCheckpointCodec.kt').read_text()
        self.assertIn('fun encode(messages: List<Message>): ByteArray = archiveBytes(buildArray(messages))', archive)
        self.assertRegex(archive, r'internal fun checkpointArray\(messages: List<Message>,\s*'
                         r'historyReceipts: app\.daiyu\.android\.storage\.ScreenHistoryReceiptReuse\? = null\): JSONArray')
        self.assertIn('if (hasUnpairedSurrogate(value))', archive)
        self.assertIn('JSONArray(String(archiveBytes(value), Charsets.UTF_8)) else value', archive)
        self.assertIn('check(MAX_BYTES.toLong() <= ArchiveCodec.MAX_ARCHIVE_BYTES)', codec)
        self.assertIn('fun messages(rows: List<Message>) = ArchiveCodec.checkpointArray(rows, historyReceipts)', codec)
        self.assertNotIn('JSONArray(String(ArchiveCodec.encode(rows)', codec)
        self.assertIn('checkEncodedSize(Utf8Payload.byteCount(it, Long.MAX_VALUE), value.message.status == RunStatus.RUNNING)', codec)
        for gate in ['MessageHistory.validate(messages)', 'validateMessage(message, identities)',
                     'MessageHistoryCodec.validate(message, historyReceipts)', 'MessageTimeCodec.write(item, message.createdAt)']:
            self.assertIn(gate, archive)
        projection = codec.split('fun projectedHistory(rows: List<Message>)', 1)[1].split('val version', 1)[0]
        self.assertIn('messages(listOf(row)).getJSONObject(0)', projection)
        self.assertNotIn('messages(rows)', projection)

    def test_optional_quote_writer_only_replaces_the_final_tree_serialization(self):
        codec = (APP / 'storage/RunCheckpointCodec.kt').read_text()
        writer = (APP / 'storage/CheckpointJsonWriter.kt').read_text()
        encode = codec.split('    private fun buildRoot(value: RunCheckpoint, historyReceipts: ScreenHistoryReceiptReuse?,\n        projection: ProjectedHistoryPrefix.Plan? = null): JSONObject {', 1)[1].split('    internal data class Decoded', 1)[0]
        self.assertIn('validate(value)', encode)
        self.assertIn('fun messages(rows: List<Message>) = ArchiveCodec.checkpointArray(rows, historyReceipts)', encode)
        self.assertIn('buildRoot(value, historyReceipts).let { root -> writer?.write(root) ?: root.toString() }.also {', codec)
        self.assertIn('checkEncodedSize(Utf8Payload.byteCount(it, Long.MAX_VALUE), value.message.status == RunStatus.RUNNING)', codec)
        self.assertIn('fun encodeUtf8(value: RunCheckpoint, writer: CheckpointJsonWriter,', codec)
        self.assertIn('writer.writeCheckpointUtf8(root, limit, running = value.message.status == RunStatus.RUNNING, projection = projection)', codec)
        self.assertIn('require(bytes <= MAX_BYTES - if (running) RECOVERY_RESERVE else 0)', codec)
        self.assertIn('LinkedHashMap<String, String>', writer)
        self.assertIn('JSONObject.quote(source)', writer)
        self.assertIn('JSONObject.numberToString(value)', writer)
        self.assertIn('value === JSONObject.NULL', writer)
        self.assertIn('source.length.toLong() + fragment.length.toLong()', writer)
        self.assertIn('if (cost > maxRetainedChars.toLong()) return fragment', writer)
        self.assertIn('quoted.size >= maxEntries || retainedChars + cost > maxRetainedChars.toLong()', writer)
        self.assertIn('source.length >= minCacheChars', writer)
        self.assertIn('fun clear()', writer)
        self.assertIn('quoted.clear()', writer)

    def test_utf8_sqlite_path_has_exact_output_and_bounded_platform_quoting(self):
        writer = (APP / 'storage/CheckpointJsonWriter.kt').read_text()
        utf8 = writer.split('fun writeUtf8(root: JSONObject, maxBytes: Int)', 1)[1].split('private fun appendValue', 1)[0]
        self.assertIn('if (bytes > maxBytes - size) throw ByteLimitExceeded()', utf8)
        self.assertIn('val result = recycled ?: ByteArray(size + padding)', utf8)
        self.assertIn('minOf(maxBytes - size,', utf8)
        self.assertIn('val stable = running && size >= STABLE_MIN_BYTES', utf8)
        self.assertIn('stable && size < 1024 * 1024 -> 16 * 1024', utf8)
        self.assertIn('if (padding != 0) result.fill(0x20.toByte(), size)', utf8)
        self.assertIn('check(offset == size)', utf8)
        self.assertIn('val size = if (packed === root) expanded else measureUtf8(packed, maxBytes)', writer)
        self.assertIn('writeMeasuredUtf8(packed, size, maxBytes, running, runningColumn = false)', writer)
        self.assertNotIn('source.substring(', utf8)
        self.assertIn('scanStringUtf8(source)', utf8)
        self.assertIn('scanStringUtf8(source, exact, onReplacement = { lossless = false }) { bytes, start, length ->', utf8)
        self.assertIn('if (exact && !cached.lossless) throw UnequalUtf8()', utf8)
        self.assertIn('if (!compare.contentEquals(bytes)) throw UnequalUtf8()', utf8)
        self.assertIn('if (!java.util.Arrays.equals(raw, offset, offset + count, bytes, start, start + count))', utf8)
        self.assertIn('private val utf8Scratch = ByteArray(UTF8_CHUNK_CHARS)', utf8)
        self.assertIn('UTF8_CHUNK_CHARS = 4096', utf8)
        self.assertIn('Character.isHighSurrogate(char)', utf8)
        self.assertIn("Character.isSurrogate(char) -> if (exact) throw UnequalUtf8() else { onReplacement?.invoke(); byte('?'.code) }", utf8)
        self.assertIn("source[offset - 2] == '<'", utf8)
        self.assertNotIn('StringBuilder', utf8)
        self.assertNotIn('ByteArrayOutputStream', utf8)
        store = (APP / 'storage/SQLiteRuntimeStore.kt').read_text()
        self.assertRegex(store, r'RunCheckpointCodec\.encodeUtf8\(checkpoint, checkpointJsonWriter,\s*'
                         r'historyReceipts = messageDecodeReuse\.historyReceipts, projection = projection\)')
        self.assertIn('RunCheckpointCodec.encodeUtf8(result, checkpointJsonWriter, saved.owner)', store)
        self.assertNotIn('org.json.JSONObject(RunCheckpointCodec.encode(result))', store)

    def test_superseded_message_graph_is_released_before_decode_without_weakening_sql_proof(self):
        source = (APP / 'storage/CommitMessageDecodeReuse.kt').read_text()
        self.assertIn('if (entry.columns.messageId == columns.messageId)', source)
        self.assertIn('characters -= entry.columns.characterCount', source)
        cached = source.split('fun read(columns:', 1)[1]
        self.assertLess(cached.index('superseded.remove()'), cached.index('snapshot(decode()).also(validate)'))
        self.assertIn('it.columns == columns', source)
        self.assertIn('validate(hit.message)', source)
        self.assertIn('textReads.remember(columns)', source)
        regression = (ROOT / 'app/src/test/kotlin/app/daiyu/android/storage/CheckpointJsonWriterTest.kt').read_text()
        self.assertIn('fun everyUtf16CodeUnitAndPairMatchesThePlatformWithoutQuotingChunks', regression)
        self.assertIn('for (code in 0..0xffff)', regression)
        self.assertIn('@Config(sdk = [30, 35]', regression)

    def test_text_reader_reuses_the_first_chunk_and_keeps_strict_decoder(self):
        reader = (APP / 'storage/SQLiteText.kt').read_text()
        self.assertIn('SELECT length(CAST($column AS BLOB)),substr(CAST($column AS BLOB),1,$CHUNK_BYTES)', reader)
        self.assertIn('require(length in 0..maxBytes)', reader)
        self.assertIn('first.size.toLong() == minOf(length, CHUNK_BYTES.toLong())', reader)
        self.assertIn('private var consumed = 0L', reader)
        self.assertIn('private var part = first', reader)
        self.assertIn('part = load(consumed)', reader)
        self.assertIn('(consumed + 1).toString()', reader)
        single = reader.split('if (length <= CHUNK_BYTES) {', 1)[1].split('return chunkReader', 1)[0]
        self.assertIn('private const val MEASURE_FROM = 4096', reader)
        self.assertIn('if (length >= MEASURE_FROM) decodeSingleBlob(first, checkCancelled)', single)
        self.assertIn('if (bytes.size >= MEASURE_FROM)', reader)
        self.assertIn('utf16Savings(bytes, bytes.size, checkCancelled, signalAscii = true, input = input)', reader)
        self.assertIn('.decode(java.nio.ByteBuffer.wrap(first)).toString()', single)
        self.assertIn('checkCancelled()', single)
        bounded = reader.split('private fun decodeSingleBlob(', 1)[1].split('internal fun decodeChunks', 1)[0]
        self.assertEqual(1, bounded.count('ByteBuffer.wrap(bytes)'))
        self.assertIn('decoder.decode(input, output, end == bytes.size)', bounded)
        self.assertIn('onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)', bounded)
        self.assertIn('onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)', bounded)
        self.assertIn('CodingErrorAction.REPORT', reader)
        self.assertNotIn('getString(', reader)
        self.assertIn('java.io.InputStreamReader(source, decoder)', reader)
        self.assertIn('cancellationSignal?.throwIfCanceled()', reader)
        self.assertIn('checkCancelled()', reader)

    def test_actual_initial_query_is_bounded_and_preserves_raw_bytes(self):
        reader = (APP / 'storage/SQLiteText.kt').read_text()
        template = re.search(r'"(SELECT length\(CAST\(\$column AS BLOB\)\),substr\(CAST\(\$column AS BLOB\),1,\$CHUNK_BYTES\) FROM \$table WHERE \$key=\?)"', reader).group(1)
        self.assertIn('const val CHUNK_BYTES = 1024 * 1024', reader)
        chunk = 1024 * 1024
        sql = template.replace('$column', 'payload').replace('$table', 'messages').replace('$key', 'id').replace('$CHUNK_BYTES', str(chunk))
        with sqlite3.connect(':memory:') as db:
            self.addCleanup(db.close)
            db.execute('CREATE TABLE messages(id TEXT PRIMARY KEY, payload TEXT)')
            for text in [None, '', 'a', 'a' * 65535, 'a' * 65536, 'a' * 65537, 'a' * 65535 + '🙂\x00中' * 30000, 'a' * (chunk - 1) + '🙂\x00中' * 30000]:
                db.execute('DELETE FROM messages')
                db.execute('INSERT INTO messages VALUES(?,?)', ('m', text))
                length, first = db.execute(sql, ('m',)).fetchone()
                if text is None:
                    self.assertIsNone(length)
                    self.assertIsNone(first)
                else:
                    raw = text.encode('utf-8')
                    self.assertEqual(len(raw), length)
                    self.assertEqual(raw[:chunk], b'' if length == 0 else first)
                    self.assertLessEqual(len(first or b''), chunk)
            self.assertIsNone(db.execute(sql, ('missing',)).fetchone())
            db.execute("UPDATE messages SET payload=CAST(X'FF' AS TEXT) WHERE id='m'")
            self.assertEqual((1, b'\xff'), db.execute(sql, ('m',)).fetchone())


if __name__ == '__main__':
    unittest.main()
