package app.daiyu.android.backup

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import app.daiyu.android.testContext
import app.daiyu.android.context.*
import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.CompressionPolicy
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.storage.UsageStatisticsStore
import org.json.JSONObject
import java.io.File
import java.util.UUID

@Suppress("DEPRECATION")
class NeutralBackupServiceTest : InstrumentationTestCase() {
    private val databases = mutableListOf<Pair<Context, ConversationDatabase>>()
    private fun fresh(): Triple<Context, ConversationDatabase, NeutralBackupService> {
        val base = testContext(instrumentation.targetContext, "backup-${UUID.randomUUID()}-")
        val files = File(base.cacheDir, "backup-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(base) { override fun getFilesDir(): File = files }
        val db = ConversationDatabase(context); databases.add(context to db)
        return Triple(context, db, NeutralBackupService(context, db))
    }
    override fun tearDown() {
        databases.forEach { (c, db) -> db.close(); c.deleteDatabase("conversations.db"); c.filesDir.deleteRecursively() }; super.tearDown()
    }
    private fun seed(db: ConversationDatabase, turns: Int): ConversationId {
        val owner = db.create("default").id
        repeat(turns) { n -> val r = RunId("r-$n-${owner.value}")
            val u = Message(MessageId("u-$n-${owner.value}"), owner, r, "user", listOf(MessageBlock.Text("t", "question $n ".repeat(200))), RunStatus.COMPLETED)
            val a = Message(MessageId("a-$n-${owner.value}"), owner, r, "assistant", listOf(MessageBlock.Text("t", "answer $n ".repeat(200))), RunStatus.RUNNING)
            db.send(u, a); db.save(a.copy(status = RunStatus.COMPLETED)) }
        return owner
    }
    private fun mutate(text: String, block: (JSONObject) -> Unit): String {
        val envelope = JSONObject(text); val payload = JSONObject(envelope.getString("payload")); block(payload)
        val raw = payload.toString(); return envelope.put("payload", raw)
            .put("sha256", PrivateBlobs.digest(raw.toByteArray(Charsets.UTF_8))).toString()
    }
    private fun reject(block: () -> Unit) { try { block(); fail("must reject") } catch (_: Exception) {} }
    private fun completeImportStages() = listOf("正在解析备份包", "正在校验备份内容", "正在检查目标状态",
        "正在恢复并核验原件", "正在写入导入数据", "正在复核导入回执", "正在提交导入事务")

    private fun statistics(db: ConversationDatabase) = db.writableDatabase.let { sql ->
        sql.beginTransaction()
        try { UsageStatisticsStore.snapshot(sql, 0).also { sql.setTransactionSuccessful() } }
        finally { sql.endTransaction() }
    }
    private fun recordUsage(db: ConversationDatabase, owner: ConversationId) {
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            UsageStatisticsStore.record(sql, "backup-request-${owner.value}", owner.value,
                UsageStatisticsStore.ModelIdentity("provider", "Provider", "model", "Model"),
                100L, UsageStatisticsStore.Fields(100L, 20L, 0L, 0L), null)
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
    }
    private fun restoreDeletedConversation(single: Boolean) {
        val (context, db, service) = fresh()
        val owner = seed(db, 1)
        recordUsage(db, owner)
        val before = statistics(db)
        val text = if (single) service.exportConversation(owner) else service.exportPackage()
        db.delete(owner)
        assertEquals(0, statistics(db).currentConversations)
        assertFalse(service.importPackage(text).alreadyImported)
        val restored = statistics(db)
        assertEquals(before.currentMessages, restored.currentMessages)
        assertEquals(before.lifetimeMessages, restored.lifetimeMessages)
        assertEquals(before.lifetimeConversations, restored.lifetimeConversations)
        assertEquals(before.lifetimeInputTokens, restored.lifetimeInputTokens)
        assertEquals(before.lifetimeOutputTokens, restored.lifetimeOutputTokens)
        assertTrue(service.importPackage(text).alreadyImported)
        db.close()
        val reopened = ConversationDatabase(context)
        try {
            assertTrue(NeutralBackupService(context, reopened).importPackage(text).alreadyImported)
            assertEquals(before.lifetimeMessages, statistics(reopened).lifetimeMessages)
            reopened.delete(owner)
            assertEquals(before.lifetimeMessages, statistics(reopened).lifetimeMessages)
            assertEquals(before.lifetimeInputTokens, statistics(reopened).lifetimeInputTokens)
            assertEquals(0, statistics(reopened).currentMessages)
        } finally { reopened.close() }
    }
    fun testSameJsonAfterSecondDeletionRestoresWithoutDoubleCounting() {
        val (_, db, service) = fresh()
        val owner = seed(db, 2)
        recordUsage(db, owner)
        val before = statistics(db)
        val json = service.exportConversation(owner)
        repeat(2) { pass ->
            db.delete(owner)
            val result = service.importPackage(json)
            assertFalse(result.alreadyImported)
            if (pass == 1) assertEquals(1, result.restoredMissing)
            assertTrue(service.importPackage(json).alreadyImported)
            assertEquals(before.lifetimeInputTokens, statistics(db).lifetimeInputTokens)
            assertEquals(before.currentMessages, statistics(db).currentMessages)
        }
    }

    fun testPortableBatchRestoresOnlyMissingOwnerAndRejectsChangedSurvivor() {
        val (_, source, service) = fresh()
        val (_, target, importer) = fresh()
        val first = seed(source, 1); val second = seed(source, 1)
        val excluded = seed(source, 1)
        val visible = source.messages(first).first().second.id.value
        service.attach("batch-zip", visible, "application/octet-stream", byteArrayOf(1, 7, 3))
        service.prepareConversationsExport(listOf(first, second), portable = true).use { prepared ->
            fun restore() = importer.importPackageFrom { prepared.file.inputStream() }
            assertTrue(PortableBackupZip.recognizes(prepared.file))
            assertEquals(2, restore().inventory.conversations)
            assertTrue(restore().alreadyImported)
            val original = target.exportBackup()
            target.delete(first)
            assertEquals(1, restore().restoredMissing)
            assertTrue(target.conversations().none { it.id == excluded })
            assertEquals(source.messages(first).map { it.second }, target.messages(first).map { it.second })
            assertTrue(importer.attachment("batch-zip").contentEquals(byteArrayOf(1, 7, 3)))
            assertTrue(restore().alreadyImported)
            target.rename(second, "keep this change")
            target.delete(first)
            val changed = target.exportBackup()
            assertFalse(original == changed)
            reject { restore() }
            assertEquals(changed, target.exportBackup())
        }
    }

    fun testPortableArchiveExceedsLegacyOriginalLimitAndRejectsTruncation() {
        val (context, source, exporter) = fresh()
        val (_, target, importer) = fresh()
        val owner = seed(source, 1)
        val message = source.messages(owner).first().second.id.value
        val digests = (0 until 17).map { index ->
            val bytes = ByteArray(4 * 1024 * 1024) { index.toByte() }
            exporter.attach("zip-$index", message, "application/octet-stream", bytes)
            PrivateBlobs.digest(bytes)
        }
        exporter.prepareExport(portable = true).use { prepared ->
            assertTrue(prepared.file.length() > 64L * 1024 * 1024)
            val staged = BackupImportSource.prepare(context.cacheDir) { prepared.file.inputStream() }
            try {
                assertEquals(BackupImportSource.Kind.COMPLETE, staged.kind)
                val result = importer.importPackageFrom(staged::open)
                assertEquals(68L * 1024 * 1024, result.inventory.blobBytes)
                digests.forEachIndexed { index, hash -> assertEquals(hash, PrivateBlobs.digest(importer.attachment("zip-$index"))) }
                val before = target.exportBackup()
                java.io.RandomAccessFile(staged.file, "rw").use { it.setLength(it.length() - 128) }
                reject { importer.importPackageFrom(staged::open) }
                assertEquals(before, target.exportBackup())
            } finally { assertTrue(staged.delete()) }
        }
    }

    fun testCompleteBackupRestoresDeletedConversationWithoutDuplicatingAccounting() = restoreDeletedConversation(false)
    fun testSingleConversationBackupRestoresDeletedConversationWithoutDuplicatingAccounting() = restoreDeletedConversation(true)

    private fun recordPortableUsageHistory(db: ConversationDatabase, owner: ConversationId) {
        val message = db.messages(owner).first { it.second.role == Message.ASSISTANT_ROLE }.second
        val sql = db.writableDatabase
        sql.execSQL("INSERT INTO recorded_usage_checkpoints(message_id,conversation_id,run_id) VALUES (?,?,?)",
            arrayOf(message.id.value, owner.value, message.runId.value))
        sql.execSQL("INSERT INTO recorded_usage_requests(kind,message_id,conversation_id,run_id,parent_message_id," +
            "request_owner,request_id,attempt_id,operation,usage_source,has_usage,input_tokens,output_tokens,cached_tokens,cache_creation_tokens) " +
            "VALUES ('CHECKPOINT',?,?,?,?, 'paid-owner','paid-request','paid-attempt','NEXT','MAIN',1,100,20,0,0)",
            arrayOf(message.id.value, owner.value, message.runId.value, message.id.value))
    }

    fun testVersionSevenPortableHistoryDoesNotDuplicateRetainedPaidRequest() {
        val (_, db, service) = fresh(); val owner = seed(db, 1)
        recordUsage(db, owner); recordPortableUsageHistory(db, owner)
        val before = statistics(db)
        val text = JSONObject(mutate(service.exportConversation(owner)) { it.remove("statistics") })
            .put("version", 7).toString()
        db.delete(owner)
        service.importPackage(text)
        val restored = statistics(db)
        assertEquals(before.lifetimeInputTokens, restored.lifetimeInputTokens)
        assertEquals(before.lifetimeOutputTokens, restored.lifetimeOutputTokens)
        assertEquals(before.lifetimeMessages, restored.lifetimeMessages)
        assertEquals(1L, db.writableDatabase.rawQuery("SELECT COUNT(*) FROM usage_statistics_requests", null)
            .use { it.moveToFirst(); it.getLong(0) })
        assertTrue(service.importPackage(text).alreadyImported)
    }

    fun testVersionSevenPortableHistoryRejectsConflictingLegacyIdentity() {
        val (_, db, service) = fresh(); val owner = seed(db, 1)
        recordPortableUsageHistory(db, owner)
        val legacy = "legacy:" + UUID.nameUUIDFromBytes((owner.value + "\u0000paid-owner\u0000paid-request")
            .toByteArray(Charsets.UTF_8)).toString()
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            UsageStatisticsStore.record(sql, legacy, owner.value,
                UsageStatisticsStore.ModelIdentity("provider", "Provider", "model", "Model"),
                100L, UsageStatisticsStore.Fields(101L, 20L, 0L, 0L), null)
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
        val text = JSONObject(mutate(service.exportConversation(owner)) { it.remove("statistics") })
            .put("version", 7).toString()
        db.delete(owner)
        val before = statistics(db)
        reject { service.importPackage(text) }
        assertEquals(before, statistics(db))
        assertTrue(db.messages(owner).isEmpty())
        assertEquals(0L, sql.rawQuery("SELECT COUNT(*) FROM neutral_imports", null).use { it.moveToFirst(); it.getLong(0) })
    }

    fun testTextRestoreClearsOnlyFrozenRetirementAndCanExportAndDeleteAgain() {
        for (unknownCreation in listOf(false, true)) {
            val (_, db, service) = fresh()
            val owner = seed(db, 1)
            recordUsage(db, owner)
            val sql = db.writableDatabase
            if (unknownCreation) sql.execSQL("UPDATE usage_statistics_conversations SET created_at=NULL WHERE conversation_id=?", arrayOf(owner.value))
            val before = statistics(db)
            val text = db.exportBackup()
            repeat(2) {
                db.delete(owner)
                db.importBackup(text)
                sql.rawQuery("SELECT created_at,retired_messages,retired_day FROM usage_statistics_conversations WHERE conversation_id=?",
                    arrayOf(owner.value)).use { c ->
                    assertTrue(c.moveToFirst()); assertEquals(unknownCreation, c.isNull(0))
                    assertTrue(c.isNull(1)); assertTrue(c.isNull(2))
                }
                assertEquals(before.lifetimeMessages, statistics(db).lifetimeMessages)
                assertEquals(before.lifetimeInputTokens, statistics(db).lifetimeInputTokens)
                assertEquals(1, service.preflight(service.exportPackage()).conversations)
            }
            db.delete(owner)
            assertEquals(0, statistics(db).currentMessages)
            assertEquals(before.lifetimeMessages, statistics(db).lifetimeMessages)
        }
    }

    fun testVersionSevenRestoreUsesLocalRetirementSnapshotWithoutDuplicatingRequests() {
        val (_, db, service) = fresh()
        val owner = seed(db, 1)
        recordUsage(db, owner)
        val before = statistics(db)
        val text = JSONObject(mutate(service.exportPackage()) { it.remove("statistics") })
            .put("version", 7).toString()
        db.delete(owner)
        assertFalse(service.importPackage(text).alreadyImported)
        assertTrue(service.importPackage(text).alreadyImported)
        assertEquals(before.lifetimeMessages, statistics(db).lifetimeMessages)
        assertEquals(before.lifetimeInputTokens, statistics(db).lifetimeInputTokens)
        assertEquals(1, service.preflight(service.exportPackage()).conversations)
        db.delete(owner)
        assertEquals(0, statistics(db).currentMessages)
    }

    fun testCompletePackageWithoutPortableConversationAccountingStillReversesLocalRetirement() {
        for (countMismatch in listOf(false, true)) {
            val (_, db, service) = fresh()
            val owner = seed(db, 1)
            val text = mutate(service.exportPackage()) { payload ->
                payload.getJSONObject("statistics").put("conversations", org.json.JSONArray())
            }
            db.delete(owner)
            if (countMismatch) db.writableDatabase.execSQL("UPDATE usage_statistics_conversations SET retired_messages=retired_messages+1")
            if (countMismatch) {
                val before = service.exportPackage()
                reject { service.importPackage(text) }
                assertEquals(before, service.exportPackage())
                assertTrue(db.conversations().isEmpty())
            } else {
                assertFalse(service.importPackage(text).alreadyImported)
                assertEquals(1, service.preflight(service.exportPackage()).conversations)
                db.delete(owner)
                assertTrue(db.conversations().isEmpty())
            }
        }
    }

    fun testTextRestoreRetirementConflictAndIgnoredCasRollBackAllImportedRows() {
        for (failure in listOf("count", "overlap", "ignored", "created", "late")) {
            val (_, db, service) = fresh()
            val owner = seed(db, 1)
            val text = db.exportBackup()
            val message = db.messages(owner).first().second.id.value
            db.delete(owner)
            val sql = db.writableDatabase
            when (failure) {
                "count" -> sql.execSQL("UPDATE usage_statistics_conversations SET retired_messages=retired_messages+1")
                "overlap" -> sql.execSQL("INSERT INTO usage_statistics_retired_messages VALUES(?,?)", arrayOf(message, owner.value))
                "ignored" -> sql.execSQL("CREATE TRIGGER ignore_retirement BEFORE UPDATE ON usage_statistics_conversations BEGIN SELECT RAISE(IGNORE); END")
                "created" -> sql.execSQL("CREATE TRIGGER mutate_retirement AFTER INSERT ON conversations BEGIN UPDATE usage_statistics_conversations SET created_at=created_at+1; END")
                "late" -> sql.execSQL("CREATE TRIGGER dirty_retirement AFTER UPDATE ON usage_statistics_conversations WHEN NEW.retired_messages IS NULL BEGIN UPDATE usage_statistics_conversations SET retired_messages=2,retired_day='2026-01-01'; END")
            }
            val before = service.exportPackage()
            reject { db.importBackup(text) }
            assertEquals(before, service.exportPackage())
            assertTrue(db.conversations().isEmpty())
        }
    }

    fun testDeletedConversationRestoreKeepsStrictConflictsAndRollsBackLateCorruption() {
        for (conflict in listOf("created", "request", "count", "tombstone", "late", "late-message")) {
            val (_, db, service) = fresh()
            val owner = seed(db, 1)
            recordUsage(db, owner)
            val text = service.exportPackage()
            val messageId = db.messages(owner).first().second.id.value
            db.delete(owner)
            val sql = db.writableDatabase
            when (conflict) {
                "created" -> sql.execSQL("UPDATE usage_statistics_conversations SET created_at=created_at+1 WHERE conversation_id=?", arrayOf(owner.value))
                "request" -> sql.execSQL("UPDATE usage_statistics_requests SET input_tokens=101 WHERE conversation_id=?", arrayOf(owner.value))
                "count" -> sql.execSQL("UPDATE usage_statistics_conversations SET retired_messages=retired_messages+1 WHERE conversation_id=?", arrayOf(owner.value))
                "tombstone" -> sql.execSQL("INSERT INTO usage_statistics_retired_messages VALUES(?,?)", arrayOf(messageId, owner.value))
                "late" -> sql.execSQL("CREATE TRIGGER corrupt_restored_statistics AFTER INSERT ON neutral_imports BEGIN " +
                    "UPDATE usage_statistics_requests SET input_tokens=101; END")
                "late-message" -> sql.execSQL("CREATE TRIGGER inject_restored_message AFTER INSERT ON neutral_imports BEGIN " +
                    "INSERT INTO messages(id,conversation_id,run_id,role,status,blocks,protocol,history_segments,created_at) " +
                    "SELECT 'late-' || id,conversation_id,run_id,role,status,blocks,protocol,history_segments,created_at " +
                    "FROM messages WHERE role='user' LIMIT 1; END")
            }
            val before = service.exportPackage()
            reject { service.importPackage(text) }
            assertEquals(before, service.exportPackage())
            assertEquals(0, statistics(db).currentConversations)
            assertEquals(0, sql.rawQuery("SELECT COUNT(*) FROM neutral_imports", null).use { it.moveToFirst(); it.getInt(0) })
        }
    }

    fun testImportStagesFollowActualWorkAndObserverFailureRollsBackBeforeCommit() {
        val (_, source, exporter) = fresh()
        val owner = seed(source, 1)
        val incoming = byteArrayOf(2, 4, 6, 8)
        exporter.attach("incoming-progress-asset", source.messages(owner).first().second.id.value,
            "application/octet-stream", incoming)
        val text = exporter.exportPackage()
        val sourceBefore = source.exportBackup()
        for (failingStage in completeImportStages() + null) {
            val (context, target, importer) = fresh()
            seed(target, 1)
            val before = importer.exportPackage()
            val seen = mutableListOf<String>()
            val expected = IllegalStateException("observer failure: $failingStage")
            var closed = false
            try {
                importer.importPackageFrom(open = {
                    object : java.io.ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)) {
                        override fun close() { closed = true; super.close() }
                    }
                }, onStage = { stage ->
                    seen += stage
                    if (stage == "正在解析备份包" || stage == "正在校验备份内容") assertFalse(closed)
                    else assertTrue(closed)
                    if (stage == "正在复核导入回执" || stage == "正在提交导入事务")
                        assertTrue(target.writableDatabase.inTransaction())
                    else assertFalse(target.writableDatabase.inTransaction())
                    if (stage == failingStage) throw expected
                })
                assertNull("observer must reject before commit", failingStage)
            } catch (actual: IllegalStateException) { assertSame(expected, actual) }
            assertTrue(closed); assertFalse(target.writableDatabase.inTransaction())
            val expectedStages = if (failingStage == null) completeImportStages()
                else completeImportStages().take(completeImportStages().indexOf(failingStage) + 1)
            assertEquals(expectedStages, seen)
            if (failingStage != null) assertEquals(before, importer.exportPackage())
            assertEquals(sourceBefore, source.exportBackup())
            target.close()
            val reopened = ConversationDatabase(context)
            try {
                val restored = NeutralBackupService(context, reopened)
                if (failingStage != null) {
                    assertEquals(before, restored.exportPackage())
                    assertFalse(restored.importPackageFrom { text.byteInputStream() }.alreadyImported)
                }
                assertTrue(restored.importPackageFrom { text.byteInputStream() }.alreadyImported)
                assertTrue(incoming.contentEquals(restored.attachment("incoming-progress-asset")))
            } finally { reopened.close() }
        }
    }

    fun testHundredMiBCompleteFileRoundTripReopenDuplicateAndCleanup() {
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments()
                .getString("daiyuLargeBackupOptIn") != "true") return
        check(instrumentation.targetContext.packageName == "app.daiyu.android.synthetic")
        val (sourceContext, source, exporter) = fresh()
        val (targetContext, target, importer) = fresh()
        fun stages(c: Context) = c.cacheDir.listFiles().orEmpty()
            .filter { it.name.startsWith("complete-backup-") }.map { it.name }.toSet()
        fun fileHash(file: File): String {
            val sha = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) { val n = input.read(buffer); if (n < 0) break; sha.update(buffer, 0, n) }
            }
            return sha.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        }
        val sourceStages = stages(sourceContext); val targetStages = stages(targetContext)
        val owner = source.create("default").id
        val body = "x".repeat(512 * 1024)
        var attachmentOwner = ""
        repeat(15) { n ->
            val run = RunId("large-r-$n")
            val user = Message(MessageId("large-u-$n"), owner, run, "user",
                listOf(MessageBlock.Text("u", body)), RunStatus.COMPLETED)
            val answer = Message(MessageId("large-a-$n"), owner, run, "assistant",
                listOf(MessageBlock.Text("a", body)), RunStatus.RUNNING)
            source.send(user, answer); source.save(answer.copy(status = RunStatus.COMPLETED))
            attachmentOwner = answer.id.value
        }
        val expectedHashes = (0 until 16).map { index ->
            val bytes = ByteArray(4 * 1024 * 1024) { (it * 31 + index).toByte() }
            exporter.attach("large-asset-$index", attachmentOwner, "application/octet-stream", bytes)
            PrivateBlobs.digest(bytes)
        }
        assertEquals(16, expectedHashes.toSet().size)
        val expectedTextHash = Utf8Payload.sha256(source.exportBackup())
        val output = File(sourceContext.filesDir, "hundred-mib.json")
        lateinit var preparedFile: File
        exporter.prepareExport().use { prepared ->
            preparedFile = prepared.file
            output.outputStream().use { prepared.writeTo(it) }
        }
        assertFalse(preparedFile.exists())
        assertTrue(output.length() >= 100L * 1024 * 1024)
        assertTrue(output.length() <= NeutralBackupService.MAX_PACKAGE)
        assertEquals(sourceStages, stages(sourceContext))
        val packageHash = fileHash(output)
        val inventory = output.inputStream().use { importer.preflight(it) }
        assertEquals(1, inventory.conversations); assertEquals(30, inventory.messages)
        assertEquals(16, inventory.attachments); assertEquals(64L * 1024 * 1024, inventory.blobBytes)
        assertEquals(targetStages, stages(targetContext)); assertTrue(target.conversations().isEmpty())
        val imported = importer.importPackageFrom { output.inputStream() }
        assertFalse(imported.alreadyImported); assertNull(imported.cleanupProblem)
        assertEquals(inventory, imported.inventory); assertEquals(targetStages, stages(targetContext))
        target.close()
        val reopened = ConversationDatabase(targetContext)
        try {
            val restored = NeutralBackupService(targetContext, reopened)
            assertEquals(expectedTextHash, Utf8Payload.sha256(reopened.exportBackup()))
            expectedHashes.forEachIndexed { index, expected ->
                assertEquals(expected, PrivateBlobs.digest(restored.attachment("large-asset-$index")))
            }
            val duplicate = restored.importPackageFrom { output.inputStream() }
            assertTrue(duplicate.alreadyImported); assertNull(duplicate.cleanupProblem)
            assertEquals(imported.packageId, duplicate.packageId)
            assertEquals(1, reopened.readableDatabase.rawQuery("SELECT count(*) FROM neutral_imports", null)
                .use { it.moveToFirst(); it.getInt(0) })
        } finally { reopened.close() }
        assertEquals(packageHash, fileHash(output))
        assertEquals(expectedTextHash, Utf8Payload.sha256(source.exportBackup()))
        expectedHashes.forEachIndexed { index, expected ->
            assertEquals(expected, PrivateBlobs.digest(exporter.attachment("large-asset-$index")))
        }
        assertEquals(sourceStages, stages(sourceContext)); assertEquals(targetStages, stages(targetContext))
        val packageBytes = output.length()
        assertTrue(output.delete())
        val report = JSONObject().put("package_bytes", packageBytes).put("package_sha256", packageHash)
            .put("text_utf8_bytes", 15L * 1024 * 1024).put("original_bytes", 64L * 1024 * 1024)
            .put("messages", 30).put("attachments", 16).put("heap_max", Runtime.getRuntime().maxMemory())
            .put("restored_and_reopened", true).put("duplicate_idempotent", true)
            .put("owned_staging_removed", true).put("output_removed", true)
            .put("source_originals_unchanged", true).put("saf_measured", false).put("production_delivery", false)
        val evidence = File(checkNotNull(instrumentation.targetContext.getExternalFilesDir("large-backup")),
            "roundtrip-${UUID.randomUUID()}.json")
        java.io.FileOutputStream(evidence).use { stream ->
            stream.write(report.toString().toByteArray(Charsets.UTF_8)); stream.fd.sync()
        }
    }

    fun testPreparedConversationFileUsesV6AndExcludesGlobalConfiguration() {
        val (_, source, backup) = fresh(); val owner = seed(source, 1)
        backup.setNonSecretConfiguration(mapOf("model" to "global-only"))
        val binary = ByteArray(60_003) { it.toByte() }
        backup.attach("stream-asset", source.messages(owner).first().second.id.value, "application/octet-stream", binary)
        val (_, target, importer) = fresh()
        backup.prepareExport(conversationId = owner).use { prepared ->
            val envelope = JSONObject(prepared.file.readText())
            assertEquals(8, envelope.getInt("version"))
            assertEquals(0, JSONObject(envelope.getString("payload")).getJSONObject("config").length())
            assertEquals(1, prepared.file.inputStream().use(backup::preflight).attachments)
            assertFalse(importer.importPackageFrom { prepared.file.inputStream() }.alreadyImported)
            assertTrue(importer.importPackageFrom { prepared.file.inputStream() }.alreadyImported)
        }
        assertEquals(source.messages(owner), target.messages(owner))
        assertTrue(binary.contentEquals(importer.attachment("stream-asset")))
        assertEquals(0, importer.importedConfiguration().length())
    }
    fun testActualCompleteSourceCloseFailurePrecedesOriginalPublicationAndSql() {
        val (_, source, backup) = fresh(); val owner = seed(source, 1)
        backup.attach("close-asset", source.messages(owner).first().second.id.value, "application/octet-stream", byteArrayOf(1, 2, 3))
        val text = backup.exportPackage()
        val (context, target, importer) = fresh(); val before = target.exportBackup()
        val temporary = context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("complete-backup-") }.map { it.name }.toSet()
        var closes = 0; val expected = java.io.IOException("test_source_close_failed")
        try {
            importer.importPackageFrom {
                object : java.io.ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)) {
                    override fun close() { closes++; throw expected }
                }
            }
            fail("source close failure must precede publication")
        } catch (actual: java.io.IOException) { assertSame(expected, actual) }
        assertEquals(1, closes); assertEquals(before, target.exportBackup())
        assertEquals(0, target.readableDatabase.rawQuery("SELECT count(*) FROM neutral_imports", null)
            .use { it.moveToFirst(); it.getInt(0) })
        assertTrue(File(context.filesDir, "neutral-context-blobs").listFiles().orEmpty().isEmpty())
        assertEquals(temporary, context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("complete-backup-") }.map { it.name }.toSet())
    }
    fun testStringAndStreamRejectDuplicateEnvelopeFieldsWithoutChangingTarget() {
        val (_, source, backup) = fresh(); seed(source, 1)
        val text = backup.exportPackage().replaceFirst("{", "{\"version\":99,")
        val (_, target, importer) = fresh(); val before = target.exportBackup()
        reject { importer.importPackage(text) }
        reject { text.byteInputStream().use(importer::importPackage) }
        assertEquals(before, target.exportBackup())
    }
    fun testCompleteRoundTripCountsHashesArchivesDraftsAndDuplicate() {
        val (sourceContext, source, backup) = fresh(); val owner = seed(source, 6)
        source.draft(owner, "会话草稿"); source.draft("未发送草稿")
        val contexts = ContextService(sourceContext, source)
        val archive = contexts.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "事实已确认" })!!
        val copy = contexts.branch(owner, contexts.displayHistory(owner)[3].id)
        val message = source.messages(owner).first().second.id.value
        val binary = byteArrayOf(0, 1, 2, -1, 42)
        backup.attach("asset", message, "application/octet-stream", binary)
        assertTrue(backup.setNonSecretConfiguration(mapOf("endpoint" to "https://example.org", "model" to "model", "battery" to true, "api-key" to "SYNTHETIC_SECRET")).isNotEmpty())
        val text = backup.exportPackage(); assertFalse(text.contains("SYNTHETIC_SECRET"))
        assertEquals(9, JSONObject(text).getInt("version"))
        reject { backup.preflight(mutate(text) { payload ->
            payload.getJSONObject("tables").getJSONArray("context_archives").getJSONObject(0)
                .put("revision", "0".repeat(64))
        }) }
        val inv = backup.preflight(text); assertEquals(2, inv.conversations); assertEquals(16, inv.messages)
        assertEquals(1, inv.branches); assertEquals(1, inv.archives); assertEquals(1, inv.attachments); assertEquals(5L, inv.blobBytes)
        val (targetContext, target, importer) = fresh(); val imported = importer.importPackage(text.byteInputStream())
        assertFalse(imported.alreadyImported); assertTrue(importer.importPackage(text).alreadyImported)
        assertEquals(source.exportBackup(), target.exportBackup())
        assertTrue(binary.contentEquals(importer.attachment("asset")))
        assertEquals(contexts.archivePage(archive), ContextService(targetContext, target).archivePage(archive))
        assertEquals(contexts.prepareSend(copy).messages, ContextService(targetContext, target).prepareSend(copy).messages)
        assertEquals("https://example.org", importer.importedConfiguration().getString("endpoint"))
        assertEquals(0, targetContext.getSharedPreferences("model-settings", Context.MODE_PRIVATE).all.size)
    }
    fun testBadHashesMissingAssetsUnknownSecretsAndTraversalLeaveTargetUnchanged() {
        val (_, source, exporter) = fresh(); val owner = seed(source, 1)
        exporter.attach("asset", source.messages(owner).first().second.id.value, "image/png", byteArrayOf(1, 2, 3))
        val text = exporter.exportPackage(); val (_, target, importer) = fresh(); seed(target, 1)
        val before = target.exportBackup()
        val bad = listOf(
            mutate(text) { it.getJSONArray("blobs").getJSONObject(0).put("sha256", "0".repeat(64)) },
            mutate(text) { it.getJSONArray("blobs").remove(0) },
            mutate(text) { it.getJSONObject("tables").getJSONArray("neutral_assets").getJSONObject(0).put("id", "../../escape") },
            mutate(text) { it.getJSONObject("config").put("api-key", "SYNTHETIC_SECRET") },
            mutate(text) { it.getJSONObject("config").put("endpoint", "https://user:secret@example.org") },
            mutate(text) { it.getJSONObject("inventory").put("attachments", 99) })
        bad.forEach { rejected -> reject { importer.importPackage(rejected) }; assertEquals(before, target.exportBackup()) }
        assertFalse(File(databases.last().first.filesDir, "neutral-context-blobs").listFiles().orEmpty().any { it.isFile })
    }
    fun testExistingConfigurationConflictRejectsBeforeImport() {
        val (_, source, exporter) = fresh(); seed(source, 1)
        exporter.setNonSecretConfiguration(mapOf("model" to "incoming")); val text = exporter.exportPackage()
        val (_, target, importer) = fresh(); seed(target, 1); importer.setNonSecretConfiguration(mapOf("model" to "existing"))
        val before = target.exportBackup(); reject { importer.importPackage(text) }
        assertEquals(before, target.exportBackup()); assertEquals("existing", importer.importedConfiguration().getString("model"))
        val count = target.readableDatabase.rawQuery("SELECT count(*) FROM neutral_imports", null).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(0, count)
    }
    fun testConfigurationConflictAfterTextInsertRollsBackAndSurvivesReopen() {
        val (_, source, exporter) = fresh(); seed(source, 1)
        exporter.setNonSecretConfiguration(mapOf("model" to "incoming"))
        val text = exporter.exportPackage()
        val (context, target, importer) = fresh(); seed(target, 1)
        importer.setNonSecretConfiguration(mapOf("model" to "incoming"))
        val before = target.exportBackup()
        target.writableDatabase.execSQL("""
            CREATE TRIGGER conflict_after_text_insert AFTER INSERT ON messages
            BEGIN
                UPDATE neutral_config SET value='raced' WHERE name='model';
            END
        """.trimIndent())
        try { importer.importPackage(text); fail("late configuration conflict must reject") }
        catch (failure: IllegalArgumentException) {
            assertEquals("非秘密配置冲突，未覆盖当前账户", failure.message)
        }
        fun unchanged(db: ConversationDatabase, backup: NeutralBackupService) {
            assertEquals(before, db.exportBackup())
            assertEquals("incoming", backup.importedConfiguration().getString("model"))
            assertEquals(0, db.readableDatabase.rawQuery("SELECT count(*) FROM neutral_imports", null)
                .use { it.moveToFirst(); it.getInt(0) })
        }
        unchanged(target, importer)
        target.close()
        val reopened = ConversationDatabase(context)
        try {
            val restored = NeutralBackupService(context, reopened)
            unchanged(reopened, restored)
            reopened.writableDatabase.execSQL("DROP TRIGGER conflict_after_text_insert")
            assertFalse(restored.importPackage(text).alreadyImported)
            assertTrue(restored.importPackage(text).alreadyImported)
        } finally { reopened.close() }
    }
    fun testConfigurationCaptureReplacesSnapshotAndClearsRemovedPreferences() {
        val (context, db, backup) = fresh()
        assertEquals(36, db.writableDatabase.version)
        val preferences = context.getSharedPreferences("model-settings", Context.MODE_PRIVATE)
        val full = linkedMapOf<String, Any>("endpoint" to "https://example.org", "model" to "model",
            "responses-path" to "/v1/responses", "battery" to true, "device-status" to false)
        fun checkSnapshot(expected: Map<String, Any>) {
            val captured = backup.importedConfiguration()
            val text = backup.exportPackage()
            val exported = JSONObject(JSONObject(text).getString("payload")).getJSONObject("config")
            assertEquals(expected.size, captured.length()); assertEquals(expected.size, exported.length())
            expected.forEach { (key, value) -> assertEquals(value, captured.get(key)); assertEquals(value, exported.get(key)) }
            assertEquals(expected.size, backup.preflight(text).configEntries)
            assertEquals(expected.size, db.readableDatabase.rawQuery("SELECT count(*) FROM neutral_config", null).use { it.moveToFirst(); it.getInt(0) })
        }
        assertTrue(preferences.edit().clear().putString("endpoint", "https://example.org").putString("model", "model")
            .putString("responses-path", "/v1/responses").putBoolean("battery", true).putBoolean("device-status", false).commit())
        assertEquals(5, preferences.all.size)
        assertTrue(backup.captureNonSecretConfiguration(context).isEmpty()); checkSnapshot(full)
        assertTrue(preferences.edit().clear().putString("model", "remaining").commit())
        assertEquals(1, preferences.all.size)
        assertTrue(backup.captureNonSecretConfiguration(context).isEmpty()); checkSnapshot(mapOf("model" to "remaining"))
        assertTrue(preferences.edit().clear().commit()); assertEquals(0, preferences.all.size)
        assertTrue(backup.captureNonSecretConfiguration(context).isEmpty()); checkSnapshot(emptyMap())
    }
    fun testInvalidConfigurationLeavesPreviousSnapshotUnchanged() {
        val (_, db, backup) = fresh()
        backup.setNonSecretConfiguration(mapOf("model" to "existing", "battery" to false))
        val old = backup.importedConfiguration().toString(); val before = backup.exportPackage()
        val invalid = listOf(
            mapOf("endpoint" to "https://user:secret@example.org"),
            mapOf("battery" to "true"),
            mapOf("model" to "invalid\nmodel"))
        invalid.forEach { settings ->
            reject { backup.setNonSecretConfiguration(settings) }
            assertEquals(old, backup.importedConfiguration().toString()); assertEquals(before, backup.exportPackage())
            assertEquals(2, db.readableDatabase.rawQuery("SELECT count(*) FROM neutral_config", null).use { it.moveToFirst(); it.getInt(0) })
        }
    }
    fun testSecondConfigurationInsertFailureRollsBackSnapshotAfterReopen() {
        val (context, db, backup) = fresh(); seed(db, 1)
        assertEquals(36, db.writableDatabase.version)
        backup.setNonSecretConfiguration(mapOf("model" to "existing", "battery" to false))
        val old = backup.importedConfiguration().toString(); val before = backup.exportPackage()
        db.writableDatabase.execSQL("""CREATE TRIGGER fail_second_configuration_insert BEFORE INSERT ON neutral_config
            WHEN (SELECT count(*) FROM neutral_config)=1
            BEGIN SELECT RAISE(ABORT,'injected second configuration insert'); END""")
        try {
            backup.setNonSecretConfiguration(mapOf("model" to "replacement", "battery" to true))
            fail("must reject second configuration insert")
        } catch (failure: android.database.sqlite.SQLiteConstraintException) {
            assertTrue(failure.message.orEmpty().contains("injected second configuration insert"))
        }
        assertEquals(old, backup.importedConfiguration().toString()); assertEquals(before, backup.exportPackage())
        assertEquals(2, db.readableDatabase.rawQuery("SELECT count(*) FROM neutral_config", null).use { it.moveToFirst(); it.getInt(0) })
        db.close()
        val reopened = ConversationDatabase(context)
        try {
            assertEquals(36, reopened.readableDatabase.version)
            val restored = NeutralBackupService(context, reopened)
            assertEquals(old, restored.importedConfiguration().toString()); assertEquals(before, restored.exportPackage())
            assertEquals(2, reopened.readableDatabase.rawQuery("SELECT count(*) FROM neutral_config", null).use { it.moveToFirst(); it.getInt(0) })
        } finally { reopened.close() }
    }
    fun testExplicitExportConfigurationDoesNotMutateImportedMetadata() {
        val (_, _, backup) = fresh()
        backup.setNonSecretConfiguration(mapOf("model" to "imported", "battery" to true))
        val before = backup.importedConfiguration().toString(); val previous = backup.exportPackage()
        val explicit = backup.exportPackage(mapOf("model" to "current", "key" to "synthetic-secret"))
        val config = JSONObject(JSONObject(explicit).getString("payload")).getJSONObject("config")
        assertEquals(1, config.length()); assertEquals("current", config.getString("model"))
        assertFalse(explicit.contains("synthetic-secret")); assertEquals(1, backup.preflight(explicit).configEntries)
        assertEquals(0, backup.preflight(backup.exportPackage(emptyMap())).configEntries)
        reject { backup.exportPackage(mapOf("battery" to "invalid")) }
        assertEquals(before, backup.importedConfiguration().toString()); assertEquals(previous, backup.exportPackage())
    }
    fun testTransactionFailureHasNoHalfReferencesAfterReopen() {
        val (context, db, _) = fresh(); val old = db.exportBackup()
        try { DatabaseTransactions { db.writableDatabase }.run { sql ->
            sql.execSQL("INSERT INTO neutral_config(name,value) VALUES('model','uncommitted')")
            seed(db, 1); throw IllegalStateException("injected before commit")
        }; fail() } catch (_: IllegalStateException) {}
        assertEquals(old, db.exportBackup()); db.close()
        val reopened = ConversationDatabase(context)
        try { assertEquals(old, reopened.exportBackup()); assertEquals(0, reopened.readableDatabase.rawQuery("SELECT count(*) FROM neutral_config", null).use { it.moveToFirst(); it.getInt(0) }) }
        finally { reopened.close() }
    }
    fun testMessagesProtocolRoundTripIsMetadataUntilExplicitRestore() {
        val (context,source,exporter)=fresh();seed(source,1)
        val prefs=context.getSharedPreferences("model-settings",Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("protocol","messages").putString("endpoint","https://example.invalid/v1/messages")
            .putString("responses-path","").putString("model","fixture").putBoolean("battery",true)
            .putString("key","SYNTHETIC_SECRET").commit())
        assertTrue(exporter.captureNonSecretConfiguration(context).isNotEmpty())
        val text=exporter.exportPackage();assertFalse(text.contains("SYNTHETIC_SECRET"))
        val (targetContext,target,importer)=fresh()
        importer.importPackage(text)
        assertEquals("messages",importer.importedConfiguration().getString("protocol"))
        val targetPrefs=targetContext.getSharedPreferences("model-settings",Context.MODE_PRIVATE)
        assertTrue(targetPrefs.all.isEmpty())
        val settings=app.daiyu.android.storage.ModelSettingsStore(targetContext)
        val plan=settings.prepareNonSecretRestore(importer.importedConfiguration())
        assertTrue(plan.credentialRebindRequired)
        settings.applyNonSecretRestore(plan,true)
        assertEquals("messages",targetPrefs.getString("protocol",null))
        assertFalse(targetPrefs.getBoolean("battery",true))
        assertFalse(targetPrefs.getBoolean("device-status",true))
        reject {settings.load()}
        assertEquals(source.exportBackup(),target.exportBackup())
    }

    fun testInvalidMessagesBackupConfigurationRejectsWithoutMutatingMetadata() {
        val (_,_,backup)=fresh()
        backup.setNonSecretConfiguration(mapOf("model" to "existing"))
        val before=backup.exportPackage()
        for(config in listOf(
            mapOf("protocol" to "unknown"),mapOf("protocol" to false),
            mapOf("protocol" to "messages","responses-path" to "/responses"),
            mapOf("protocol" to "messages","endpoint" to "https://example.invalid/v1/responses"))) {
            reject {backup.setNonSecretConfiguration(config)}
            assertEquals(before,backup.exportPackage())
        }
    }

    private fun payloadOf(text: String) = JSONObject(JSONObject(text).getString("payload"))
    fun testSelectedConversationsShareOneNativePackageAndRoundTripOnlySelectedOwners() {
        val (context, source, backup) = fresh()
        val first = seed(source, 6); val other = seed(source, 1); val last = seed(source, 6)
        source.rename(other, "UNSELECTED_TITLE"); source.draft(other, "UNSELECTED_DRAFT"); source.draft("GLOBAL_DRAFT")
        source.draft(first, "first draft"); source.draft(last, "last draft")
        backup.setNonSecretConfiguration(mapOf("model" to "GLOBAL_MODEL"))
        val contexts = ContextService(context, source)
        val archives = listOf(first, last).map { id ->
            contexts.compress(id, CompressionPolicy(keepTurns = 2), ContextSummarizer { "summary-${id.value}" })!!
        }
        val bytes = byteArrayOf(0, 1, -1, 42)
        listOf(first, last).forEachIndexed { index, id ->
            backup.attach("batch-asset-$index", source.messages(id).first().second.id.value, "application/octet-stream", bytes)
            recordUsage(source, id)
        }
        backup.attach("unselected-asset", source.messages(other).first().second.id.value, "application/octet-stream", byteArrayOf(99))
        val before = backup.exportPackage()
        val text = backup.exportConversations(listOf(last, first, first))
        val inventory = backup.preflight(text); val payload = payloadOf(text)
        assertEquals(2, inventory.conversations); assertEquals(24, inventory.messages)
        assertEquals(2, inventory.archives); assertEquals(2, inventory.attachments); assertEquals(0, inventory.configEntries)
        assertEquals(0, payload.getJSONObject("config").length())
        assertEquals(9, JSONObject(text).getInt("version"))
        val archiveRows = payload.getJSONObject("tables").getJSONArray("context_archives")
        assertEquals(2, archiveRows.length())
        repeat(archiveRows.length()) {
            assertEquals(SummaryReference.PHYSICAL.locator, archiveRows.getJSONObject(it).getString("blob_hash"))
        }
        val blobs = payload.getJSONArray("blobs")
        assertEquals(1, blobs.length()) // Both attachments share one blob; summaries do not copy originals.
        val blobHash = blobs.getJSONObject(0).getString("sha256")
        val attachments = payload.getJSONObject("tables").getJSONArray("neutral_assets")
        repeat(attachments.length()) { assertEquals(blobHash, attachments.getJSONObject(it).getString("blob_hash")) }
        assertEquals(2, payload.getJSONObject("statistics").getJSONArray("requests").length())
        assertEquals("", payloadOf(payload.getString("text_backup")).getString("draft"))
        for (marker in listOf("UNSELECTED_TITLE", "UNSELECTED_DRAFT", "GLOBAL_DRAFT", "GLOBAL_MODEL", "unselected-asset")) assertFalse(marker, text.contains(marker))
        assertEquals(text, backup.exportConversations(listOf(first, last)))
        val (targetContext, target, importer) = fresh(); target.draft("keep global")
        assertFalse(importer.importPackage(text).alreadyImported); assertTrue(importer.importPackage(text).alreadyImported)
        assertEquals(setOf(first, last), target.conversations().map { it.id }.toSet()); assertEquals("keep global", target.draft())
        listOf(first, last).forEach { id ->
            assertEquals(source.messages(id).map { it.second }, target.messages(id).map { it.second })
            assertEquals(source.conversations().first { it.id == id }.draft, target.conversations().first { it.id == id }.draft)
        }
        archives.forEach { assertEquals(contexts.archivePage(it), ContextService(targetContext, target).archivePage(it)) }
        assertEquals(200L, statistics(target).lifetimeInputTokens)
        assertEquals(40L, statistics(target).lifetimeOutputTokens)
        repeat(2) { assertTrue(bytes.contentEquals(importer.attachment("batch-asset-$it"))) }
        assertEquals(before, backup.exportPackage())
    }
    fun testSelectedConversationsRejectEmptyMissingAndDeletedInsteadOfExportingPartialOrAll() {
        val (_, source, backup) = fresh(); val first = seed(source, 1); val deleted = seed(source, 1)
        source.delete(deleted)
        val before = backup.exportPackage()
        for (ids in listOf(emptyList(), listOf(first, deleted), listOf(first, ConversationId("missing")))) {
            reject { backup.exportConversations(ids) }
            assertEquals(before, backup.exportPackage())
        }
        assertEquals(backup.exportConversation(first), backup.exportConversations(listOf(first, first)))
    }

    fun testSingleConversationPackageScopesArchivesAssetsUsageAndDraftsWithoutMutation() {
        val (context, source, backup) = fresh(); val selected = seed(source, 6); val other = seed(source, 6)
        source.rename(selected, "selected title"); source.rename(other, "OTHER_TITLE")
        source.draft(selected, "selected draft"); source.draft(other, "OTHER_DRAFT"); source.draft("GLOBAL_DRAFT")
        val contexts = ContextService(context, source)
        val archive = contexts.compress(selected, CompressionPolicy(keepTurns = 2), ContextSummarizer { "selected summary" })!!
        contexts.compress(other, CompressionPolicy(keepTurns = 2), ContextSummarizer { "OTHER_SUMMARY" })!!
        contexts.recordUsage(app.daiyu.android.domain.context.UsageRecord("selected-request", "selected-run", selected.value, 10, 4, 2, null))
        contexts.recordUsage(app.daiyu.android.domain.context.UsageRecord("other-request", "other-run", other.value, 20, 8, null, null))
        val selectedBytes = byteArrayOf(0, 1, -1, 42)
        backup.attach("selected-asset", source.messages(selected).first().second.id.value, "application/octet-stream", selectedBytes)
        backup.attach("other-asset", source.messages(other).first().second.id.value, "application/octet-stream", byteArrayOf(7, 8))
        backup.setNonSecretConfiguration(mapOf("model" to "GLOBAL_MODEL"))
        val before = backup.exportPackage(); val metadata = backup.importedConfiguration().toString()
        val text = backup.exportConversation(selected); val payload = payloadOf(text); val inventory = backup.preflight(text)
        assertEquals(1, inventory.conversations); assertEquals(12, inventory.messages); assertEquals(source.messages(selected).size, inventory.messages)
        assertEquals(1, inventory.archives); assertEquals(1, inventory.attachments); assertEquals(0, inventory.configEntries)
        assertEquals(0, inventory.branches); assertEquals(0, payload.getJSONObject("config").length())
        for(marker in listOf("OTHER_TITLE", "OTHER_DRAFT", "GLOBAL_DRAFT", "OTHER_SUMMARY", "GLOBAL_MODEL", "other-request", "other-asset")) assertFalse(marker, text.contains(marker))
        val inner = payloadOf(payload.getString("text_backup")); assertEquals("", inner.getString("draft"))
        assertEquals("selected draft", inner.getJSONArray("conversations").getJSONObject(0).getString("draft"))
        val usage = payload.getJSONObject("tables").getJSONArray("context_usage")
        assertEquals(1, usage.length()); assertEquals("selected-request", usage.getJSONObject(0).getString("request_id"))
        val (targetContext, target, importer) = fresh(); target.draft("target global draft")
        assertFalse(importer.importPackage(text).alreadyImported); assertTrue(importer.importPackage(text).alreadyImported)
        assertEquals(listOf(selected), target.conversations().map {it.id})
        assertEquals(source.messages(selected).map {it.second}, target.messages(selected).map {it.second})
        assertEquals("selected draft", target.conversations().single().draft); assertEquals("target global draft", target.draft())
        assertTrue(selectedBytes.contentEquals(importer.attachment("selected-asset")))
        assertEquals(contexts.archivePage(archive), ContextService(targetContext, target).archivePage(archive))
        assertEquals(contexts.usage(selected.value), ContextService(targetContext, target).usage(selected.value))
        assertEquals(0, importer.importedConfiguration().length())
        assertEquals(before, backup.exportPackage()); assertEquals(metadata, backup.importedConfiguration().toString())
        target.close(); val reopened = ConversationDatabase(targetContext)
        try {
            assertEquals(source.messages(selected).map {it.second}, reopened.messages(selected).map {it.second})
            assertTrue(NeutralBackupService(targetContext, reopened).importPackage(text).alreadyImported)
            assertEquals("target global draft", reopened.draft())
        } finally { reopened.close() }
    }
    fun testSingleBranchPackageKeepsProvenanceWithoutIncludingParentOrSibling() {
        val (context, source, backup) = fresh(); val parent = seed(source, 2)
        val contexts = ContextService(context, source); val through = source.messages(parent)[1].second.id
        val child = contexts.branch(parent, through); contexts.branch(parent, through)
        source.rename(parent, "PARENT_ONLY_TITLE"); source.draft(parent, "PARENT_ONLY_DRAFT")
        backup.attach("parent-only-asset", source.messages(parent).first().second.id.value, "application/octet-stream", byteArrayOf(8))
        val text = backup.exportConversation(child); val payload = payloadOf(text)
        val branch = payload.getJSONObject("tables").getJSONArray("context_branches")
        assertEquals(1, branch.length()); assertEquals(child.value, branch.getJSONObject(0).getString("conversation_id"))
        assertEquals(parent.value, branch.getJSONObject(0).getString("parent_id")); assertEquals(through.value, branch.getJSONObject(0).getString("through_message"))
        assertEquals(0, backup.preflight(text).attachments)
        for(marker in listOf("PARENT_ONLY_TITLE", "PARENT_ONLY_DRAFT", "parent-only-asset")) assertFalse(text.contains(marker))
        assertEquals(0, backup.preflight(backup.exportConversation(parent)).branches)
        val (_, target, importer) = fresh(); importer.importPackage(text)
        assertEquals(listOf(child), target.conversations().map {it.id}); assertEquals(source.messages(child).map {it.second}, target.messages(child).map {it.second})
        source.delete(parent); assertEquals(text, backup.exportConversation(child))
    }
    fun testSingleConversationIgnoresUnrelatedCorruptionAndWholeLibraryLimits() {
        val (_, source, backup) = fresh(); val selected = seed(source, 1); val other = seed(source, 1)
        source.draft("GLOBAL_DRAFT"); val text = backup.exportConversation(selected)
        source.writableDatabase.beginTransaction()
        try {
            repeat(2000) { source.writableDatabase.execSQL("INSERT INTO conversations(id,title,draft,updated,folder,pinned) VALUES(?,?,?,0,'',0)", arrayOf("unrelated-$it", "other", "")) }
            source.writableDatabase.setTransactionSuccessful()
        } finally { source.writableDatabase.endTransaction() }
        assertEquals(text, backup.exportConversation(selected))
        try { backup.exportPackage(); fail("whole-library conversation limit must reject") }
        catch (failure: IllegalArgumentException) { assertEquals("backup_row_limit", failure.message) }
        source.writableDatabase.delete("conversations", "id LIKE ?", arrayOf("unrelated-%"))
        backup.attach("unrelated-missing", source.messages(other).first().second.id.value, "application/octet-stream", byteArrayOf(9))
        source.writableDatabase.execSQL("UPDATE neutral_assets SET blob_hash=? WHERE id=?", arrayOf("0".repeat(64), "unrelated-missing"))
        source.writableDatabase.execSQL("UPDATE messages SET blocks='not-json',protocol='not-json',history_segments='not-json' WHERE conversation_id=?", arrayOf(other.value))
        source.writableDatabase.execSQL("INSERT INTO neutral_config(name,value) VALUES('api-key','UNRELATED_SECRET')")
        assertEquals(text, backup.exportConversation(selected)); assertEquals(1, backup.preflight(text).conversations)
        assertFalse(text.contains("UNRELATED_SECRET"))
        source.writableDatabase.execSQL("UPDATE messages SET blocks='not-json' WHERE conversation_id=?", arrayOf(selected.value))
        reject { backup.exportConversation(selected) }
    }
    fun testSingleConversationMissingDeletedAndEmptyAreDistinct() {
        val (_, source, backup) = fresh(); val empty = source.create().id; val deleted = source.create().id
        source.delete(deleted); val before = backup.exportPackage()
        for(id in listOf(ConversationId("missing"), deleted, ConversationId("' OR 1=1 --"))) {
            reject { source.exportConversationBackup(id) }; reject { backup.exportConversation(id) }
        }
        val text = backup.exportConversation(empty); val inventory = backup.preflight(text)
        assertEquals(1, inventory.conversations); assertEquals(0, inventory.messages); assertEquals(0L, inventory.blobBytes)
        val (_, target, importer) = fresh(); importer.importPackage(text)
        assertEquals(listOf(empty), target.conversations().map {it.id}); assertEquals(before, backup.exportPackage())
    }
    fun testSingleConversationReadsOnlyReferencedUniqueBlobsAndRejectsMissingSelectedBlob() {
        val (context, source, backup) = fresh(); val selected = seed(source, 1); val other = seed(source, 1)
        val bytes = byteArrayOf(11, 22, 33); val owner = source.messages(selected).first().second.id.value
        backup.attach("first", owner, "application/octet-stream", bytes); backup.attach("second", owner, "application/octet-stream", bytes)
        backup.attach("unrelated", source.messages(other).first().second.id.value, "application/octet-stream", bytes)
        val text = backup.exportConversation(selected); val payload = payloadOf(text)
        assertEquals(2, backup.preflight(text).attachments); assertEquals(bytes.size.toLong(), backup.preflight(text).blobBytes)
        assertEquals(1, payload.getJSONArray("blobs").length()); assertFalse(text.contains("unrelated"))
        val (_, _, importer) = fresh(); importer.importPackage(text)
        assertTrue(bytes.contentEquals(importer.attachment("first"))); assertTrue(bytes.contentEquals(importer.attachment("second")))
        val hash = payload.getJSONArray("blobs").getJSONObject(0).getString("sha256")
        assertTrue(File(context.filesDir, "neutral-context-blobs/$hash").delete())
        reject { backup.exportConversation(selected) }
    }
    fun testSingleConversationOwnByteBudgetStillRejectsBeforeReadingOversizedRow() {
        val (_, source, backup) = fresh(); val selected = seed(source, 1); val other = source.create().id
        val before = backup.exportConversation(selected)
        source.writableDatabase.execSQL("UPDATE conversations SET title=CAST(zeroblob(33554433) AS TEXT) WHERE id=?", arrayOf(other.value))
        source.writableDatabase.execSQL("UPDATE composer SET draft=CAST(zeroblob(33554433) AS TEXT) WHERE id=1")
        fun budgetReject(work: () -> Unit) {
            try { work(); fail("byte budget must reject before row read") }
            catch (failure: IllegalArgumentException) { assertEquals("备份超过32MiB上限", failure.message) }
        }
        assertEquals(before, backup.exportConversation(selected)); budgetReject { source.exportBackup() }
        source.writableDatabase.execSQL("UPDATE conversations SET title=CAST(zeroblob(33554433) AS TEXT) WHERE id=?", arrayOf(selected.value))
        budgetReject { source.exportConversationBackup(selected) }; budgetReject { backup.exportConversation(selected) }
    }

}
