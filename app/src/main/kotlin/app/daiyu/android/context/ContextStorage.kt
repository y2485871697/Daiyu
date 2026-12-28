package app.daiyu.android.context

import app.daiyu.android.storage.withVideoInputs
import app.daiyu.android.storage.MessageVideoBlockCodec
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import app.daiyu.android.domain.*
import app.daiyu.android.storage.MessageHistoryCodec
import app.daiyu.android.storage.MessageTimeCodec
import app.daiyu.android.storage.MessageImageReferenceCodec
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import java.security.DigestInputStream
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import java.security.MessageDigest

/** All services use the SAME helper connection; the owner may inject its transaction callback. */
class DatabaseTransactions(val database: () -> SQLiteDatabase) {
    /** Only for read-only display queries. A nested caller still owns its transaction. */
    internal fun <T> displaySnapshot(block: (SQLiteDatabase) -> T): T {
        val db = database()
        if (android.os.Build.VERSION.SDK_INT < 35 || db.inTransaction() || !db.isWriteAheadLoggingEnabled)
            return DatabaseTransactions { db }.run(block)
        db.beginTransactionReadOnly()
        try {
            val value = block(db)
            db.setTransactionSuccessful()
            return value
        } finally { db.endTransaction() }
    }

    fun <T> run(block: (SQLiteDatabase) -> T): T {
        val db = database()
        val probe = app.daiyu.android.diagnostics.ScrollTextTiming.replay != null && !db.inTransaction()
        db.beginTransaction()
        val held = if (probe) System.nanoTime() else 0L
        var timing: app.daiyu.android.diagnostics.CheckpointPressure.EventClock.TicketTimes? = null
        try {
            if (probe) app.daiyu.android.storage.RecentReadTiming.startService()
            val result = block(db)
            timing = RuntimeDiagnostics.checkpointPressure?.replayEvent?.get()?.closingTicket()
            db.setTransactionSuccessful()
            return result
        } finally {
            try { if (probe) app.daiyu.android.storage.RecentReadTiming.endService(db, held) }
            finally {
                // Numeric wall boundaries only. No observer call or I/O inside the transaction.
                timing?.endBegin = System.nanoTime()
                db.endTransaction()
                timing?.endDone = System.nanoTime()
            }
        }
    }
}

/** Per-conversation witness for both the originals and the effective summary selection. */
internal object CompressionHistoryRevision {
    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS compression_history_revision(conversation_id TEXT PRIMARY KEY, revision INTEGER NOT NULL)")
        for (table in listOf("messages", "context_archives")) for (change in listOf("INSERT", "UPDATE", "DELETE")) {
            val owners = when (change) {
                "INSERT" -> listOf("NEW")
                "DELETE" -> listOf("OLD")
                else -> listOf("OLD", "NEW")
            }
            val body = owners.joinToString(" ") { row ->
                // Summarization can archive tool payloads itself. Those rows do not affect replay selection.
                val isSummary = if (table == "context_archives") "$row.id NOT LIKE 'tool-prune-%'" else "1"
                val isHistory = if (table == "messages" && change == "UPDATE" && row == "NEW")
                    "OLD.conversation_id<>NEW.conversation_id" else isSummary
                "INSERT OR IGNORE INTO compression_history_revision SELECT $row.conversation_id,0 WHERE $isHistory; " +
                    "UPDATE compression_history_revision SET revision=revision+1 WHERE conversation_id=$row.conversation_id AND $isHistory;"
            }
            db.execSQL("CREATE TRIGGER IF NOT EXISTS compression_history_${table}_$change AFTER $change ON $table BEGIN $body END")
        }
    }

    fun read(db: SQLiteDatabase, id: app.daiyu.android.domain.ConversationId): Long {
        check(db.inTransaction())
        return db.rawQuery("SELECT revision FROM compression_history_revision WHERE conversation_id=?", arrayOf(id.value)).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }
    }
}

