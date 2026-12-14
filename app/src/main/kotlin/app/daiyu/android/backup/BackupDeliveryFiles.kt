package app.daiyu.android.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.system.ErrnoException
import app.daiyu.android.delivery.*
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.runtime.ToolDisposition
import app.daiyu.android.storage.CheckpointDisplayEvidence
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.workspace.ConversationWorkspaceRun
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.UncheckedIOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** Worker-only. A text backup alone is never authority to open a live workspace. */
internal class BackupDeliveryFiles(private val context: Context) {
    private var database: ConversationDatabase? = null
    private var freeze: ((ConversationId) -> ConversationWorkspaceRun)? = null

    fun withExportWorkspace(database: ConversationDatabase, freeze: (ConversationId) -> ConversationWorkspaceRun) = apply {
        this.database = database
        this.freeze = freeze
    }

    /** Byte-array compatibility adapter. Prefer collectStaged for the large-package path. */
    fun collect(messages: JSONArray, include: (String, ByteArray) -> Unit): JSONArray =
        collectStaged(messages) { hash, file -> include(hash, file.readBytes()) }

    /** The already verified, operation-owned file is valid only during include. Consume it synchronously. */
    fun collectStaged(messages: JSONArray, include: (String, File) -> Unit): JSONArray {
        val manifest = JSONArray()
        val included = mutableMapOf<String, Long>()
        var total = 0L
        val evidenceBudget = CheckpointDisplayEvidence.LegacyBudget()
        val restored = RestoredDeliveryFiles(context)
        for (message in BackupDeliveryManifest.sources(messages)) {
            activeDeliveryBackup()
            if (message.calls.isEmpty()) continue
            val db = requireNotNull(database) { "delivery_backup_workspace_not_connected" }.readableDatabase
            check(!db.inTransaction())
            val local = unavailable { CheckpointDisplayEvidence.read(db, message.source, evidenceBudget) }?.outcomes.orEmpty()
            val sources = message.calls.map { call ->
                call to restored.records(db, call.owner).associateBy { it.fileKey }
            }
            val hasLive = sources.any { (call, archived) -> local[call.evidence] == ToolDisposition.SUCCEEDED &&
                call.files.any { it.bytes <= MAX_FILE_BYTES && deliveryFileKey(it) !in archived } }
            // No workspace is resolved for imported-only, unconfirmed, or oversize receipts.
            val run = if (hasLive) unavailable { checkNotNull(freeze).invoke(ConversationId(message.source.conversation)) } else null
            try {
                val live = run?.resolved?.let { resolved -> unavailable {
                    val reader = DeliveryFiles(context.filesDir, resolved.hostDirectory)
                    // Legacy private descriptions may resolve anywhere under filesDir. Export is narrower.
                    check(resolved.rootfs != null || reader.fingerprintRoot.substringBefore('/') == "workspace")
                    reader
                } }
                for ((call, archived) in sources) for (file in call.files) {
                    activeDeliveryBackup()
                    if (file.bytes > MAX_FILE_BYTES) continue
                    val saved = archived[deliveryFileKey(file)]
                    if (saved == null && (live == null || local[call.evidence] != ToolDisposition.SUCCEEDED)) continue
                    val root = saved?.fingerprintRoot ?: checkNotNull(live).fingerprintRoot
                    // Check representability before reading even one byte.
                    if (!BackupDeliveryManifest.validRoot(root)) continue
                    val stage = File.createTempFile("delivery-export-", ".stage", context.cacheDir)
                    try {
                        val sha = MessageDigest.getInstance("SHA-256")
                        val verified = DigestOutputStream(stage.outputStream(), sha).use { output ->
                            if (saved != null) {
                                // A previously imported original is not workspace authority. Reverify isolated bytes.
                                restored.stage(saved, file, output) { false }
                                true
                            } else unavailable {
                                checkNotNull(live).stage(file, object : OutputStream() {
                                    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                                    override fun write(b: ByteArray, off: Int, len: Int) {
                                        try { output.write(b, off, len) } catch (e: IOException) { throw UncheckedIOException(e) }
                                    }
                                }) { false }
                                true
                            } ?: false
                        }
                        if (!verified) continue
                        val hash = deliveryHex(sha.digest())
                        val previous = included.putIfAbsent(hash, file.bytes)
                        require(previous == null || previous == file.bytes)
                        require(manifest.length() < BackupDeliveryManifest.MAX_ROWS) { "delivery_backup_too_many_entries" }
                        if (previous == null) {
                            total += file.bytes
                            require(total <= MAX_PACKAGE_BYTES) { "delivery_backup_too_large" }
                            include(hash, stage)
                        }
                        manifest.put(BackupDeliveryManifest.encode(call, file, root, hash))
                    } finally { check(stage.delete()) { "delivery_backup_staging_cleanup_failed" } }
                }
            } finally { run?.close() }
        }
        return manifest
    }

    /** No disk writes. Pass blob-table sizes and the spool's streaming reader after outer validation. */
    fun validate(section: JSONArray?, messages: JSONArray, blobSizes: Map<String, Long>,
        openOriginal: (String) -> InputStream): BackupDeliveryManifest.Validated {
        val manifest = BackupDeliveryManifest.decode(section, messages, blobSizes)
        manifest.verifications.forEach { entry ->
            openOriginal(entry.sha256).use { verifyDeliveryBytes(it, entry.file, entry.root, entry.sha256) }
        }
        return manifest
    }

    /** Stages into noBackupFilesDir, never a workspace. No rows become readable until attach's SQL commits. */
    fun restore(manifest: BackupDeliveryManifest.Validated, openOriginal: (String) -> InputStream): RestoredDeliveryFiles.Pending =
        RestoredDeliveryFiles(context).prepare(manifest, openOriginal)

    fun verifyRestored(db: SQLiteDatabase, manifest: BackupDeliveryManifest.Validated) =
        RestoredDeliveryFiles(context).verify(db, manifest)

    private inline fun <T> unavailable(block: () -> T): T? = try { block() }
    catch (e: InterruptedException) { throw e }
    catch (e: CancellationException) { throw e }
    catch (_: IllegalArgumentException) { null }
    catch (_: IllegalStateException) { null }
    catch (_: SecurityException) { null }
    catch (_: IOException) { null }
    catch (_: ErrnoException) { null }

    companion object {
        const val FIELD = "delivery_files"
        const val MAX_FILE_BYTES = 96L * 1024 * 1024
        const val MAX_PACKAGE_BYTES = 512L * 1024 * 1024
    }
}
