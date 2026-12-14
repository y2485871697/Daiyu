package app.daiyu.android.backup

import android.content.ContextWrapper
import android.system.Os
import android.system.ErrnoException
import android.system.OsConstants
import android.test.InstrumentationTestCase
import app.daiyu.android.delivery.*
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.storage.CheckpointDisplayEvidence
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.storage.RunCheckpointCodec
import app.daiyu.android.testContext
import app.daiyu.android.workspace.ConversationWorkspaceAccess
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@Suppress("DEPRECATION")
class BackupDeliveryFilesTest : InstrumentationTestCase() {
    private inner class Fixture : AutoCloseable {
        val root = java.nio.file.Files.createTempDirectory(instrumentation.targetContext.cacheDir.toPath(), "delivery-backup-").toFile()
        val base = testContext(instrumentation.targetContext, "delivery-backup-${UUID.randomUUID()}-")
        val context = object : ContextWrapper(base) {
            override fun getFilesDir() = File(root, "files").apply { if (!isDirectory) check(mkdir()) }
            override fun getNoBackupFilesDir() = File(root, "no-backup").apply { if (!isDirectory) check(mkdir()) }
        }
        val db = ConversationDatabase(context)
        val workspace = File(context.filesDir, "workspace").apply { check(mkdir()) }
        val adapter = BackupDeliveryFiles(context)
        var freezes = 0
        init {
            adapter.withExportWorkspace(db) { owner ->
                freezes++
                ConversationWorkspaceAccess(context) { null }.freezeExistingForDeliveryBackup(db.workspaceBinding(owner))
            }
        }
        override fun close() {
            db.close(); context.deleteDatabase("conversations.db"); root.deleteRecursively()
        }
    }