object ContextStorage {
    /** Call from ConversationDatabase onCreate and v3->v4 onUpgrade, inside helper migration. */
    fun installSchema(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS context_archives(id TEXT PRIMARY KEY,conversation_id TEXT NOT NULL,prefix_count INTEGER NOT NULL,revision TEXT NOT NULL,summary TEXT NOT NULL,blob_hash TEXT NOT NULL,created INTEGER NOT NULL,active INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS context_archive_owner ON context_archives(conversation_id,active)")
        db.execSQL("CREATE TABLE IF NOT EXISTS context_branches(conversation_id TEXT PRIMARY KEY,parent_id TEXT NOT NULL,through_message TEXT NOT NULL,parent_revision TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS context_usage(request_id TEXT PRIMARY KEY,run_id TEXT NOT NULL,branch_id TEXT NOT NULL,input_tokens INTEGER,output_tokens INTEGER,cached_tokens INTEGER,reasoning_tokens INTEGER)")
        db.execSQL("CREATE TABLE IF NOT EXISTS neutral_assets(id TEXT PRIMARY KEY,message_id TEXT,kind TEXT NOT NULL,mime TEXT NOT NULL,bytes INTEGER NOT NULL,blob_hash TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS neutral_config(name TEXT PRIMARY KEY,value TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS neutral_imports(id TEXT PRIMARY KEY,created INTEGER NOT NULL)")
    }
}

/** Content addressed immutable private files. Files precede DB references: crash leaves only harmless orphans. */
class PrivateBlobs(context: Context, private val voiceOwner: String? = null) {
    private val context = context.applicationContext
    internal fun forConversation(owner: String): PrivateBlobs =
        if (app.daiyu.android.storage.ConversationDatabase.isTemporaryVoice(owner)) PrivateBlobs(context, owner) else this
    internal val backupStagingParent: File = context.cacheDir
    private val root = (if (voiceOwner == null) File(context.filesDir, "neutral-context-blobs")
        else File(app.daiyu.android.voice.control.VoiceCallTempFiles.directory(context.cacheDir, voiceOwner), "context"))
        .apply { check(mkdirs() || isDirectory) }
    fun put(bytes: ByteArray): String {
        require(bytes.size.toLong() <= MAX_BLOB)
        val hash = digest(bytes); val target = file(hash)
        if (target.exists()) { check(matches(target, bytes)); return hash }
        val temporary = File.createTempFile("stage-", ".tmp", root)
        try {
            java.io.FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
            check(temporary.renameTo(target)) { "归档写入失败" }
            check(matches(target, bytes)); return hash
        } finally { temporary.delete() }
    }
    /** Changed legacy logical prefix. Write to a private, unreferenced stage;
     * neither a failed validation nor an interrupted write publishes a row. */
    internal fun putActionPrefix(messages: List<Message>, cut: Int): String {
        val temporary = File.createTempFile("stage-", ".tmp", root)
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            val count = java.io.FileOutputStream(temporary).use { file ->
                val output = java.security.DigestOutputStream(file, sha).buffered(64 * 1024)
                val total = ArchiveCodec.writeActionPrefix(messages, cut, output)
                output.flush()
                file.fd.sync()
                total
            }
            check(count in 1..MAX_BLOB && temporary.length() == count)
            val hash = sha.digest().toHexString()
            val target = file(hash)
            if (target.exists()) {
                check(target.isFile && target.length() == count)
                temporary.inputStream().use { left -> target.inputStream().use { right ->
                    val a = ByteArray(16384)
                    val b = ByteArray(a.size)
                    val other = java.io.DataInputStream(right)
                    while (true) {
                        val n = left.read(a)
                        if (n < 0) break
                        other.readFully(b, 0, n)
                        check(if (n == a.size) a.contentEquals(b) else (0 until n).all { a[it] == b[it] })
                    }
                    check(other.read() == -1)
                } }
            } else {
                check(temporary.renameTo(target)) { "归档写入失败" }
            }
            verifyOriginal(hash, count) {
                if (app.daiyu.android.storage.CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
            }
            return hash
        } finally { temporary.delete() }
    }

