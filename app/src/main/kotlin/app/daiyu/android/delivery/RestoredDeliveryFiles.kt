package app.daiyu.android.delivery

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.daiyu.android.backup.BackupDeliveryManifest
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.RetainedToolOutcomes
import java.io.FileDescriptor
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

/** The lookup key is an exact receipt occurrence, not a grant, a workspace path, or a tool outcome. */
internal data class DeliveryReceiptOwner(val conversation: String, val run: String, val message: String,
    val position: Int, val receiptKey: String)

internal fun deliveryReceiptKey(block: MessageBlock.Tool): String? {
    if (block.invocation.name != DELIVERY_TOOL) return null
    val result = block.result ?: return null
    if (result.isEmpty() || result.length > 32768) return null
    return deliveryKey(block.invocation.id.value, block.invocation.arguments, result)
}

internal fun deliveryFileKey(file: DeliveryFile) = deliveryKey(file.request.path, file.request.description,
    file.bytes.toString(), file.fingerprint)

private fun deliveryKey(vararg values: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (value in values) {
        // Length-prefixed UTF-16 code units: even malformed surrogate sequences cannot alias another key.
        val length = value.length
        for (shift in listOf(24, 16, 8, 0)) digest.update((length ushr shift).toByte())
        for (c in value) { digest.update((c.code ushr 8).toByte()); digest.update(c.code.toByte()) }
    }
    return deliveryHex(digest.digest())
}

private val sha256Pattern = Regex("[a-f0-9]{64}")
internal fun deliverySha256Syntax(text: String) = sha256Pattern.matches(text)
internal fun deliveryHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
    val hex = "0123456789abcdef"
    for (byte in bytes) { append(hex[(byte.toInt() ushr 4) and 15]); append(hex[byte.toInt() and 15]) }
}
internal fun activeDeliveryBackup(cancelled: () -> Boolean = { false }) {
    if (Thread.currentThread().isInterrupted || cancelled()) throw InterruptedException()
}

/** The raw package hash and the legacy root/path-bound receipt hash must both match. */
internal fun verifyDeliveryBytes(input: InputStream, file: DeliveryFile, root: String, sha256: String,
    output: OutputStream? = null, cancelled: () -> Boolean = { false }) {
    val sha = MessageDigest.getInstance("SHA-256")
    val fingerprint = MessageDigest.getInstance("SHA-256").apply { update(deliveryFingerprintPrefix(root, file.request.path)) }
    var remaining = file.bytes
    val buffer = ByteArray(64 * 1024)
    while (remaining > 0) {
        activeDeliveryBackup(cancelled)
        val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
        require(count > 0)
        sha.update(buffer, 0, count); fingerprint.update(buffer, 0, count)
        output?.write(buffer, 0, count)
        remaining -= count
    }
    activeDeliveryBackup(cancelled)
    require(input.read() == -1 && deliveryHex(sha.digest()) == sha256 && deliveryHex(fingerprint.digest()) == file.fingerprint) {
        "delivery_backup_original_mismatch"
    }
}

/** Only committed message-owned rows can make originals visible. The store is not a FileProvider root. */
internal class RestoredDeliveryFiles(private val context: Context) {
    data class Record(val fileKey: String, val fingerprintRoot: String, val sha256: String,
        val batch: String, val ordinal: Int)

    /** Attach inside the history import transaction, after its message rows are present. */
    class Pending internal constructor(private val store: RestoredDeliveryFiles, private val batch: String?,
        private val files: Map<String, Int>, private val entries: List<BackupDeliveryManifest.Entry>) {
        private var settled = false
        private var attached = false

        fun attach(db: SQLiteDatabase) {
            check(db.inTransaction() && !settled && !attached)
            attached = true
            if (entries.isEmpty()) return
            store.install(db)
            val checked = hashSetOf<Triple<String, String, String>>()
            entries.forEach { entry ->
                val owner = entry.owner
                if (checked.add(Triple(owner.message, owner.conversation, owner.run))) {
                    check(db.rawQuery("SELECT 1 FROM messages WHERE id=? AND conversation_id=? AND run_id=? AND role='assistant' AND status='COMPLETED'",
                        arrayOf(owner.message, owner.conversation, owner.run)).use { it.moveToFirst() })
                }
                db.insertOrThrow(TABLE, null, ContentValues().apply {
                    put("message_id", owner.message); put("conversation_id", owner.conversation); put("run_id", owner.run)
                    put("tool_position", owner.position); put("receipt_key", owner.receiptKey); put("file_key", deliveryFileKey(entry.file))
                    put("fingerprint_root", entry.root); put("sha256", entry.sha256); put("batch", checkNotNull(batch))
                    put("ordinal", files.getValue(entry.sha256))
                })
            }
        }

        /** Pass false only on a confirmed rollback/non-attempt. On unknown commit, keep the sealed bytes. */
        fun finish(keepFiles: Boolean) {
            check(!settled)
            settled = true
            if (!keepFiles && batch != null) store.remove(batch, files.values)
        }
    }

