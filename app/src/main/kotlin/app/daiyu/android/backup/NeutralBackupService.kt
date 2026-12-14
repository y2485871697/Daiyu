package app.daiyu.android.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.*
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.messagesEndpoint
import app.daiyu.android.domain.MessageImageReference
import app.daiyu.android.storage.MessageImageReferenceCodec
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.URI

data class BackupInventory(val conversations: Int, val messages: Int, val branches: Int,
    val archives: Int, val attachments: Int, val blobBytes: Long, val configEntries: Int,
    val excluded: List<String>, val requiresAuthorization: Boolean = true,
    val generationOutputs: Int = 0, val generationAttempts: Int = 0, val childTasks: Int = 0,
    val childCommands: Int = 0, val childRequests: Int = 0,
    val runtimeUsageCheckpoints: Int = 0, val runtimeUsageRequests: Int = 0,
    val staticGenerationOutputs: Int = 0)
data class ImportResult(val packageId: String, val inventory: BackupInventory, val alreadyImported: Boolean,
    val cleanupProblem: String? = null, val restoredMissing: Int? = null)

/** 在 schema3 文本备份上增加原件和配置的导入导出，文本部分复用原导入器。
 * 原件不可变；所有可见引用和配置随文本导入在同一 SQLite 事务中提交，源数据始终只读。
 * 提交前崩溃会保留旧状态，并可能留下未引用的原件文件。
 */