    // The target name already comes from the supplied bytes' digest. Compare the exact
    // file contents without allocating another blob-sized array (up to 96 MiB).
    private fun matches(target: File, expected: ByteArray): Boolean {
        if (!target.isFile || target.length() != expected.size.toLong()) return false
        return target.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var offset = 0
            while (offset < expected.size) {
                val count = input.read(buffer, 0, minOf(buffer.size, expected.size - offset))
                if (count <= 0) return@use false
                for (index in 0 until count) if (buffer[index] != expected[offset + index]) return@use false
                offset += count
            }
            input.read() == -1
        }
    }
    fun read(hash: String): ByteArray {
        val source = file(hash); require(source.isFile && source.length() <= MAX_BLOB) { "原文或附件缺档" }
        val bytes = source.readBytes(); require(digest(bytes) == hash) { "原文或附件损坏" }; return bytes
    }
    internal fun verifyOriginal(hash: String, expectedBytes: Long, checkCancelled: () -> Unit) {
        val source = file(hash)
        require(expectedBytes in 0..MAX_BLOB && source.isFile && source.length() == expectedBytes) { "原文或附件缺档" }
        val sha = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                checkCancelled()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= expectedBytes) { "原文或附件损坏" }
                sha.update(buffer, 0, count)
            }
            require(total == expectedBytes) { "原文或附件损坏" }
        }
        require(sha.digest().toHexString() == hash) { "原文或附件损坏" }
    }

    internal fun readArchive(hash: String, current: List<Message>): ArchiveCodec.Document {
        val source = file(hash)
        val size = source.length()
        require(source.isFile && size <= MAX_BLOB) { "原文或附件缺档" }
        return RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.ARCHIVE_READ, size = size) {
            val sha = MessageDigest.getInstance("SHA-256")
            val document = source.inputStream().use { input -> ArchiveCodec.readDocument(DigestInputStream(input, sha), current) }
            require(sha.digest().toHexString() == hash) { "原文或附件损坏" }
            document
        }
    }

    private fun file(hash: String): File {
        require(hash.matches(Regex("[0-9a-f]{64}"))); val f = File(root, hash)
        require(f.canonicalFile.parentFile == root.canonicalFile); return f
    }
    companion object {
        const val MAX_BLOB = 96L * 1024 * 1024
        fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .toHexString()
    }
}

/**
 * The archive is deliberately still a JSON array.  This is the format used by the
 * first archive implementation, and changing it when there are no history segments
 * would change ContextRevision (and invalidate every existing blob).
 *
 * A message which has history uses the optional `history_segments` member.  The
 * worker-owned MessageHistoryCodec is the only codec for that member: keeping the
 * validation there means that replay, import and archive paging all enforce the
 * same segment identity rules.
 */
object ArchiveCodec {
    private data class ArchiveIdentity(val conversation: String, val run: String, val message: String)

    /** Maximum input accepted before handing anything to the JSON parser. */
    // Archives are private blobs, not text backups: retain the established 64 MiB
    // blob ceiling so reopening an existing archive cannot become impossible.
    const val MAX_ARCHIVE_BYTES = PrivateBlobs.MAX_BLOB
    const val MAX_MESSAGES = 50_000
    const val MAX_BLOCKS = 10_000
    const val MAX_PROTOCOL_ITEMS = 10_000
    const val MAX_ID_LENGTH = 200
    const val MAX_FIELD_BYTES = 4L * 1024 * 1024

    /**
     * Keep this method byte-for-byte compatible with the legacy encoder when all
     * historySegments are empty.  In particular, do not emit an empty member.
     */
    fun encode(messages: List<Message>): ByteArray = archiveBytes(buildArray(messages))

    // The complete checkpoint enforces the same or a smaller byte ceiling before returning.
    internal fun checkpointArray(messages: List<Message>,
        historyReceipts: app.daiyu.android.storage.ScreenHistoryReceiptReuse? = null): JSONArray {
        val value = buildArray(messages, historyReceipts)
        return if (hasUnpairedSurrogate(value, historyReceipts))
            JSONArray(String(archiveBytes(value), Charsets.UTF_8)) else value
    }