    fun prepare(manifest: BackupDeliveryManifest.Validated, open: (String) -> InputStream): Pending {
        if (manifest.entries.isEmpty()) return Pending(this, null, emptyMap(), emptyList())
        val batch = UUID.randomUUID().toString()
        val files = linkedMapOf<String, Int>()
        withRoot(create = true) { root ->
            Os.mkdir("$root/$batch", DIR_MODE)
            try {
                withBatch(root, batch) { directory ->
                    manifest.entries.forEach { entry ->
                        if (entry.sha256 in files) return@forEach
                        activeDeliveryBackup()
                        val ordinal = files.size
                        val fd = Os.open(leaf(directory, ordinal), OsConstants.O_WRONLY or OsConstants.O_CREAT or
                            OsConstants.O_EXCL or OsConstants.O_NOFOLLOW or closeOnExec, FILE_MODE)
                        files[entry.sha256] = ordinal
                        withFd(fd) {
                            ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(it)).use { output ->
                                open(entry.sha256).use { input ->
                                    verifyDeliveryBytes(input, entry.file, entry.root, entry.sha256, output)
                                }
                                Os.fchmod(fd, FILE_MODE)
                                Os.fsync(fd)
                            }
                        }
                    }
                    withDirectory(directory, followDescriptor = true) { Os.fsync(it.fileDescriptor) }
                }
                withDirectory(root, followDescriptor = true) { Os.fsync(it.fileDescriptor) }
            } catch (failure: Throwable) {
                try { remove(root, batch, files.values) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        return Pending(this, batch, files.toMap(), manifest.entries)
    }

    fun verify(db: SQLiteDatabase, manifest: BackupDeliveryManifest.Validated) {
        manifest.entries.groupBy { it.owner }.forEach { (owner, entries) ->
            val stored = records(db, owner).associateBy { it.fileKey }
            require(stored.keys == entries.map { deliveryFileKey(it.file) }.toSet())
            for (entry in entries) {
                val record = stored.getValue(deliveryFileKey(entry.file))
                require(record.sha256 == entry.sha256 && record.fingerprintRoot == entry.root)
                stage(record, entry.file, null) { false }
            }
        }
    }

    fun records(db: SQLiteDatabase, owner: DeliveryReceiptOwner): List<Record> {
        if (!installed(db)) return emptyList()
        return select(db, "d.conversation_id=? AND d.run_id=? AND d.message_id=? AND d.tool_position=? AND d.receipt_key=?",
            arrayOf(owner.conversation, owner.run, owner.message, owner.position.toString(), owner.receiptKey))
    }

    /** Worker-side, delivery-only rendering. Does not manufacture a runtime checkpoint or authorize any tool. */
    fun cardReceipts(db: SQLiteDatabase, source: RetainedToolOutcomes.Source): Map<RetainedToolOutcomes.Result, String> {
        if (source.status != RunStatus.COMPLETED || !installed(db)) return emptyMap()
        return buildMap {
            source.tools.forEachIndexed { position, block ->
                val key = deliveryReceiptKey(block) ?: return@forEachIndexed
                val owner = DeliveryReceiptOwner(source.conversation, source.run, source.message, position, key)
                val known = records(db, owner).mapTo(hashSetOf()) { it.fileKey }
                if (known.isEmpty()) return@forEachIndexed
                val files = DeliveryFiles.decode(checkNotNull(block.result)).filter { deliveryFileKey(it) in known }
                if (files.isNotEmpty()) put(RetainedToolOutcomes.Result(block.invocation, block.result, position), DeliveryFiles.encodeReceipt(files))
            }
        }
    }

    /** Card actions already have the active conversation and a file tuple from its card. */
    fun find(db: SQLiteDatabase, owner: String, file: DeliveryFile): Record? {
        if (!installed(db)) return null
        return select(db, "d.conversation_id=? AND d.file_key=?", arrayOf(owner, deliveryFileKey(file)), limit = true).firstOrNull()
    }

    fun checkSize(record: Record, file: DeliveryFile) = withOriginal(record, file) { _, _ -> true }

    fun stage(record: Record, file: DeliveryFile, output: OutputStream?, cancelled: () -> Boolean) {
        activeDeliveryBackup(cancelled)
        withOriginal(record, file) { input, _ ->
            verifyDeliveryBytes(input, file, record.fingerprintRoot, record.sha256, output, cancelled)
        }
    }

    private fun select(db: SQLiteDatabase, where: String, args: Array<String>, limit: Boolean = false): List<Record> =
        db.rawQuery("SELECT d.file_key,d.fingerprint_root,d.sha256,d.batch,d.ordinal FROM $TABLE d JOIN messages m ON " +
            "m.id=d.message_id AND m.conversation_id=d.conversation_id AND m.run_id=d.run_id " +
            "WHERE m.role='assistant' AND m.status='COMPLETED' AND $where" +
            (if (limit) " ORDER BY d.message_id,d.tool_position LIMIT 1" else ""), args).use { c ->
            buildList { while (c.moveToNext()) add(Record(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4))) }
        }

    private fun installed(db: SQLiteDatabase) = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
        arrayOf(TABLE)).use { it.moveToFirst() }