class NeutralBackupService(private val store: ConversationDatabase, private val blobs: PrivateBlobs,
    private val transactions: DatabaseTransactions = DatabaseTransactions { store.writableDatabase },
    private val imageAssets: BackupImageAssets? = null,
    private val videoIntegration: BackupVideoIntegration? = null,
    private val generationAssets: BackupGenerationAssets? = null) {
    constructor(context: Context, store: ConversationDatabase, imageAssets: BackupImageAssets?,
        videoIntegration: BackupVideoIntegration?, generationAssets: BackupGenerationAssets?) :
        this(store, PrivateBlobs(context), imageAssets = imageAssets, videoIntegration = videoIntegration,
            generationAssets = generationAssets)
    constructor(context: Context, store: ConversationDatabase, imageAssets: BackupImageAssets) :
        this(store, PrivateBlobs(context), imageAssets = imageAssets)
    constructor(context: Context, store: ConversationDatabase, imageAssets: BackupImageAssets?,
        videoIntegration: BackupVideoIntegration) :
        this(store, PrivateBlobs(context), imageAssets = imageAssets, videoIntegration = videoIntegration)
    constructor(context: Context) : this(ConversationDatabase(context), PrivateBlobs(context))
    constructor(context: Context, store: ConversationDatabase) : this(store, PrivateBlobs(context))

    private var delivery: BackupDeliveryFiles? = null
    internal fun withDeliveryFiles(files: BackupDeliveryFiles) = apply { delivery = files }
    private var staticAssets: app.daiyu.android.media.StaticGenerationAssets? = null
    internal fun withStaticAssets(assets: app.daiyu.android.media.StaticGenerationAssets) = apply { staticAssets = assets }
    internal fun staticGenerationOutputs(conversationId: ConversationId? = null) = transactions.run { db ->
        StaticGenerationCodec.read(db, conversationId?.value)
    }
    internal fun findStaticGeneration(identity: String) = transactions.run { db -> StaticGenerationCodec.find(db, identity) }
    internal fun staticGenerationOriginal(output: app.daiyu.android.storage.StaticGenerationOutput): ByteArray {
        check(!transactions.database().inTransaction()) { "静态原件不能在SQL事务内读取" }
        return requireNotNull(staticAssets) { "静态生成原件存储未接入；不能静默遗漏" }
            .openVerified(output, ::findStaticGeneration).use { it.readBytes() }
    }

    /** Explicit asset registration: no path supplied by caller ever becomes a filesystem path. */
    fun attach(id: String, messageId: String, mime: String, bytes: ByteArray) {
        identity(id); identity(messageId); require(mime.matches(Regex("[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+")))
        require(bytes.size.toLong() <= PrivateBlobs.MAX_BLOB)
        transactions.run { db ->
            db.rawQuery("SELECT id FROM messages WHERE id=?", arrayOf(messageId)).use { require(it.moveToFirst()) }
            val hash = blobs.put(bytes)
            db.insertOrThrow("neutral_assets", null, ContentValues().apply {
                put("id", id); put("message_id", messageId); put("kind", "attachment"); put("mime", mime)
                put("bytes", bytes.size); put("blob_hash", hash)
            })
        }
    }
    fun attachment(id: String): ByteArray = transactions.run { db ->
        db.rawQuery("SELECT blob_hash,bytes FROM neutral_assets WHERE id=?", arrayOf(id)).use { c ->
            require(c.moveToFirst()); blobs.read(c.getString(0)).also { require(it.size.toLong() == c.getLong(1)) }
        }
    }
    /** Allowlist projection. Unknown/secret keys are not serialized; only key names have fixed reasons. */
    fun setNonSecretConfiguration(settings: Map<String, Any?>): List<String> {
        val (safe, excluded) = projectConfiguration(settings)
        transactions.run { db ->
            db.delete("neutral_config", null, null)
            safe.keys().forEach { key ->
                db.insertOrThrow("neutral_config", null, ContentValues().apply { put("name", key); put("value", safe.get(key).toString()) })
            }
        }
        return excluded.distinct()
    }
    private fun projectConfiguration(settings: Map<String, Any?>): Pair<JSONObject, List<String>> {
        val safe = JSONObject(); val excluded = mutableListOf<String>()
        settings.forEach { (key, value) ->
            // HTTP approval is device- and provider-local. Do not export an unusable restore target.
            if (key == "endpoint" && value is String && value.startsWith("http://", true))
                excluded.add("HTTP 服务地址及明文授权不随备份迁移")
            else if (key in CONFIG_KEYS) { require(value is String || value is Boolean); safe.put(key, value) }
            else excluded.add("非白名单配置已剔除（可能含凭据）")
        }
        validateConfig(safe)
        return safe to excluded.distinct()
    }
    /** Reads model preferences without decrypting keys or touching keystore. */
    fun captureNonSecretConfiguration(context: Context): List<String> =
        setNonSecretConfiguration(context.getSharedPreferences("model-settings", Context.MODE_PRIVATE).all)
    fun importedConfiguration(): JSONObject = transactions.run { db -> readConfig(db) }

    fun exportPackage(configuration: Map<String, Any?>? = null): String = exportPackage(configuration, null)
    /** A conversation package excludes global drafts/configuration and never follows parent provenance. */
    fun exportConversation(conversationId: ConversationId): String = exportPackage(emptyMap(), conversationId)
    fun exportConversations(conversationIds: Collection<ConversationId>): String =
        prepareConversationsExport(conversationIds).use { it.file.readText(Charsets.UTF_8) }
    private data class ExportCapture(val text: String, val tables: JSONObject, val config: JSONObject,
        val generation: JSONObject, val children: JSONObject, val runtime: JSONObject, val statistics: JSONObject,
        val static: List<app.daiyu.android.storage.StaticGenerationOutput>, val historical: Set<String>) {
        fun signature() = listOf(text, tables.toString(), config.toString(), generation.toString(), children.toString(),
            runtime.toString(), statistics.toString(), StaticGenerationCodec.encodeSection(static).toString(), historical.sorted().toString())
    }
    private fun captureExport(configuration: Map<String, Any?>?, conversationId: ConversationId?): ExportCapture =
        transactions.run { db -> captureExport(db, configuration, conversationId) }
    private fun captureExport(db: SQLiteDatabase, configuration: Map<String, Any?>?, conversationId: ConversationId?): ExportCapture {
        val text = videoIntegration?.exportText?.invoke(db, conversationId)
            ?: if (conversationId == null) store.exportBackup() else store.exportConversationBackup(conversationId)
        val history = store.preflightBackup(text)
        val anchors = app.daiyu.android.timeline.TimelineAnchor.keys(history)
        val tables = JSONObject()
        columnsFor(8).forEach { (table, columns) -> tables.put(table,
            if (table == "context_usage") BackupUsageCodec.export(db, conversationId?.value)
            else readTable(db, table, columns, conversationId).let { rows ->
                if (table != "chat_timeline_events") rows else JSONArray().apply {
                    repeat(rows.length()) { index ->
                        val row = rows.getJSONObject(index)
                        val entry = app.daiyu.android.timeline.ChatTimelineStore.decode(string(row, "id"), integer(row, "created"), JSONObject(string(row, "payload")))
                        if (entry.anchor.listKey in anchors) put(row)
                    }
                }
            }) }
        val config = if (configuration == null) readConfig(db) else projectConfiguration(configuration).first
        validateConfig(config)
        return ExportCapture(text, tables, config, BackupGenerationCodec.export(db, conversationId?.value),
            BackupChildTaskCodec.export(db, conversationId?.value), BackupRuntimeUsageCodec.export(db, conversationId?.value),
            BackupStatisticsCodec.export(db, conversationId?.value),
            StaticGenerationCodec.read(db, conversationId?.value),
            BackupHistoryRows.history(db, "generation_output", conversationId?.value).keys.toSet())
    }
    private fun captureSelectedExport(configuration: Map<String, Any?>?, conversationId: ConversationId?,
        conversationIds: List<ConversationId>?): ExportCapture {
        if (conversationIds == null) return captureExport(configuration, conversationId)
        return transactions.run { db ->
            var textBytes = 0L
            val budget = BackupConversationMerge.Budget()
            val captures = conversationIds.map { id ->
                captureExport(db, emptyMap(), id).also {
                    textBytes += Utf8Payload.byteCount(it.text, 32L * 1024 * 1024)
                    require(textBytes <= 32L * 1024 * 1024) { "备份超过32MiB上限" }
                    if (conversationIds.size > 1) {
                        budget.include("tables", it.tables, MAX_PACKAGE)
                        budget.include("generation", it.generation)
                        budget.include("children", it.children)
                        budget.include("runtime", it.runtime, sectionLimit = BackupHistoryRows.MAX_METADATA_BYTES.toLong())
                        budget.include("statistics", it.statistics)
                        budget.include("static", StaticGenerationCodec.encodeSection(it.static))
                    }
                }
            }
            if (captures.size == 1) captures.single() else ExportCapture(
                BackupConversationMerge.text(captures.map { it.text }),
                BackupConversationMerge.sections(captures.map { it.tables }), JSONObject(),
                BackupConversationMerge.sections(captures.map { it.generation }),
                BackupConversationMerge.sections(captures.map { it.children }),
                BackupConversationMerge.sections(captures.map { it.runtime }),
                BackupConversationMerge.sections(captures.map { it.statistics }),
                captures.flatMap { it.static }, captures.flatMap { it.historical }.toSet(),
            )
        }
    }
    private fun validateSelectedMetadata(capture: ExportCapture) {
        store.preflightBackup(capture.text)
        val data = objectOf(objectOf(capture.text).getString("payload"))
        val messages = data.getJSONArray("messages")
        val owners = uniqueIds(data.getJSONArray("conversations"), "id")
        columnsFor(8).forEach { (table, columns) ->
            val rows = capture.tables.getJSONArray(table)
            require(rows.length() <= BackupHistoryRows.MAX_ROWS)
            uniqueIds(rows, columns.first())
        }
        BackupUsageCodec.validate(capture.tables.getJSONArray("context_usage"), 8L, owners, messages)
        BackupGenerationCodec.validate(capture.generation, messages)
        BackupChildTaskCodec.validate(capture.children, messages)
        BackupRuntimeUsageCodec.validate(capture.runtime, owners, messages)
        BackupStatisticsCodec.validate(capture.statistics, owners)
        StaticGenerationCodec.decodeSection(StaticGenerationCodec.encodeSection(capture.static), messages)
        BackupVideoManifest.decode(null, messages)
    }
    private fun exportPackage(configuration: Map<String, Any?>?, conversationId: ConversationId?): String =
        prepareExport(configuration, conversationId).use { it.file.readText(Charsets.UTF_8) }

    internal class PreparedExport internal constructor(private val spool: BackupPackageSpool, internal val file: java.io.File, val omittedDeliveries: Int = 0) : java.io.Closeable {
        fun writeTo(target: java.io.OutputStream, progress: (Long) -> Unit = {}) {
            file.inputStream().use { input ->
                val buffer = ByteArray(65536); var total = 0L
                while (true) {
                    val count = input.read(buffer); if (count < 0) break
                    check(count > 0); target.write(buffer, 0, count); total += count; progress(total)
                }
            }
        }
        override fun close() = spool.close()
    }
    internal fun prepareConversationsExport(conversationIds: Collection<ConversationId>, portable: Boolean = false,
        onStage: (String) -> Unit = {}): PreparedExport {
        val targets = conversationIds.distinct().sortedBy { it.value }
        require(targets.isNotEmpty() && targets.size <= 2000) { "请选择1至2000个会话" }
        val spool = BackupPackageSpool(blobs.backupStagingParent)
        try { return prepareExport(emptyMap(), null, spool, onStage, targets, portable) }
        catch (failure: Throwable) {
            try { spool.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
    internal fun prepareExport(configuration: Map<String, Any?>? = null, conversationId: ConversationId? = null,
        portable: Boolean = false, onStage: (String) -> Unit = {}): PreparedExport {
        val spool = BackupPackageSpool(blobs.backupStagingParent)
        try { return prepareExport(if (conversationId == null) configuration else emptyMap(), conversationId, spool, onStage, portable = portable) }
        catch (failure: Throwable) {
            try { spool.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
    private fun prepareExport(configuration: Map<String, Any?>?, conversationId: ConversationId?, spool: BackupPackageSpool,
        onStage: (String) -> Unit, conversationIds: List<ConversationId>? = null, portable: Boolean = false): PreparedExport {
        onStage("正在准备聊天记录")
        check(!transactions.database().inTransaction()) { "完整备份原件读取不能在外层SQL事务内" }
        val capture = captureSelectedExport(configuration, conversationId, conversationIds)
        if (conversationIds != null && conversationIds.size > 1) validateSelectedMetadata(capture)
        // T1 is fully released before any original reader/fence is acquired.
        val text = capture.text; val tables = capture.tables; val config = capture.config
        if (capture.static.isNotEmpty()) requireNotNull(staticAssets) { "静态原件存储未接入；不能声明完整导出" }
        val hashes = mutableSetOf<String>()
        val archives = tables.getJSONArray("context_archives"); val assets = tables.getJSONArray("neutral_assets")
        val baseVersion = if ((0 until archives.length()).any {
            SummaryReference.from(archives.getJSONObject(it).getString("blob_hash")) != null
        }) 9L else 8L
        repeat(archives.length()) {
            val locator = archives.getJSONObject(it).getString("blob_hash")
            if (SummaryReference.from(locator) == null) hashes.add(locator)
        }
        repeat(assets.length()) { hashes.add(assets.getJSONObject(it).getString("blob_hash")) }
        onStage("正在核验附件和原件")
        val originals = spool.bytes
        fun include(hash: String, bytes: ByteArray) = spool.include(hash, bytes)
        hashes.sorted().forEach { hash -> include(hash, blobs.read(hash)) }
        val references = BackupImageManifest.References()
        val textData = objectOf(objectOf(text).getString("payload"))
        references.addRows(textData.getJSONArray("messages"))
        val generationHistory = capture.generation
        val generation = BackupGenerationCodec.validate(generationHistory, textData.getJSONArray("messages"))
        val childHistory = capture.children
        BackupChildTaskCodec.validate(childHistory, textData.getJSONArray("messages"))
        capture.static.forEach { StaticGenerationCodec.validateDestination(it, textData.getJSONArray("messages")) }
        val historicalGeneration = capture.historical
        val conversations = textData.getJSONArray("conversations")
        val conversationOwners = (0 until conversations.length()).map { conversations.getJSONObject(it).getString("id") }.toSet()
        repeat(archives.length()) {
            val row = archives.getJSONObject(it)
            require(string(row, "conversation_id") in conversationOwners)
            val locator = row.getString("blob_hash")
            // Reference originals are already in the text backup; validate them in validatePayload.
            if (SummaryReference.from(locator) != null) return@repeat
            val archived = ArchiveCodec.decode(originals.getValue(locator))
            // The archive table's persisted owner is authority, not the blob's own claims.
            require(archived.all { it.conversationId.value == string(row, "conversation_id") })
            require(archived.size.toLong() == integer(row, "prefix_count") && ContextRevision.digest(archived) == string(row, "revision"))
            references.addArchive(archived)
        }
        val images = references.all()
        // Check the metadata bound before opening any original image.
        val manifest = BackupImageManifest.encode(images)
        val videos = BackupVideoManifest.decode(null, textData.getJSONArray("messages"))
        // Reserve the deduplicated package byte budget BEFORE opening video originals.
        val sizes = originals.keys.associateWith { spool.original(it).length() }.toMutableMap()
        fun reserve(hash: String, bytes: Long) {
            val previous = sizes.put(hash, bytes)
            require(previous == null || previous == bytes)
        }
        images.forEach { reserve(it.sha256, it.bytes.toLong()) }
        videos.references.forEach { reserve(it.sha256, it.bytes) }
        generation.references.forEach { reserve(it.sha256, it.bytes) }
        capture.static.forEach { reserve(it.source.sha256, it.source.bytes) }
        require(sizes.values.all { it in 0..PortableBackupZip.MAX_ORIGINAL } &&
            sizes.values.sum() <= (if (portable) MAX_BYTES else 64L * 1024 * 1024)) { "backup_original_limit" }
        if (images.isNotEmpty()) {
            val access = requireNotNull(imageAssets) { "消息原图存储未接入；不能导出仅含引用的备份" }
            images.forEach { reference ->
                val asset = MessageImageReferenceCodec.toAsset(reference)
                val bytes = access.read(asset.owner, asset)
                BackupImageManifest.verify(reference, bytes)
                include(reference.sha256, bytes)
            }
        }
        videos.references.forEach { reference ->
            val bytes = requireNotNull(videoIntegration).assets.read(reference.owner, reference)
            BackupVideoManifest.verify(reference, bytes)
            include(reference.sha256, bytes)
        }
        generation.outputs.forEach { row ->
            val reference = BackupGenerationCodec.reference(row)
            val bytes = if (BackupGenerationCodec.key(row) in historicalGeneration) historicalGenerationOriginal(HistoricalGenerationOutput(reference))
                else requireNotNull(generationAssets) { "生成原资产存储未接入；不能静默遗漏" }.read(reference)
            BackupGenerationCodec.verify(reference, bytes)
            include(reference.sha256, bytes)
        }
        capture.static.forEach { include(it.source.sha256, staticGenerationOriginal(it)) }
        val messageRows = textData.getJSONArray("messages")
        val deliveries = if (portable) delivery?.collectStaged(messageRows, spool::includeFile) else null
        val omitted = if (deliveries == null) 0 else BackupDeliveryManifest.sources(messageRows)
            .sumOf { message -> message.calls.sumOf { it.files.size } } - deliveries.length()
        val archiveVersion = if (deliveries != null && deliveries.length() > 0) 10L else baseVersion
        // Full scalar collection CAS, including insert/delete and inert runtime v4 observations.
        onStage("正在核对备份快照")
        check(captureSelectedExport(configuration, conversationId, conversationIds).signature() == capture.signature()) { "备份来源已变化" }
        val contents = JSONArray()
        originals.keys.sorted().forEach { hash -> contents.put(JSONObject().put("sha256", hash)
            .put("bytes", spool.original(hash).length())) }
        val payload = JSONObject().put("text_backup", text).put("tables", tables).put("config", config)
            .put("blobs", contents).put("excluded", JSONArray(listOf("凭据、授权令牌和密钥材料不导出", "生成授权结果及供应商地址不导出；恢复只读历史，不恢复执行许可")))
            .put("generation_history", generationHistory).put("child_task_history", childHistory)
            .put("runtime_usage_history", capture.runtime).put("statistics", capture.statistics)
            .put("static_generation_history", StaticGenerationCodec.encodeSection(capture.static))
        if (archiveVersion == 10L) payload.put(BackupDeliveryFiles.FIELD, checkNotNull(deliveries))
        if (images.isNotEmpty()) payload.put("message_images", manifest)
        val inventory = inventory(payload)
        payload.put("inventory", inventoryJson(inventory))
        validatePayload(archiveVersion, "export-validation", payload, spool)
        onStage("正在生成备份文件")
        return PreparedExport(spool, spool.write(archiveVersion, payload, portable), omitted)
    }
    fun preflight(text: String): BackupInventory {
        Utf8Payload.byteCount(text, MAX_PACKAGE)
        return BackupPackageSpool(blobs.backupStagingParent).use { spool ->
            val envelope = spool.read(java.io.StringReader(text))
            validatePayload(envelope.version, envelope.id, envelope.payload, spool).inventory
        }
    }
    fun preflight(source: InputStream): BackupInventory = BackupPackageSpool(blobs.backupStagingParent).use { spool ->
        val envelope = spool.read(source)
        validatePayload(envelope.version, envelope.id, envelope.payload, spool).inventory
    }
    fun importPackage(source: InputStream): ImportResult = withImportSpool { spool ->
        val envelope = spool.read(source)
        importParsed(validatePayload(envelope.version, envelope.id, envelope.payload, spool))
    }
    internal fun importPackageFrom(open: () -> InputStream): ImportResult =
        importPackageFrom(open, onStage = {})

    internal fun importPackageFrom(open: () -> InputStream, onStage: (String) -> Unit): ImportResult = withImportSpool { spool ->
        val parsed = open().use { source ->
            onStage("正在解析备份包")
            val envelope = spool.read(source)
            onStage("正在校验备份内容")
            validatePayload(envelope.version, envelope.id, envelope.payload, spool)
        }
        importParsed(parsed, onStage)
    }
    fun importPackage(text: String): ImportResult {
        Utf8Payload.byteCount(text, MAX_PACKAGE)
        return withImportSpool { spool ->
            val envelope = spool.read(java.io.StringReader(text))
            importParsed(validatePayload(envelope.version, envelope.id, envelope.payload, spool))
        }
    }
    private fun withImportSpool(work: (BackupPackageSpool) -> ImportResult): ImportResult {
        val spool = BackupPackageSpool(blobs.backupStagingParent)
        val result = try { work(spool) } catch (failure: Throwable) {
            try { spool.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
        return try { spool.close(); result } catch (_: Exception) {
            // The import already committed. Preserve its result so the host refreshes committed data.
            result.copy(cleanupProblem = "导入已确认，但私有暂存文件清理未完成")
        }
    }
    private fun importParsed(parsed: Parsed, onStage: (String) -> Unit = {}): ImportResult {
        onStage("正在检查目标状态")
        val access = if (parsed.images.isEmpty()) null else requireNotNull(imageAssets) { "消息原图存储未接入；不能恢复图片引用" }
        val video = if (parsed.videos.references.isEmpty()) null else requireNotNull(videoIntegration) { "原视频存储未接入；不能恢复视频引用" }
        val db = transactions.database()
        check(!db.inTransaction()) { "完整备份原件阶段不能在外层SQL事务内" }
        val textBackup = parsed.payload.getString("text_backup")
        val importedConversations = uniqueIds(objectOf(objectOf(textBackup).getString("payload"))
            .getJSONArray("conversations"), "id")
        // A receipt records an import, not the current existence of its conversations. Only
        // that exact package can fill deleted owners; existing owners are always verified.
        fun snapshot(sql: SQLiteDatabase): Pair<Boolean, Set<String>> {
            val seen = sql.rawQuery("SELECT id FROM neutral_imports WHERE id=?", arrayOf(parsed.id)).use { it.moveToFirst() }
            val missing = if (!seen) importedConversations else importedConversations.filterTo(linkedSetOf()) { id ->
                !sql.rawQuery("SELECT 1 FROM conversations WHERE id=?", arrayOf(id)).use { it.moveToFirst() }
            }
            return seen to missing
        }
        val state = transactions.run { sql ->
            val frozen = snapshot(sql)
            if (!frozen.first || frozen.second.isNotEmpty()) {
                val config = parsed.payload.getJSONObject("config")
                config.keys().forEach { key ->
                    val current = sql.rawQuery("SELECT value FROM neutral_config WHERE name=?", arrayOf(key))
                        .use { if (it.moveToFirst()) it.getString(0) else null }
                    require(current == null || current == config.get(key).toString()) { "非秘密配置冲突，未覆盖当前账户" }
                }
            }
            frozen
        }
        val (seen, missing) = state
        val duplicateSnapshot = seen && missing.isEmpty()
        fun restoring(id: String) = !seen || id in missing
        val static = if (parsed.static.isEmpty()) null else requireNotNull(staticAssets) { "静态原件存储未接入；不能恢复仅含引用的备份" }
        val leases = mutableListOf<app.daiyu.android.media.StaticGenerationAssets.Lease>()
        var outcome = app.daiyu.android.media.StaticGenerationSettlement.UNKNOWN
        var pendingDelivery: app.daiyu.android.delivery.RestoredDeliveryFiles.Pending? = null
        var rollbackConfirmed = false
        var attempted = false
        var publicationUnknown = false
        try {
            // Original phase: no cursor, SQL transaction or controller monitor is retained.
            onStage(if (duplicateSnapshot) "正在核验已有原件" else "正在恢复并核验原件")
            if (duplicateSnapshot) {
                verifyPrivateContents(parsed)
                parsed.static.forEach { output ->
                    staticGenerationOriginal(output) // openVerified checks the stored digest and length.
                }
            } else {
                parsed.privateHashes.forEach { hash -> require(blobs.put(parsed.bytes.getValue(hash)) == hash) }
                parsed.deliveries?.let { manifest ->
                    pendingDelivery = checkNotNull(delivery).restore(manifest.forOwners(missing)) { hash ->
                        parsed.spool.original(hash).inputStream()
                    }
                }
                parsed.static.forEach { output ->
                    if (!restoring(output.destination.conversationId)) {
                        staticGenerationOriginal(output)
                        return@forEach
                    }
                    leases += static!!.prepare(output, app.daiyu.android.media.StaticGenerationOriginalReader { source ->
                        check(source == output.source); parsed.spool.original(source.sha256).inputStream()
                    })
                }
                leases.forEach { static!!.publish(it) }
            }
            parsed.images.groupBy { it.owner }.forEach { (_, references) ->
                val assets = references.map(MessageImageReferenceCodec::toAsset)
                val destination = requireNotNull(access)
                if (restoring(references.first().owner.conversationId)) destination.restore(assets.first().owner, assets, references.map { parsed.bytes.getValue(it.sha256) })
                references.zip(assets).forEach { (reference, asset) -> BackupImageManifest.verify(reference, destination.read(asset.owner, asset)) }
            }
            parsed.videos.references.groupBy { it.owner }.forEach { (owner, references) ->
                val destination = requireNotNull(video).assets
                if (restoring(owner.conversationId)) destination.restore(owner, references, references.map { parsed.bytes.getValue(it.sha256) })
                references.forEach { reference -> BackupVideoManifest.verify(reference, destination.read(owner, reference)) }
            }
            onStage(if (duplicateSnapshot) "正在复核已导入数据" else "正在写入导入数据")
            attempted = true; db.beginTransaction()
            var successful = false
            try {
            check(snapshot(db) == state) { "导入原件时目标会话或备份标识已变化" }
            val duplicate = duplicateSnapshot
            val statisticsReceipt = BackupStatisticsCodec.prepare(db, parsed.statistics, restoringConversations = missing)
            val result = run {
            if (duplicate) {
                store.verifyRestoredBackup(db, textBackup, parsed.videos.sidecars)
                verifyImportedTables(db, parsed.payload.getJSONObject("tables"), parsed.version, parsed.columns)
                verifyStaticRestored(db, parsed)
                BackupGenerationCodec.verifyRestored(db, parsed.generation)
                BackupChildTaskCodec.verifyRestored(db, parsed.children)
                BackupRuntimeUsageCodec.verify(db, parsed.runtimeUsage)
                BackupStatisticsCodec.verify(db, parsed.statistics)
                verifyImportedConfiguration(db, parsed.payload.getJSONObject("config"))
                return@run ImportResult(parsed.id, parsed.inventory, true)
            }
            // Existing parser validates text protocol, IDs, drafts and collisions; nested transaction shares helper.
            store.importBackupForPackage(db, textBackup, parsed.videos.sidecars, if (seen) missing else null)
            pendingDelivery?.attach(db)
            val importedMessages = objectOf(objectOf(textBackup).getString("payload")).getJSONArray("messages")
            val missingMessages = (0 until importedMessages.length()).map { importedMessages.getJSONObject(it) }
                .filter { it.getString("conversation_id") in missing }.map { it.getString("id") }.toSet()
            parsed.columns.forEach { (table, columns) -> val rows = parsed.payload.getJSONObject("tables").getJSONArray(table)
                repeat(rows.length()) { val row = rows.getJSONObject(it)
                    if (seen && !when (table) {
                        "neutral_assets" -> row.getString("message_id") in missingMessages
                        "context_usage" -> row.getString("branch_id") in missing
                        else -> row.getString("conversation_id") in missing
                    }) return@repeat
                    val values = ContentValues()
                    columns.forEach { key -> when (val value = row.get(key)) {
                        JSONObject.NULL -> values.putNull(key)
                        is String -> values.put(key, value)
                        is Number -> values.put(key, value.toLong())
                        else -> error("非法字段")
                    } }
                    check(db.insertOrThrow(table, null, values) != -1L) { "备份附表未写入" }
                }
            }
            val config = parsed.payload.getJSONObject("config")
            config.keys().forEach { key ->
                val current = db.rawQuery("SELECT value FROM neutral_config WHERE name=?", arrayOf(key)).use { if (it.moveToFirst()) it.getString(0) else null }
                require(current == null || current == config.get(key).toString()) { "非秘密配置冲突，未覆盖当前账户" }
                if (current == null) check(db.insertOrThrow("neutral_config", null, ContentValues().apply { put("name", key); put("value", config.get(key).toString()) }) != -1L) { "备份配置未写入" }
            }
            if (seen) {
                // Attempts outlive deletion. Never replace them or reactivate a paid operation.
                fun belongs(row: JSONObject) = row.getString("conversation_id") in missing
                BackupGenerationCodec.restore(db, parsed.generation.copy(attempts = emptyList(),
                    outputs = parsed.generation.outputs.filter(::belongs)))
                val tasks = parsed.children.tasks.filter(::belongs)
                val taskIds = tasks.map { it.getString("task_id") }.toSet()
                BackupChildTaskCodec.restore(db, parsed.children.copy(tasks = tasks,
                    commands = parsed.children.commands.filter { it.getString("source_id") in taskIds },
                    usage = parsed.children.usage.filter { it.getString("task_id") in taskIds }))
                BackupRuntimeUsageCodec.restore(db, parsed.runtimeUsage.copy(conversations = missing,
                    checkpoints = parsed.runtimeUsage.checkpoints.filter(::belongs),
                    requests = parsed.runtimeUsage.requests.filter(::belongs)))
            } else {
                BackupGenerationCodec.restore(db, parsed.generation)
                BackupChildTaskCodec.restore(db, parsed.children)
                BackupRuntimeUsageCodec.restore(db, parsed.runtimeUsage)
            }
            if (parsed.statistics == null) {
                app.daiyu.android.storage.ConversationUsageStore.backfill(db, missing)
                app.daiyu.android.storage.UsageStatisticsStore.importLegacyReceipts(db, missing,
                    preserveExistingFor = statisticsReceipt?.legacyRequests.orEmpty()
                        .map { BackupHistoryRows.text(it, "conversation_id") }.toSet())
            }
            BackupStatisticsCodec.restore(db, parsed.statistics, statisticsReceipt)
            if (parsed.static.isNotEmpty()) BackupHistoryRows.install(db)
            parsed.static.filter { restoring(it.destination.conversationId) }.forEach { StaticGenerationCodec.saveInTransaction(db, it, importedMessages) }
            val importedAt = if (seen) db.rawQuery("SELECT created FROM neutral_imports WHERE id=?", arrayOf(parsed.id))
                .use { check(it.moveToFirst()); it.getLong(0) } else System.currentTimeMillis()
            if (!seen) check(db.insertOrThrow("neutral_imports", null, ContentValues().apply {
                put("id", parsed.id); put("created", importedAt)
            }) != -1L) { "备份导入标记未写入" }
            onStage("正在复核导入回执")
            // The last SQL write can run triggers too. In particular, reject typed receipt
            // corruption before publishing owner asset batches; recheck all receipts below.
            check(db.rawQuery("SELECT 1 FROM neutral_imports WHERE id=? AND created=?",
                arrayOf(parsed.id, importedAt.toString())).use { it.moveToFirst() }) { "备份导入标记回执不匹配" }
            verifyImportedTables(db, parsed.payload.getJSONObject("tables"), parsed.version, parsed.columns)
            BackupChildTaskCodec.verifyRestored(db, parsed.children)
            BackupRuntimeUsageCodec.verify(db, parsed.runtimeUsage)
            // Immutable originals were published before SQL. SQL failure may leave private
            // orphans, but never authorizes deletion of shared/source image or video originals.
            store.verifyRestoredBackup(db, textBackup, parsed.videos.sidecars)
            verifyImportedTables(db, parsed.payload.getJSONObject("tables"), parsed.version, parsed.columns)
            verifyStaticRestored(db, parsed)
            BackupGenerationCodec.verifyRestored(db, parsed.generation)
            BackupChildTaskCodec.verifyRestored(db, parsed.children)
            BackupRuntimeUsageCodec.verify(db, parsed.runtimeUsage)
            verifyImportedConfiguration(db, config)
            ImportResult(parsed.id, parsed.inventory, false, restoredMissing = if (seen) missing.size else null)
            }
            parsed.deliveries?.let { checkNotNull(delivery).verifyRestored(db, it) }
            onStage("正在提交导入事务")
            BackupStatisticsCodec.verify(db, parsed.statistics, statisticsReceipt)
            db.setTransactionSuccessful(); successful = true
            // Return is evaluated now, but finally confirms COMMIT before delivery.
            return result
            } finally {
                db.endTransaction()
                if (successful) outcome = app.daiyu.android.media.StaticGenerationSettlement.COMMITTED
                else rollbackConfirmed = true
            }
        } catch (failure: Throwable) {
            publicationUnknown = failure is app.daiyu.android.media.StaticGenerationPublicationUnknown
            throw failure
        } finally {
            if (outcome != app.daiyu.android.media.StaticGenerationSettlement.COMMITTED && !publicationUnknown &&
                (!attempted || rollbackConfirmed)) {
                val absent = runCatching {
                    check(!db.inTransaction())
                    transactions.run { sql -> parsed.static.all { StaticGenerationCodec.find(sql, it.identity) == null } }
                }.getOrDefault(false)
                if (absent) outcome = app.daiyu.android.media.StaticGenerationSettlement.ROLLED_BACK_UNREFERENCED
            }
            leases.forEach { lease -> runCatching { static!!.settle(lease, outcome) } }
            pendingDelivery?.finish(keepFiles = attempted && !rollbackConfirmed)
        }
    }
    private fun verifyStaticRestored(db: SQLiteDatabase, parsed: Parsed) {
        val messages = objectOf(objectOf(parsed.payload.getString("text_backup")).getString("payload")).getJSONArray("messages")
        parsed.static.forEach { StaticGenerationCodec.verifyInTransaction(db, it, messages) }
        // Exact scoped collection: an injected late row must not hide behind per-row receipts.
        val owners = (0 until messages.length()).map { messages.getJSONObject(it).getString("id") }.toSet()
        check(StaticGenerationCodec.readForOwners(db, owners).toSet() == parsed.static.toSet())
    }
    /** Observational history only. These receipts cannot be passed off as registered live outputs. */
    fun historicalGenerationOutputs(conversationId: ConversationId? = null): List<HistoricalGenerationOutput> = transactions.run { db ->
        BackupHistoryRows.history(db, "generation_output", conversationId?.value).values.map {
            HistoricalGenerationOutput(BackupGenerationCodec.reference(it))
        }
    }
    fun historicalGenerationOriginal(reference: HistoricalGenerationOutput): ByteArray {
        check(!transactions.database().inTransaction()) { "历史原件读取不能在外层SQL事务内" }
        transactions.run { db -> require(BackupHistoryRows.history(db, "generation_output", reference.conversationId).values
            .map(BackupGenerationCodec::reference).contains(reference.source)) }
        return blobs.read(reference.sha256).also { BackupGenerationCodec.verify(reference.source, it) }
    }
    private fun verifyPrivateContents(parsed: Parsed) {
        // Package metadata and decoded bytes are already capped at MAX_BYTES. No untrusted path
        // is accepted. The first wrong target digest/size fails, without repairing or overwriting it.
        parsed.privateHashes.forEach { hash ->
            blobs.verifyOriginal(hash, parsed.spool.original(hash).length()) {}
        }
    }
    private fun verifyImportedConfiguration(db: SQLiteDatabase, config: JSONObject) {
        config.keys().forEach { key ->
            check(db.rawQuery("SELECT 1 FROM neutral_config WHERE name=? AND value=?",
                arrayOf(key, config.get(key).toString())).use { it.moveToFirst() }) { "备份配置回执不匹配" }
        }
    }
    private fun verifyImportedTables(db: SQLiteDatabase, tables: JSONObject, version: Long, schema: Map<String, List<String>>) {
        BackupUsageCodec.verify(db, tables.getJSONArray("context_usage"), version)
        schema.filterKeys { it != "context_usage" }.forEach { (table, columns) ->
            val rows = tables.getJSONArray(table)
            repeat(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val args = columns.map { key -> if (row.isNull(key)) null else row.get(key).toString() }.toTypedArray()
                check(db.rawQuery("SELECT 1 FROM $table WHERE " + columns.joinToString(" AND ") { "$it IS ?" } + " LIMIT 1",
                    args).use { it.moveToFirst() }) { "备份附表回执不匹配" }
            }
        }
    }
    private data class Parsed(val id: String, val payload: JSONObject, val bytes: Map<String, ByteArray>,
        val inventory: BackupInventory, val images: List<MessageImageReference>,
        val videos: BackupVideoManifest.Validated, val generation: BackupGenerationCodec.Validated,
        val children: BackupChildTaskCodec.Validated, val runtimeUsage: BackupRuntimeUsageCodec.Validated,
        val version: Long, val columns: Map<String, List<String>>,
        val spool: BackupPackageSpool, val privateHashes: Set<String>, val deliveries: BackupDeliveryManifest.Validated?,
        val static: List<app.daiyu.android.storage.StaticGenerationOutput>, val statistics: BackupStatisticsCodec.Validated?)
    private fun validatePayload(version: Long, id: String, payload: JSONObject, spool: BackupPackageSpool): Parsed {
        val bytes = spool.bytes
        val schema = columnsFor(version)
        val payloadFields = setOf("text_backup", "tables", "config", "blobs", "excluded", "inventory")
        fields(payload, payloadFields + listOf("message_images", "message_videos").filter { payload.has(it) } +
            (if (version >= 2L) setOf("generation_history", "child_task_history") else emptySet()) +
            (if (version >= 4L) setOf("runtime_usage_history") else emptySet()) +
            (if (version >= 5L) setOf("static_generation_history") else emptySet()) +
            (if (version >= 8L) setOf("statistics") else emptySet()) +
            (if (version >= 10L) setOf(BackupDeliveryFiles.FIELD) else emptySet()))
        val history = store.preflightBackup(string(payload, "text_backup"))
        val legacy = objectOf(string(payload, "text_backup"))
        require(legacy.getString("format") == "daiyu-neutral-text" && legacy.getInt("version") in 1..4)
        val oldRaw = string(legacy, "payload"); require(Utf8Payload.sha256(oldRaw) == legacy.getString("sha256"))
        val old = objectOf(oldRaw); val conversations = old.getJSONArray("conversations"); val messages = old.getJSONArray("messages")
        require(conversations.length() <= 2000 && messages.length() <= 100000)
        require(legacy.getInt("conversation_count") == conversations.length() && legacy.getInt("message_count") == messages.length())
        val conversationIds = uniqueIds(conversations, "id"); val messageIds = uniqueIds(messages, "id")
        repeat(messages.length()) { require(messages.getJSONObject(it).getString("conversation_id") in conversationIds) }
        val tables = payload.getJSONObject("tables"); fields(tables, schema.keys)
        schema.forEach { (table, columns) -> val rows = tables.getJSONArray(table); require(rows.length() <= 50000)
            val primary = columns.first(); uniqueIds(rows, primary)
            repeat(rows.length()) { fields(rows.getJSONObject(it), columns.toSet()) }
        }
        if (version >= 7) {
            val anchors = app.daiyu.android.timeline.TimelineAnchor.keys(history)
            val events = tables.getJSONArray("chat_timeline_events")
            repeat(events.length()) { index ->
                val row = events.getJSONObject(index)
                val entry = app.daiyu.android.timeline.ChatTimelineStore.decode(string(row, "id"), integer(row, "created"), JSONObject(string(row, "payload")))
                require(entry.anchor.conversationId in conversationIds && entry.anchor.conversationId == string(row, "conversation_id") &&
                    entry.anchor.messageId == string(row, "message_id"))
                require(string(row, "kind") == app.daiyu.android.timeline.ChatTimelineStore.kind(entry))
                require(entry.anchor.listKey in anchors) { "提示位置不属于备份历史" }
            }
        }
        val hashes = hashSetOf<String>(); var total = 0L
        val encoded = payload.getJSONArray("blobs"); require(encoded.length() <= 50000)
        repeat(encoded.length()) { val blob = encoded.getJSONObject(it)
            fields(blob, setOf("sha256", "bytes"))
            val hash = string(blob, "sha256"); require(hash.matches(Regex("[0-9a-f]{64}")) && hashes.add(hash))
            val size = integer(blob, "bytes"); require(size in 0..PrivateBlobs.MAX_BLOB)
            total += size; require(total <= MAX_BYTES)
            // The spool verifies every original's digest when it is included or decoded.
            require(spool.original(hash).length() == size) { "backup_archive_checksum" }
        }
        require(hashes == bytes.keys)
        val used = mutableSetOf<String>()
        val imageReferences = BackupImageManifest.References().apply { addRows(messages) }
        val historyByOwner by lazy { history.groupBy { it.conversationId } }
        val archives = tables.getJSONArray("context_archives")
        repeat(archives.length()) { val row = archives.getJSONObject(it)
            val owner = string(row, "conversation_id"); require(owner in conversationIds)
            val locator = string(row, "blob_hash")
            val count = integer(row, "prefix_count")
            val revision = string(row, "revision")
            require(string(row, "summary").isNotBlank())
            val reference = SummaryReference.from(locator)
            if (reference != null) {
                require(version >= 9 && !string(row, "id").startsWith("tool-prune-"))
                require(reference.match(historyByOwner[ConversationId(owner)].orEmpty(), count, revision) != null) {
                    "备份摘要对应的历史不一致"
                }
            } else {
                used.add(locator)
                val archived = ArchiveCodec.decode(bytes[locator] ?: error("缺原文档案"))
                require(archived.all { it.conversationId.value == owner } && archived.size.toLong() == count)
                require(ContextRevision.digest(archived) == revision)
                imageReferences.addArchive(archived)
            }
            require(integer(row, "active") in 0..1); integer(row, "created")
        }
        val assets = tables.getJSONArray("neutral_assets")
        repeat(assets.length()) { val row = assets.getJSONObject(it); require(string(row, "message_id") in messageIds)
            require(string(row, "kind") == "attachment" && string(row, "mime").matches(Regex("[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+")))
            val hash = string(row, "blob_hash"); used.add(hash)
            require((bytes[hash] ?: error("缺附件")).size.toLong() == integer(row, "bytes"))
        }
        val branches = tables.getJSONArray("context_branches")
        repeat(branches.length()) { val row = branches.getJSONObject(it)
            require(string(row, "conversation_id") in conversationIds)
            // Parent may have been deleted after the copy was materialized: provenance only, no live foreign prefix.
            identity(string(row, "parent_id")); identity(string(row, "through_message"))
            require(string(row, "parent_revision").matches(Regex("[0-9a-f]{64}")))
        }
        BackupUsageCodec.validate(tables.getJSONArray("context_usage"), version, conversationIds, messages)
        val images = BackupImageManifest.validate(payload, imageReferences, bytes)
        images.forEach { used.add(it.sha256) }
        val videos = BackupVideoManifest.validate(
            if (payload.has("message_videos")) payload.getJSONObject("message_videos") else null, messages, bytes)
        videos.references.forEach { used.add(it.sha256) }
        val generation = BackupGenerationCodec.validate(if (version >= 2L) payload.getJSONObject("generation_history") else null, messages, bytes)
        val children = BackupChildTaskCodec.validate(if (version >= 2L) payload.getJSONObject("child_task_history") else null, messages)
        val runtimeUsage = BackupRuntimeUsageCodec.validate(if (version >= 4L) payload.getJSONObject("runtime_usage_history") else null,
            conversationIds, messages)
        generation.references.forEach { used.add(it.sha256) }
        val static = if (version >= 5L) StaticGenerationCodec.decodeSection(payload.getJSONObject("static_generation_history"), messages) else emptyList()
        static.forEach { output ->
            val source = output.source; val original = bytes[source.sha256] ?: error("缺静态生成原件")
            require(original.size.toLong() == source.bytes && PrivateBlobs.digest(original) == source.sha256)
            used.add(source.sha256)
        }
        val privateHashes = used.toSet()
        val deliveries = if (version < 10L) null else requireNotNull(delivery) { "delivery_backup_workspace_not_connected" }
            .validate(payload.getJSONArray(BackupDeliveryFiles.FIELD), messages,
                hashes.associateWith { spool.original(it).length() }) { spool.original(it).inputStream() }
        if (deliveries != null) used.addAll(deliveries.hashes)
        require(used == bytes.keys) { "附件/归档/图片/视频/生成资产清单不一致" }
        validateConfig(payload.getJSONObject("config"))
        val excluded = payload.getJSONArray("excluded"); require(excluded.length() <= 20)
        repeat(excluded.length()) { require(excluded.get(it) is String && excluded.getString(it).length <= 200) }
        val inventory = inventory(payload)
        val declared = payload.getJSONObject("inventory"); val expected = inventoryJson(inventory, version >= 2L, version >= 4L, version >= 5L)
        fields(declared, expected.keys().asSequence().toSet())
        expected.keys().forEach { key -> require(declared.get(key) == expected.get(key) ||
            declared.get(key) is Number && expected.get(key) is Number &&
                integer(declared, key) == integer(expected, key)) { "数量或字节清单不一致" } }
        return Parsed(id, payload, bytes, inventory, images, videos, generation, children, runtimeUsage, version, schema, spool, privateHashes, deliveries, static,
            BackupStatisticsCodec.validate(if (version >= 8L) payload.getJSONObject("statistics") else null, conversationIds))
    }
    private fun inventory(payload: JSONObject): BackupInventory {
        val legacy = objectOf(payload.getString("text_backup")); val tables = payload.getJSONObject("tables")
        val blobs = payload.getJSONArray("blobs"); var size = 0L
        repeat(blobs.length()) { size = Math.addExact(size, integer(blobs.getJSONObject(it), "bytes")) }
        val excluded = payload.getJSONArray("excluded")
        val generation = payload.optJSONObject("generation_history")
        val children = payload.optJSONObject("child_task_history")
        val generationCount = generation?.getJSONArray("outputs")?.length() ?: 0
        val staticCount = payload.optJSONObject("static_generation_history")?.getJSONArray("outputs")?.length() ?: 0
        return BackupInventory(legacy.getInt("conversation_count"), legacy.getInt("message_count"),
            tables.getJSONArray("context_branches").length(), tables.getJSONArray("context_archives").length(),
            tables.getJSONArray("neutral_assets").length() + (payload.optJSONArray("message_images")?.length() ?: 0) +
                BackupVideoManifest.decode(if (payload.has("message_videos")) payload.getJSONObject("message_videos") else null,
                    objectOf(legacy.getString("payload")).getJSONArray("messages")).references.size + generationCount + staticCount +
                (payload.optJSONArray(BackupDeliveryFiles.FIELD)?.length() ?: 0),
            size, payload.getJSONObject("config").length(),
            (0 until excluded.length()).map { excluded.getString(it) }, generationOutputs = generationCount,
            generationAttempts = generation?.getJSONArray("attempts")?.length() ?: 0,
            childTasks = children?.getJSONArray("tasks")?.length() ?: 0,
            childCommands = children?.getJSONArray("commands")?.length() ?: 0,
            childRequests = children?.getJSONArray("usage")?.length() ?: 0,
            runtimeUsageCheckpoints = payload.optJSONObject("runtime_usage_history")?.getJSONArray("checkpoints")?.length() ?: 0,
            runtimeUsageRequests = payload.optJSONObject("runtime_usage_history")?.getJSONArray("requests")?.length() ?: 0,
            staticGenerationOutputs = staticCount)
    }
    private fun inventoryJson(i: BackupInventory, extended: Boolean = true, runtime: Boolean = true, static: Boolean = true) = JSONObject().put("conversations", i.conversations).put("messages", i.messages)
        .put("branches", i.branches).put("archives", i.archives).put("attachments", i.attachments)
        .put("blob_bytes", i.blobBytes).put("config_entries", i.configEntries).put("requires_authorization", true).apply {
            if (extended) {
                put("generation_outputs", i.generationOutputs); put("generation_attempts", i.generationAttempts)
                put("child_tasks", i.childTasks); put("child_commands", i.childCommands); put("child_requests", i.childRequests)
            }
            if (static) put("static_generation_outputs", i.staticGenerationOutputs)
            if (runtime) {
                put("runtime_usage_checkpoints", i.runtimeUsageCheckpoints); put("runtime_usage_requests", i.runtimeUsageRequests)
            }
        }
    private fun readTable(db: SQLiteDatabase, table: String, columns: List<String>, conversationId: ConversationId?): JSONArray {
        val where = if (conversationId == null) "" else when (table) {
            "context_branches", "context_archives", "chat_timeline_events" -> " WHERE conversation_id=?"
            "context_usage" -> " WHERE branch_id=?"
            "neutral_assets" -> " WHERE message_id IN (SELECT id FROM messages WHERE conversation_id=?)"
            else -> error("未知备份表")
        }
        return db.rawQuery("SELECT ${columns.joinToString(",")} FROM $table$where ORDER BY ${columns.first()}",
            conversationId?.let { arrayOf(it.value) }).use { c ->
            JSONArray().apply { while (c.moveToNext()) { val row = JSONObject(); columns.forEachIndexed { i, key ->
                row.put(key, when { c.isNull(i) -> JSONObject.NULL; c.getType(i) == android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i); else -> c.getString(i) })
            }; put(row) } }
        }
    }
    private fun readConfig(db: SQLiteDatabase): JSONObject = db.rawQuery("SELECT name,value FROM neutral_config ORDER BY name", null).use { c ->
        JSONObject().apply { while (c.moveToNext()) {
            val key = c.getString(0); val value = c.getString(1)
            put(key, if (key in BOOLEAN_KEYS) { require(value in setOf("true", "false")); value == "true" } else value)
        } }
    }
    private fun validateConfig(config: JSONObject) {
        require(config.keys().asSequence().all { it in CONFIG_KEYS }) { "拒绝凭据或未知配置字段" }
        config.keys().forEach { key ->
            if (key in BOOLEAN_KEYS) require(config.get(key) is Boolean)
            else { val value = string(config, key); require(value.length <= 2000)
                if(key == "protocol") require(value in setOf("responses", "messages", "chat_completions", "gemini")) { "模型协议无效" }
                if (key == "endpoint" && value.isNotEmpty()) {
                    val uri = URI(value); require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
                }
                if (key == "responses-path" && value.isNotEmpty()) require(value.startsWith("/") && !value.contains('?') && !value.contains('#') && !value.contains(".."))
                require(!value.contains('\n') && !value.contains('\r'))
            }
        }
        if(config.optString("protocol") in setOf("chat_completions", "gemini")) {
            require(!config.has("responses-path") || config.get("responses-path") == "")
        }
        if(config.optString("protocol") == "messages") {
            require(!config.has("responses-path") || config.get("responses-path") == "")
            if(config.has("endpoint") && config.getString("endpoint").isNotEmpty()) messagesEndpoint(config.getString("endpoint"))
        }
    }
    private fun uniqueIds(rows: JSONArray, key: String): Set<String> = mutableSetOf<String>().apply {
        repeat(rows.length()) { require(add(identity(string(rows.getJSONObject(it), key)))) { "重复身份" } }
    }
    private fun identity(value: String): String { require(value.isNotBlank() && value.length <= 200 && !value.contains('/') && !value.contains('\\') && value != "." && value != ".."); return value }
    private fun fields(value: JSONObject, expected: Set<String>) { require(value.keys().asSequence().toSet() == expected) { "未知字段（可能含凭据）" } }
    private fun string(value: JSONObject, key: String): String = value.get(key) as? String ?: error("字段须为文本")
    private fun integer(value: JSONObject, key: String): Long { val n = value.get(key); require(n is Int || n is Long); return (n as Number).toLong() }
    private fun objectOf(text: String): JSONObject {
        var depth = 0; var quoted = false; var escaped = false
        text.forEach { ch -> if (quoted) { if (escaped) escaped = false else if (ch == '\\') escaped = true else if (ch == '"') quoted = false }
            else when (ch) { '"' -> quoted = true; '{', '[' -> { depth++; require(depth <= 32) }; '}', ']' -> { depth--; require(depth >= 0) } } }
        require(!quoted && depth == 0); val parser = org.json.JSONTokener(text); val obj = parser.nextValue()
        require(obj is JSONObject && parser.nextClean() == '\u0000'); return obj
    }
    companion object {
        const val MAX_BYTES = PortableBackupZip.MAX_TOTAL
        const val MAX_PACKAGE = 112L * 1024 * 1024
        private val BOOLEAN_KEYS = setOf("battery", "device-status")
        private val CONFIG_KEYS = setOf("endpoint", "model", "responses-path", "protocol") + BOOLEAN_KEYS
        private fun columnsFor(version: Long): Map<String, List<String>> = LinkedHashMap(COLUMNS).apply {
            if (version >= 7) put("chat_timeline_events", app.daiyu.android.timeline.ChatTimelineStore.columns)
            put("context_usage", if (version >= 6) BackupUsageCodec.columns else if (version >= 3) BackupUsageCodec.typedColumns else BackupUsageCodec.legacyColumns)
        }
        private val COLUMNS = linkedMapOf(
            "context_branches" to listOf("conversation_id", "parent_id", "through_message", "parent_revision"),
            "context_archives" to listOf("id", "conversation_id", "prefix_count", "revision", "summary", "blob_hash", "created", "active"),
            "context_usage" to BackupUsageCodec.legacyColumns,
            "neutral_assets" to listOf("id", "message_id", "kind", "mime", "bytes", "blob_hash")
        )
    }
}