    private fun archiveBytes(value: JSONArray): ByteArray =
        app.daiyu.android.storage.CheckpointJsonWriter(retainUtf8Fragments = false).writeJsonUtf8(value, MAX_ARCHIVE_BYTES.toInt())

    internal fun decodeCheckpointArray(value: JSONArray,
        measure: app.daiyu.android.storage.CheckpointJsonWriter = app.daiyu.android.storage.CheckpointJsonWriter()
    ): List<Message> {
        // Legacy checkpoints enforced canonical size separately for each message array.
        measure.measureUtf8(value, MAX_ARCHIVE_BYTES.toInt())
        return if (hasUnpairedSurrogate(value)) decode(archiveBytes(value)) else decodeArray(value)
    }

    private fun buildArray(messages: List<Message>,
        historyReceipts: app.daiyu.android.storage.ScreenHistoryReceiptReuse? = null): JSONArray {
        require(messages.size <= MAX_MESSAGES) { "归档消息数量超限" }
        MessageHistory.validate(messages)
        val value = JSONArray()
        val identities = HashSet<ArchiveIdentity>()
        messages.forEach { message -> value.put(archiveItem(message, identities, historyReceipts)) }
        return value
    }

    private fun archiveItem(message: Message, identities: MutableSet<ArchiveIdentity>,
        historyReceipts: app.daiyu.android.storage.ScreenHistoryReceiptReuse?): JSONObject {
        validateMessage(message, identities)
        val item = JSONObject().put("id", message.id.value).put("conversation", message.conversationId.value)
            .put("run", message.runId.value).put("role", message.role).put("status", message.status.name)
            .put("error", message.error ?: JSONObject.NULL).put("protocol", JSONArray(message.protocolItems))
            .put("blocks", blocks(message.blocks))
        if (message.historySegments.isNotEmpty()) {
            // Validate before writing so a bad segment can never become a blob
            // which only fails much later during a branch or a replay.
            MessageHistoryCodec.validate(message, historyReceipts)
            item.put("history_segments", MessageHistoryCodec.encode(message.historySegments, historyReceipts))
        }
        MessageTimeCodec.write(item, message.createdAt)
        return item
    }

    // A single traversal often sees the same immutable long answer as the
    // owner and its segment. Only memoize a successful scan, by reference.
    // Never share the memo across documents or use length/hash as evidence.
    private fun hasUnpairedSurrogate(value: Any?,
        receipts: app.daiyu.android.storage.ScreenHistoryReceiptReuse? = null): Boolean {
        var valid: String? = null
        fun malformed(text: String): Boolean {
            if (text === valid) return false
            var index = receipts?.checkedUnits(text) ?: 0
            while (index < text.length) {
                val char = text[index++]
                if (Character.isHighSurrogate(char)) {
                    if (index == text.length || !Character.isLowSurrogate(text[index])) return true
                    index++
                } else if (Character.isLowSurrogate(char)) return true
            }
            if (text.length >= 65536) valid = text
            return false
        }
        fun scan(node: Any?): Boolean = when (node) {
            is String -> malformed(node)
            is JSONArray -> (0 until node.length()).any { scan(node.get(it)) }
            is JSONObject -> node.keys().asSequence().any { malformed(it) || scan(node.get(it)) }
            else -> false
        }
        return scan(value)
    }

    fun blocks(values: List<MessageBlock>): JSONArray {
        require(values.size <= MAX_BLOCKS) { "消息块数量超限" }
        return JSONArray().apply { values.forEach { b -> put(when (b) {
            is MessageBlock.Text -> JSONObject().put("type", "text").put("item", b.itemId).put("text", b.text)
            is MessageBlock.Video -> MessageVideoBlockCodec.encodeBlock(b)
            is MessageBlock.Image -> MessageImageReferenceCodec.encodeBlock(b)
            is MessageBlock.Tool -> JSONObject().put("type", "tool").put("id", b.invocation.id.value)
                .put("name", b.invocation.name).put("arguments", b.invocation.arguments).put("result", b.result ?: JSONObject.NULL)
        }) } }
    }