    private fun Fixture.persist(receipt: String, disposition: ToolDisposition?): Message {
        val id = db.create("default").id
        val call = ToolInvocation(ToolCallId("deliver-$id"), DELIVERY_TOOL, """{"files":[{"path":"do-not-open.txt"}]}""")
        val running = Message(MessageId("assistant-$id"), id, RunId("run-$id"), "assistant", emptyList(), RunStatus.RUNNING)
        db.send(Message(MessageId("user-$id"), id, running.runId, "user", listOf(MessageBlock.Text("q", "question")), RunStatus.COMPLETED), running)
        val complete = running.copy(status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Tool(call, receipt)))
        db.save(complete)
        if (disposition != null) {
            val checkpoint = RunCheckpoint(complete, emptyList(), ExecutionPhase.TERMINAL,
                tools = listOf(ToolRecord(call, disposition, receipt)), owner = "owner-$id", revision = 1)
            val sql = db.writableDatabase
            sql.beginTransaction()
            try {
                sql.execSQL("INSERT INTO runtime_checkpoints(message_id,conversation_id,run_id,owner,revision,phase,process_owner,payload) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf<Any>(complete.id.value, id.value, complete.runId.value, checkpoint.owner, 1, "TERMINAL", "process", RunCheckpointCodec.encode(checkpoint)))
                CheckpointDisplayEvidence.write(sql, checkpoint, null)
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
        }
        return complete
    }

    private fun rows(text: String): JSONArray = JSONObject(JSONObject(text).getString("payload")).getJSONArray("messages")
    private fun sha(bytes: ByteArray) = deliveryHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun rejects(block: () -> Unit) { try { block() } catch (_: Exception) { return }; fail("expected rejection") }

    fun testExportUsesConfirmedReceiptNotArgumentsAndSkipsChangedAndLinks() = Fixture().use { f ->
        val paths = listOf("pub.txt", "changed.txt", "link.txt", "hard.txt", "sub/doc.txt")
        File(f.workspace, "sub").mkdir()
        paths.forEach { File(f.workspace, it).writeText(it) }
        File(f.workspace, "do-not-open.txt").writeText("private")
        val raw = DeliveryFiles(f.context.filesDir, f.workspace).register(paths.map { DeliveryRequest(it, "") }) { false }
        f.persist(raw, null)
        f.persist(raw, ToolDisposition.FAILED)
        f.persist(raw, ToolDisposition.SUCCEEDED)
        File(f.workspace, "changed.txt").writeText("CHANGED.TXT") // same size, wrong fingerprint
        val outside = File(f.context.filesDir, "outside").apply { mkdir() }
        File(outside, "doc.txt").writeText("sub/doc.txt") // matching size and fingerprint after hashing the receipt path
        val secret = File(outside, "same").apply { writeText("link.txt") }
        check(File(f.workspace, "link.txt").delete())
        Os.symlink(secret.path, File(f.workspace, "link.txt").path)
        val hard = File(outside, "hard").apply { writeText("hard.txt") }
        check(File(f.workspace, "hard.txt").delete())
        val alias = File(f.workspace, "hard.txt")
        try {
            Os.link(hard.path, alias.path)
            assertTrue(Os.stat(alias.path).st_nlink > 1L)
        } catch (denied: ErrnoException) {
            // Some Android app domains prohibit link(2). Leave this receipt missing;
            // keep exercising both symlinks, changed content and the verified original.
            if (denied.errno != OsConstants.EACCES && denied.errno != OsConstants.EPERM) throw denied
            assertFalse(alias.exists())
            android.util.Log.i("DeliveryBackupTest", "hardlink fixture denied errno=${denied.errno}")
        }
        check(File(f.workspace, "sub").deleteRecursively())
        Os.symlink(outside.path, File(f.workspace, "sub").path)
        val included = mutableMapOf<String, ByteArray>()
        val manifest = f.adapter.collect(rows(f.db.exportBackup())) { hash, bytes -> included[hash] = bytes }
        assertEquals(1, f.freezes)
        assertEquals(1, manifest.length())
        assertEquals("pub.txt", manifest.getJSONObject(0).getString("path"))
        assertEquals(listOf("pub.txt"), included.values.map { it.toString(Charsets.UTF_8) })
    }

    fun testRestoreIsPrivateTransactionalScopedAndDoesNotFallThroughOnTamper() = Fixture().use { source ->
        val name = "nested/index.html"
        val live = File(source.workspace, name).apply { parentFile!!.mkdir(); writeText("<h1>original</h1>") }
        val bytes = live.readBytes()
        val receipt = DeliveryFiles(source.context.filesDir, source.workspace).register(listOf(DeliveryRequest(name, ""))) { false }
        val owner = source.persist(receipt, ToolDisposition.SUCCEEDED)
        val text = source.db.exportBackup()
        val messages = rows(text)
        val manifest = source.adapter.collect(messages) { hash, content -> assertEquals(sha(bytes), hash); assertTrue(bytes.contentEquals(content)) }
        val hash = sha(bytes)
        Fixture().use { target ->
            val colliding = File(target.workspace, name).apply { parentFile!!.mkdir(); writeText("keep existing workspace") }
            val file = DeliveryFiles.decode(receipt).single()
            val archived = RestoredDeliveryFiles(target.context)
            target.db.importBackup(text)
            assertEquals(0, target.adapter.collect(messages) { _, _ -> fail("imported text is not live workspace authority") }.length())
            assertEquals(0, target.freezes)
            val validated = target.adapter.validate(manifest, messages, mapOf(hash to bytes.size.toLong())) { bytes.inputStream() }
            val sql = target.db.writableDatabase
            target.adapter.restore(validated) { bytes.inputStream() }.let { pending ->
                sql.beginTransaction()
                try { pending.attach(sql) } finally { sql.endTransaction() }
                pending.finish(keepFiles = false)
            }
            assertNull(archived.find(sql, owner.conversationId.value, file))
            target.adapter.restore(validated) { bytes.inputStream() }.let { pending ->
                sql.beginTransaction()
                try { pending.attach(sql); sql.setTransactionSuccessful() } finally { sql.endTransaction() }
                pending.finish(keepFiles = true)
            }
            val record = checkNotNull(archived.find(sql, owner.conversationId.value, file))
            assertNull(archived.find(sql, "other-conversation", file))
            val staged = ByteArrayOutputStream()
            archived.stage(record, file, staged) { false } // the same verified stage surface used for preview/save
            assertTrue(bytes.contentEquals(staged.toByteArray()))
            assertEquals("keep existing workspace", colliding.readText())
            assertEquals(1, target.adapter.collect(messages) { _, content -> assertTrue(content.contentEquals(bytes)) }.length())
            assertEquals(0, target.freezes)
            val indexed = BackupDeliveryManifest.sources(messages).single { it.calls.isNotEmpty() }
            assertEquals(listOf(file), DeliveryFiles.decode(archived.cardReceipts(sql, indexed.source).values.single()))
            val wrongBlock = indexed.source.tools.single().let { it.copy(invocation = it.invocation.copy(arguments = "{}")) }
            assertTrue(archived.cardReceipts(sql, indexed.source.copy(tools = listOf(wrongBlock))).isEmpty())
            val stored = File(target.context.noBackupFilesDir, "restored-deliveries-v1/${record.batch}/original-${record.ordinal}")
            assertEquals(0x100, Os.stat(stored.path).st_mode and 0x1ff)
            check(stored.delete())
            Os.symlink(colliding.path, stored.path)
            rejects { archived.stage(record, file, ByteArrayOutputStream()) { false } }
        }
    }

    fun testSelectedPortableDeliveryOpensFromRestoredCardWithoutWorkspaceAccess() {
        Fixture().use { source ->
            val file = File(source.workspace, "report.txt").apply { writeText("original report") }
            val raw = DeliveryFiles(source.context.filesDir, source.workspace)
                .register(listOf(DeliveryRequest(file.name, "report"))) { false }
            val message = source.persist(raw, ToolDisposition.SUCCEEDED)
            val export = NeutralBackupService(source.context, source.db).withDeliveryFiles(source.adapter)
            export.prepareConversationsExport(listOf(message.conversationId), portable = true).use { prepared ->
                assertEquals(0, prepared.omittedDeliveries)
                assertTrue(file.delete())
                Fixture().use { target ->
                    val service = NeutralBackupService(target.context, target.db).withDeliveryFiles(target.adapter)
                    fun restore() = service.importPackageFrom { prepared.file.inputStream() }
                    assertEquals(1, restore().inventory.attachments)
                    assertTrue(restore().alreadyImported)
                    val messages = target.db.messages(message.conversationId).map { it.second }
                    val answer = messages.single { it.id == message.id }
                    val block = answer.blocks.single() as MessageBlock.Tool
                    val snapshot = app.daiyu.android.ui.RetainedToolOutcomes.Snapshot.read(target.db, messages)
                    val receipt = checkNotNull(snapshot.projectionReader()(answer, block)?.restoredDelivery)
                    val entry = DeliveryFiles.decode(receipt).single()
                    val store = target.db.restoredDeliveries
                    val record = checkNotNull(store.find(target.db.readableDatabase, message.conversationId.value, entry))
                    val output = ByteArrayOutputStream()
                    store.stage(record, entry, output) { false }
                    assertEquals("original report", output.toString("UTF-8"))
                    assertFalse(File(target.workspace, file.name).exists())
                    assertEquals(0, target.freezes)
                }
            }
        }
    }

    fun testValidateRejectsUnboundPathDuplicateOwnerAndWrongFingerprints() = Fixture().use { f ->
        val live = File(f.workspace, "out.txt").apply { writeText("original") }
        val bytes = live.readBytes()
        val raw = DeliveryFiles(f.context.filesDir, f.workspace).register(listOf(DeliveryRequest(live.name, ""))) { false }
        f.persist(raw, ToolDisposition.SUCCEEDED)
        val messages = rows(f.db.exportBackup())
        val manifest = f.adapter.collect(messages) { _, _ -> }
        val hash = sha(bytes)
        val sizes = mapOf(hash to bytes.size.toLong())
        val good = manifest.getJSONObject(0)
        fun changed(field: String, value: Any) = JSONArray().put(JSONObject(good.toString()).put(field, value))
        val tooMany = JSONArray().put(good).put(good)
        listOf(changed("path", "../out.txt"), changed("path", "do-not-open.txt"), changed("tool_position", 1),
            changed("fingerprint_root", "workspace/elsewhere"), changed("fingerprint_root", "/workspace"),
            changed("message_id", "other"), changed("sha256", "a".repeat(64)), tooMany).forEach { bad ->
            rejects { f.adapter.validate(bad, messages, sizes) { bytes.inputStream() } }
        }
        rejects { f.adapter.validate(manifest, messages, sizes) { "modified".byteInputStream() } }
        rejects { f.adapter.validate(manifest, messages, mapOf(hash to bytes.size + 1L)) { bytes.inputStream() } }
        assertTrue(f.adapter.validate(null, messages, emptyMap()) { error("legacy must not open blobs") }.entries.isEmpty())
        assertFalse(File(f.context.noBackupFilesDir, "restored-deliveries-v1").exists())
    }

}