    private fun install(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
            message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
            conversation_id TEXT NOT NULL, run_id TEXT NOT NULL, tool_position INTEGER NOT NULL,
            receipt_key TEXT NOT NULL, file_key TEXT NOT NULL, fingerprint_root TEXT NOT NULL, sha256 TEXT NOT NULL,
            batch TEXT NOT NULL, ordinal INTEGER NOT NULL, PRIMARY KEY(message_id,tool_position,file_key))""")
        db.execSQL("CREATE INDEX IF NOT EXISTS ${TABLE}_card ON $TABLE(conversation_id,file_key)")
    }

    private fun <T> withOriginal(record: Record, file: DeliveryFile, action: (InputStream, Long) -> T): T {
        require(record.fileKey == deliveryFileKey(file) && deliverySha256Syntax(record.sha256))
        return withRoot(create = false) { root -> withBatch(root, record.batch) { directory ->
            withFd(Os.open(leaf(directory, record.ordinal), OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
                OsConstants.O_NONBLOCK or closeOnExec, 0)) { fd ->
                val before = Os.fstat(fd)
                fun verify(stat: android.system.StructStat) {
                    check(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L && stat.st_size == file.bytes &&
                        (stat.st_mode and 0x1ff) == FILE_MODE && stat.st_dev == before.st_dev && stat.st_ino == before.st_ino &&
                        stat.st_mtime == before.st_mtime && stat.st_ctime == before.st_ctime) { "delivery_backup_original_changed" }
                }
                verify(before)
                val result = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fd)).use { action(it, before.st_size) }
                verify(Os.fstat(fd))
                result
            }
        } }
    }

    private fun remove(batch: String, files: Collection<Int>) = withRoot(create = false) { remove(it, batch, files) }
    private fun remove(root: String, batch: String, files: Collection<Int>) {
        withBatch(root, batch) { directory -> files.forEach { Os.remove(leaf(directory, it)) } }
        Os.remove("$root/$batch")
    }

    private fun leaf(directory: String, ordinal: Int): String {
        require(ordinal in 0 until BackupDeliveryManifest.MAX_ROWS)
        return "$directory/original-$ordinal"
    }

    private fun <T> withRoot(create: Boolean, action: (String) -> T): T = withDirectory(context.noBackupFilesDir.path) { base ->
        val root = "/proc/self/fd/${base.fd}/$ROOT"
        if (create) try { Os.mkdir(root, DIR_MODE) } catch (e: ErrnoException) { if (e.errno != OsConstants.EEXIST) throw e }
        withDirectory(root, privateDirectory = true) { action("/proc/self/fd/${it.fd}") }
    }

    private fun <T> withBatch(root: String, batch: String, action: (String) -> T): T {
        require(batch.matches(BATCH))
        return withDirectory("$root/$batch", privateDirectory = true) { action("/proc/self/fd/${it.fd}") }
    }

    private fun <T> withDirectory(path: String, followDescriptor: Boolean = false, privateDirectory: Boolean = false,
        action: (ParcelFileDescriptor) -> T): T {
        val flags = OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or closeOnExec
        return withFd(Os.open(path, flags or (if (followDescriptor) 0 else OsConstants.O_NOFOLLOW), 0)) { fd ->
            check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
            if (privateDirectory) check((Os.fstat(fd).st_mode and 0x1ff) == DIR_MODE) { "delivery_backup_directory_changed" }
            ParcelFileDescriptor.dup(fd).use(action)
        }
    }

    private inline fun <T> withFd(fd: FileDescriptor, action: (FileDescriptor) -> T): T =
        try { action(fd) } finally { Os.close(fd) }

    companion object {
        private const val TABLE = "restored_delivery_files_v1"
        private const val ROOT = "restored-deliveries-v1"
        private const val DIR_MODE = 0x1c0 // 0700
        // O_CLOEXEC is public in OsConstants only from API 27. Set the same
        // Linux open flag atomically on API 26 as the terminal file readers do.
        private val closeOnExec = if (android.os.Build.VERSION.SDK_INT >= 27) OsConstants.O_CLOEXEC else 0x80000
        private const val FILE_MODE = 0x100 // 0400
        private val BATCH = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    }
}