    data class Document(val messages: List<Message>, val logicalPrefixCount: Int? = null,
        val videoSidecars: Map<String, String> = emptyMap()) {
        fun inlineMessages(): List<Message> {
            if (videoSidecars.isEmpty()) return messages
            val byId = messages.associateBy { it.id.value }
            val inputs = videoSidecars.flatMap { (id, data) ->
                app.daiyu.android.storage.MessageVideoInputCodec.decode(byId.getValue(id), data)
            }.distinctBy { it.owner }
            return messages.map { it.withVideoInputs(inputs) }
        }
    }

    /** Physical evidence stays intact; only the envelope records an intra-owner logical cut. */
    fun encodeDocument(messages: List<Message>, logicalPrefixCount: Int,
        videoSidecars: Map<String, String> = emptyMap(), maxBytes: Int = MAX_ARCHIVE_BYTES.toInt()): ByteArray {
        require(maxBytes in 1..MAX_ARCHIVE_BYTES.toInt())
        val expanded = MessageHistory.expand(messages)
        require(logicalPrefixCount in 1..expanded.size)
        validateVideoSidecars(messages, videoSidecars)
        val root = envelope(logicalPrefixCount, checkpointArray(messages), videoSidecars)
        return app.daiyu.android.storage.CheckpointJsonWriter(retainUtf8Fragments = false).writeJsonUtf8(root, maxBytes)
    }

    private fun envelope(cut: Int, rows: JSONArray, videos: Map<String, String>): JSONObject {
        val root = JSONObject().put("format", "daiyu-context-archive").put("version", if (videos.isEmpty()) 2 else 3)
            .put("logical_prefix_count", cut).put("messages", rows)
        if (videos.isNotEmpty()) root.put("video_sidecars", JSONObject(videos))
        return root
    }

    /** Exactly the v2 document used for an action rewrite, never a checkpoint
     * or an export with sidecars. Do not retain earlier owners' JSON trees. */
    internal fun writeActionPrefix(messages: List<Message>, cut: Int, output: java.io.OutputStream,
        maxBytes: Int = MAX_ARCHIVE_BYTES.toInt()): Long {
        require(maxBytes in 1..MAX_ARCHIVE_BYTES.toInt() && messages.size <= MAX_MESSAGES)
        require(cut in 1..MessageHistory.expand(messages).size)
        validateVideoSidecars(messages, emptyMap())
        MessageHistory.validate(messages)
        val identities = HashSet<ArchiveIdentity>()
        val writer = app.daiyu.android.storage.CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        var total = 0L
        fun charge(n: Int) {
            total += n
            require(total <= maxBytes) { "归档超过大小上限" }
        }
        fun part(value: Any) = writer.emitArchivePart(value) { bytes, start, length ->
            charge(length)
            output.write(bytes, start, length)
        }
        fun token(c: Char) { charge(1); output.write(c.code) }
        fun row(message: Message) {
            if (app.daiyu.android.storage.CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
            val item = archiveItem(message, identities, null)
            // Preserve the checkpointArray UTF-8 round trip for malformed strings,
            // limited to this owner. Identity validation remains document-wide.
            if (hasUnpairedSurrogate(item)) {
                part(JSONArray(String(archiveBytes(JSONArray().put(item)), Charsets.UTF_8)).getJSONObject(0))
            } else part(item)
        }
        val root = envelope(cut, JSONArray(), emptyMap())
        token('{')
        var first = true
        for (key in root.keys()) {
            if (!first) token(',')
            first = false
            part(key)
            token(':')
            if (key == "messages") {
                token('[')
                messages.forEachIndexed { index, message ->
                    if (index != 0) token(',')
                    row(message)
                }
                token(']')
            } else part(root.get(key))
        }
        token('}')
        return total
    }

    /** Array facade is retained for paging, backup manifests and branch integrity checks. */
    fun decode(bytes: ByteArray): List<Message> = decodeDocument(bytes).messages

    fun decodeDocument(bytes: ByteArray): Document {
        require(bytes.size.toLong() <= MAX_ARCHIVE_BYTES) { "归档超过大小上限" }
        return readDocument(ByteArrayInputStream(bytes), emptyList())
    }

    /** Stream one physical row at a time; do not retain a second copy of unchanged history. */
    internal fun readDocument(source: InputStream, current: List<Message>): Document {
        val bounded = object : FilterInputStream(source) {
            private var count = 0L
            private fun account(bytes: Int) {
                if (bytes > 0) count += bytes
                require(count <= MAX_ARCHIVE_BYTES) { "归档超过大小上限" }
            }
            override fun read(): Int = super.read().also { if (it != -1) account(1) }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                super.read(bytes, offset, length).also(::account)
        }
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            JsonReader(InputStreamReader(bounded, decoder)).use { readDocumentRows(it, current) }
        } catch (failure: java.io.IOException) {
            throw IllegalArgumentException("归档 JSON 或 UTF-8 内容无法读取", failure)
        }
    }

    private fun readDocumentRows(reader: JsonReader, current: List<Message>): Document {
        reader.strictness = Strictness.STRICT
        fun readRows(): List<Message> {
            val identities = HashSet<ArchiveIdentity>()
            reader.beginArray()
            val rows = buildList {
                while (reader.hasNext()) {
                    if (app.daiyu.android.storage.CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
                    require(size < MAX_MESSAGES) { "归档消息数量超限" }
                    val decoded = decodeMessage(readJsonValue(reader, 0, MAX_MESSAGES) as? JSONObject ?: error("归档消息格式无效"), identities)
                    add(current.getOrNull(size)?.takeIf { it == decoded } ?: decoded)
                }
            }
            reader.endArray()
            MessageHistory.validate(rows)
            return rows
        }
        val document = if (reader.peek() == JsonToken.BEGIN_ARRAY) Document(readRows()) else {
            val header = JSONObject()
            var messages: List<Message>? = null
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                require(!header.has(name) && name in ENVELOPE_FIELDS) { "归档字段重复或未知" }
                if (name == "messages") {
                    messages = readRows()
                    header.put(name, true)
                } else header.put(name, readJsonValue(reader, 0, MAX_MESSAGES))
            }
            reader.endObject()
            decodeEnvelope(header, checkNotNull(messages))
        }
        require(reader.peek() == JsonToken.END_DOCUMENT) { "归档须为完整JSON" }
        return document
    }

    private val ENVELOPE_FIELDS = setOf("format", "version", "logical_prefix_count", "messages", "video_sidecars")

    private fun decodeEnvelope(parsed: JSONObject, messages: List<Message>): Document {
        val version = parsed.configurationLong("version")
        require(version == 2L || version == 3L)
        parsed.requireFields(setOf("format", "version", "logical_prefix_count", "messages") +
            if (version == 3L) setOf("video_sidecars") else emptySet())
        require(parsed.get("format") == "daiyu-context-archive")
        val cut = parsed.configurationInt("logical_prefix_count")
        require(cut in 1..MessageHistory.expand(messages).size) { "归档逻辑截点无效" }
        val videos = if (version == 3L) parsed.getJSONObject("video_sidecars").let { value ->
            value.keys().asSequence().associateWith { key -> value.get(key).also { require(it is String) } as String }
        } else emptyMap()
        validateVideoSidecars(messages, videos)
        return Document(messages, cut, videos)
    }

    private fun validateVideoSidecars(messages: List<Message>, videos: Map<String, String>) {
        videos.forEach { (id, encoded) ->
            val row = messages.single { it.id.value == id }
            val inputs = app.daiyu.android.storage.MessageVideoInputCodec.decode(row, encoded)
            require(inputs.isNotEmpty() && app.daiyu.android.storage.MessageVideoInputCodec.encode(row, inputs) == encoded) {
                "归档视频元数据不一致"
            }
        }
    }

    private fun decodeArray(array: JSONArray): List<Message> {
        require(array.length() <= MAX_MESSAGES) { "归档消息数量超限" }
        val identities = HashSet<ArchiveIdentity>()
        return (0 until array.length()).map { decodeMessage(array.getJSONObject(it), identities) }
            .also(MessageHistory::validate)
    }

    private fun decodeMessage(m: JSONObject, identities: MutableSet<ArchiveIdentity>): Message {
        val keys = m.keys().asSequence().toSet() - MessageTimeCodec.FIELD
        val createdAt = MessageTimeCodec.read(m)
        require(keys == LEGACY_KEYS || keys == HISTORY_KEYS) { "归档字段不完整或含未知字段" }
        val id = identity(m, "id"); val conversation = identity(m, "conversation")
        val run = identity(m, "run"); val role = stringField(m, "role")
        require(role == "user" || role == "assistant") { "消息归属角色非法" }
        require(identities.add(ArchiveIdentity(conversation, run, id))) { "归档包含重复消息身份" }
        val encodedBlocks = m.getJSONArray("blocks")
        val decodedBlocks = decodeBlocks(encodedBlocks, role)
        val protocol = decodeProtocol(m.getJSONArray("protocol"))
        val status = try { RunStatus.valueOf(stringField(m, "status")) }
            catch (_: Exception) { error("归档状态非法") }
        val errorText = if (m.isNull("error")) null else stringField(m, "error")
        checkSize(errorText, "error")
        val segments = if (m.has("history_segments")) {
            val encoded = m.getJSONArray("history_segments")
            require(encoded.length() > 0) { "空历史应使用旧字段形状" }
            val decoded = MessageHistoryCodec.decode(encoded)
            // The segment codec validates segment shape and identities.  Validate
            // the complete owning message as well, rather than trusting JSON IDs.
            val message = Message(MessageId(id), ConversationId(conversation), RunId(run), role,
                decodedBlocks, status, errorText, protocol, decoded, createdAt = createdAt)
            if (decoded.isNotEmpty()) MessageHistoryCodec.validate(message)
            decoded
        } else emptyList()
        return Message(MessageId(id), ConversationId(conversation), RunId(run), role, decodedBlocks,
            status, errorText, protocol, segments, createdAt = createdAt).also {
            // A reference is not its own authority: check the enclosing row and
            // each segment's real message identity, including legacy-shaped rows.
            MessageImages.validate(it)
        }
    }

    fun decodeBlocks(blocks: JSONArray): List<MessageBlock> = decodeBlocks(blocks, null)

    private fun decodeBlocks(blocks: JSONArray, role: String?): List<MessageBlock> {
        require(blocks.length() <= MAX_BLOCKS) { "消息块数量超限" }
        val toolIds = HashSet<String>()
        return (0 until blocks.length()).map { j -> decodeBlock(blocks.getJSONObject(j), toolIds, role) }
    }

    // A streaming owner and a buffered archive share the exact same field and ID policy.
    internal fun decodeBlock(b: JSONObject, toolIds: MutableSet<String>, role: String? = null): MessageBlock {
        val type = stringField(b, "type")
        return when (type) {
            "video" -> MessageVideoBlockCodec.decodeBlock(b)
            "image" -> MessageImageReferenceCodec.decodeBlock(b)
            "text" -> {
                require(b.length() == 3 && b.has("item") && b.has("text")) { "文本块字段非法" }
                val item = stringField(b, "item"); val text = stringField(b, "text")
                checkIdentity(item, "item"); checkSize(text, "text")
                MessageBlock.Text(item, text)
            }
            "tool" -> {
                require(role == null || role == "assistant") { "用户消息不能包含工具调用" }
                require(b.length() == 5 && b.has("id") && b.has("name") &&
                    b.has("arguments") && b.has("result")) { "工具块字段非法" }
                val id = stringField(b, "id"); val name = stringField(b, "name"); val arguments = stringField(b, "arguments")
                checkIdentity(id, "tool id"); checkIdentity(name, "tool name"); checkSize(arguments, "arguments")
                require(toolIds.add(id)) { "归档包含重复工具身份" }
                val result = if (b.isNull("result")) null else stringField(b, "result").also { checkSize(it, "result") }
                MessageBlock.Tool(ToolInvocation(ToolCallId(id), name, arguments), result)
            }
            else -> error("未知原文块")
        }
    }

    private fun validateMessage(message: Message, identities: MutableSet<ArchiveIdentity>) {
        checkIdentity(message.id.value, "message id")
        require(identities.add(ArchiveIdentity(message.conversationId.value, message.runId.value, message.id.value))) { "归档包含重复消息身份" }
        checkIdentity(message.conversationId.value, "conversation")
        checkIdentity(message.runId.value, "run")
        require(message.role == "user" || message.role == "assistant") { "消息归属角色非法" }
        require(message.blocks.size <= MAX_BLOCKS) { "消息块数量超限" }
        // Shared policy checks enclosing owners, duplicate assets and aggregate limits.
        MessageImages.validate(message)
        val toolIds = HashSet<String>()
        message.blocks.forEach { block ->
            when (block) {
                is MessageBlock.Text -> { checkIdentity(block.itemId, "item"); checkSize(block.text, "text") }
                is MessageBlock.Video, is MessageBlock.Image -> Unit // Strict reference metadata is validated by core-domain.
                is MessageBlock.Tool -> {
                    require(message.role == "assistant") { "用户消息不能包含工具调用" }
                    checkIdentity(block.invocation.id.value, "tool id"); checkIdentity(block.invocation.name, "tool name")
                    require(toolIds.add(block.invocation.id.value)) { "归档包含重复工具身份" }
                    checkSize(block.invocation.arguments, "arguments"); block.result?.let { checkSize(it, "result") }
                }
            }
        }
        require(message.protocolItems.size <= MAX_PROTOCOL_ITEMS) { "协议项数量超限" }
        message.protocolItems.forEach { checkSize(it, "protocol") }
        message.error?.let { checkSize(it, "error") }
    }

    private fun decodeProtocol(protocol: JSONArray): List<String> {
        require(protocol.length() <= MAX_PROTOCOL_ITEMS) { "协议项数量超限" }
        return (0 until protocol.length()).map { i ->
            val item = protocol.get(i)
            require(item is String) { "协议项必须为文本" }
            checkSize(item, "protocol")
            item
        }
    }

    private fun identity(value: JSONObject, key: String): String = stringField(value, key).also { checkIdentity(it, key) }
    private fun stringField(value: JSONObject, key: String): String {
        val raw = value.get(key)
        return raw as? String ?: error("字段 $key 须为文本")
    }
    private fun checkIdentity(value: String, field: String) {
        require(value.isNotBlank() && value.length <= MAX_ID_LENGTH) { "$field 身份非法" }
    }
    private fun checkSize(value: String?, field: String) {
        // At most three UTF-8 bytes per UTF-16 unit, including surrogate replacement.
        // A pair consumes two units and four bytes. Above the sufficient bound measure exactly.
        if (value != null && value.length > MAX_FIELD_BYTES / 3) require(Utf8Payload.byteCount(value, Long.MAX_VALUE) <= MAX_FIELD_BYTES) { "$field 超过大小上限" }
    }
    /** Digest helper for callers which have a separately persisted blob hash. */
    fun digest(bytes: ByteArray): String = PrivateBlobs.digest(bytes)
    fun decode(bytes: ByteArray, expectedDigest: String): List<Message> {
        require(expectedDigest.matches(Regex("[0-9a-f]{64}"))) { "档案哈希非法" }
        require(digest(bytes) == expectedDigest) { "档案哈希不一致" }
        return decode(bytes)
    }

    private val LEGACY_KEYS = setOf("id", "conversation", "run", "role", "status", "error", "protocol", "blocks")
    private val HISTORY_KEYS = LEGACY_KEYS + "history_segments"
}
