package app.daiyu.android.terminal

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID

/** Worker-only, read-only evidence, NOT a Registry/session/authorization factory.
 * The host supplies an already trusted conversation owner; disk metadata cannot select an owner,
 * executable, PID, storage root or a control operation. No directory creation, probes or journal writes.
 */
internal class TerminalJobHistoryReader(
    filesDir: File,
    // Explicit JVM format-fixture seam. Production always uses Android descriptors below.
    private val directoryOpener: ((File) -> Directory?)? = null
) {
    constructor(context: Context) : this(context.applicationContext.filesDir)
    private val files = filesDir.canonicalFile

    /** Deterministic device-test boundaries, not a path/owner/authorization input. */
    internal var afterFilesOpened: (() -> Unit)? = null
    internal var afterRootOpened: (() -> Unit)? = null
    internal var beforeLeafOpened: ((String) -> Unit)? = null
    internal var afterLeafOpened: ((String) -> Unit)? = null

    internal data class Slice(val bytes: ByteArray, val size: Long)
    internal interface Directory : Closeable {
        fun names(): DirectoryStream<Path>
        /** null means ENOENT only; links, special files and all other errors must throw. */
        fun read(name: String, offset: Long, limit: Int, maxSize: Int): Slice?
        fun journal(scope: String): Slice? = null
    }

    data class Record(val jobId: String, val owner: String, val scope: String,
        val sessionId: String, val mode: String, val backend: String, val command: String? = null,
        val exitCode: Int? = null, val scopeDrainRequired: Boolean = false, val unknownReason: String? = null) {
        val state: String get() = if (exitCode != null) "exited" else "unknown_after_process_restart"
    }
    data class Scan(val records: List<Record>, val skipped: Int = 0, val error: String? = null)

    fun list(owner: String): Scan {
        requireOwner(owner)
        var skipped = 0
        return try {
            val directory = openDirectory() ?: return Scan(emptyList())
            directory.use {
                val records = mutableListOf<Record>()
                val journals = mutableMapOf<String, JSONObject?>()
                directory.names().use { entries ->
                    for (entry in entries) {
                        val name = entry.fileName.toString()
                        if (!name.endsWith(".json")) continue
                        try {
                            val id = name.removeSuffix(".json")
                            requireUuid(id)
                            val record = readRecord(directory, id, owner, journals)
                            if (record != null) {
                                records.add(record)
                            }
                        } catch (_: Exception) { skipped++ }
                    }
                }
                Scan(records.sortedBy { it.jobId }, skipped)
            }
        } catch (_: Exception) { Scan(emptyList(), skipped, "job_history_unavailable") }
    }

    /** One pinned traversal per terminal page. Publish continuously, independent of scrolling.
     * Cancellation unwinds both use blocks, including during publication.
     * Hints are IDs only; even a recent job must pass the ordinary owner and evidence checks. */
    suspend fun batches(owner: String, excluded: Set<String>, admit: () -> Boolean,
        publish: suspend (List<Record>) -> Unit) {
        requireOwner(owner)
        val context = kotlin.coroutines.coroutineContext
        fun checkActive() {
            context.ensureActive()
            check(admit())
        }
        checkActive()
        val directory = openDirectory() ?: return
        directory.use {
            val seen = excluded.toMutableSet()
            val pending = ArrayList<Record>(BATCH_SIZE)
            val journals = mutableMapOf<String, JSONObject?>()
            var examined = 0
            var first = true
            suspend fun flush() {
                journals.clear()
                examined = 0
                if (pending.isEmpty()) return
                checkActive()
                val batch = pending.toList()
                pending.clear()
                publish(batch)
                if (first) TerminalJobHints.rememberFirst(owner, batch)
                first = false
                checkActive()
            }
            suspend fun consider(id: String) {
                if (id in seen) return
                val record = try { readRecord(directory, id, owner, journals) } catch (_: Exception) { null }
                if (record != null) {
                    seen.add(id)
                    pending.add(record)
                }
                // Avoid retaining several large legacy journals during the scan.
                if (journals.size > 1) journals.clear()
                if (++examined >= 128 || pending.size == BATCH_SIZE) flush()
            }
            for (id in TerminalJobHints.recent(owner)) {
                checkActive()
                consider(id)
            }
            flush()
            directory.names().use { entries ->
                for (entry in entries) {
                    checkActive()
                    val name = entry.fileName.toString()
                    if (name.endsWith(".json")) consider(name.removeSuffix(".json"))
                }
            }
            flush()
        }
    }

    /** Exact-ID lookup for a trusted conversation, without listing other jobs or opening their logs. */
    fun pageById(owner: String, id: String, offset: Long = 0, limit: Int = 16384): JSONObject? {
        requireOwner(owner)
        require(offset >= 0 && limit in 1..MAX_PAGE_BYTES)
        return try {
            requireUuid(id)
            val record = openDirectory()?.use { directory ->
                readRecord(directory, id, owner, mutableMapOf())
            } ?: return null
            page(owner, record, offset, limit).takeIf { it.optBoolean("ok") }
        } catch (_: Exception) { null }
    }

    /** Revalidate the exact original locator and owner on EVERY page. Bytes, not characters,
     * define offsets; stdout_base64 preserves UTF-8 split across page boundaries losslessly. */
    fun page(owner: String, original: Record, offset: Long = 0, limit: Int = 16384): JSONObject {
        requireOwner(owner)
        require(original.owner == owner)
        requireUuid(original.jobId)
        require(offset >= 0 && limit in 1..MAX_PAGE_BYTES)
        return try {
            val directory = checkNotNull(openDirectory())
            directory.use {
                val page = JSONObject()
                val current = checkNotNull(readRecord(directory, original.jobId, owner, mutableMapOf(), page))
                check(current.copy(exitCode = null, unknownReason = null) == original.copy(exitCode = null, unknownReason = null))
                check(original.exitCode == null || current.exitCode == original.exitCode)
                val log = directory.read("${original.jobId}.log", offset, limit, MAX_LOG_BYTES)
                if (log == null) require(offset == 0L)
                val bytes = log?.bytes ?: ByteArray(0)
                val size = log?.size ?: 0L
                val retained = TerminalRegistry.retainedCommandState(files, current)
                page.put("ok", true).put("job_id", original.jobId).put("backend", original.backend)
                    .put("scope", original.scope).put("mode", original.mode).put("history_read_only", true)
                    .put("state", retained ?: current.state).put("execution", if (current.exitCode != null) "executed" else "unknown")
                    .put("exit_code", current.exitCode ?: JSONObject.NULL)
                    .put("unknown_reason", current.unknownReason ?: if (current.exitCode == null) "historical_exit_receipt_missing" else null)
                    .put("live_handle_available", false)
                    .apply {
                        if (retained != null) put("physical_drain_confirmed", retained == "exited")
                            .put("replay_allowed", false).put("snapshot_only", true)
                    }
                    .put("stdout", String(bytes, Charsets.UTF_8))
                    .put("stdout_base64", java.util.Base64.getEncoder().encodeToString(bytes))
                    .put("offset", offset).put("next_offset", offset + bytes.size).put("has_more", offset + bytes.size < size)
                    .put("total_bytes", size).put("log_available", log != null)
            }
        } catch (_: Exception) {
            JSONObject().put("ok", false).put("error", "job_history_unavailable")
                .put("state", "unknown_after_process_restart").put("execution", "unknown").put("exit_code", JSONObject.NULL)
        }
    }

    private fun openDirectory(): Directory? {
        if (directoryOpener != null) return directoryOpener.invoke(files)
        // filesDir is the host's trusted canonical anchor. Every untrusted child is opened relative
        // to a held descriptor, never by reopening a checked pathname. Keep both directories pinned
        // until the complete scan/page has finished (including metadata and log reads).
        val anchor = openDescriptor(files.path, directory = true)
        var root: ParcelFileDescriptor? = null
        var transferred = false
        try {
            afterFilesOpened?.invoke()
            root = try { openDescriptor("/proc/self/fd/${anchor.fd}/terminal-jobs", directory = true) }
            catch (error: ErrnoException) {
                if (error.errno == OsConstants.ENOENT) return null
                throw error
            }
            afterRootOpened?.invoke()
            val result = PinnedDirectory(anchor, checkNotNull(root))
            transferred = true
            return result
        } finally {
            if (!transferred) { try { root?.close() } finally { anchor.close() } }
        }
    }

    private inner class PinnedDirectory(
        private val anchor: ParcelFileDescriptor,
        private val root: ParcelFileDescriptor
    ) : Directory {
        private val path: Path get() = Paths.get("/proc/self/fd/${root.fd}")
        override fun names(): DirectoryStream<Path> = Files.newDirectoryStream(path)
        override fun read(name: String, offset: Long, limit: Int, maxSize: Int): Slice? =
            readLeaf(path.toString(), name, offset, limit, maxSize)
        override fun journal(scope: String): Slice? {
            requireOwner(scope)
            val journal = try { openDescriptor("/proc/self/fd/${anchor.fd}/terminal-journal", directory = true) }
            catch (error: ErrnoException) {
                if (error.errno == OsConstants.ENOENT) return null
                throw error
            }
            return journal.use {
                readLeaf("/proc/self/fd/${journal.fd}", "$scope.json", 0, MAX_JOURNAL_BYTES, MAX_JOURNAL_BYTES)
            }
        }
        private fun readLeaf(parent: String, name: String, offset: Long, limit: Int, maxSize: Int): Slice? {
            require(name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name)
            beforeLeafOpened?.invoke(name)
            val leaf = try { openDescriptor("$parent/$name", directory = false) }
            catch (error: ErrnoException) {
                if (error.errno == OsConstants.ENOENT) return null
                throw error
            }
            leaf.use {
                afterLeafOpened?.invoke(name)
                val fd = leaf.fileDescriptor
                val size = Os.fstat(fd).st_size
                require(size in 0..maxSize.toLong() && offset in 0..size)
                val bytes = ByteArray(minOf(limit.toLong(), size - offset).toInt())
                Os.lseek(fd, offset, OsConstants.SEEK_SET)
                var consumed = 0
                while (consumed < bytes.size) {
                    val count = Os.read(fd, bytes, consumed, bytes.size - consumed)
                    check(count > 0)
                    consumed += count
                }
                check(Os.fstat(fd).st_size == size)
                return Slice(bytes, size)
            }
        }
        override fun close() { try { root.close() } finally { anchor.close() } }
    }

    /** Same descriptor admission pattern as TerminalPaths.openDescriptor. NONBLOCK is essential:
     * a FIFO substituted immediately before open must be rejected by fstat, not block in open.
     * /proc/self/fd is only used to address our held parent; NOFOLLOW applies to each child.
     */
    private fun openDescriptor(path: String, directory: Boolean): ParcelFileDescriptor {
        val flags = OsConstants.O_RDONLY or LINUX_O_CLOEXEC or OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK
        val raw = Os.open(path, flags, 0)
        var adopted: ParcelFileDescriptor? = null
        try {
            val stat = Os.fstat(raw)
            check(if (directory) OsConstants.S_ISDIR(stat.st_mode) else OsConstants.S_ISREG(stat.st_mode))
            val duplicate = if (android.os.Build.VERSION.SDK_INT >= 30) {
                Os.fcntlInt(raw, LINUX_F_DUPFD_CLOEXEC, 0)
            } else {
                Os::class.java.getMethod("fcntlInt", java.io.FileDescriptor::class.java,
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(null, raw, LINUX_F_DUPFD_CLOEXEC, 0) as Int
            }
            return ParcelFileDescriptor.adoptFd(duplicate).also { adopted = it }
        } finally {
            try { Os.close(raw) } catch (failure: Exception) {
                try { adopted?.close() } catch (close: Exception) { failure.addSuppressed(close) }
                throw failure
            }
        }
    }

    private fun readRecord(directory: Directory, id: String, owner: String,
        journals: MutableMap<String, JSONObject?>, page: JSONObject? = null): Record? {
        requireUuid(id)
        val data = checkNotNull(directory.read("$id.json", 0, MAX_METADATA_BYTES, MAX_METADATA_BYTES))
        require(data.size in 1..MAX_METADATA_BYTES.toLong() && data.bytes.size.toLong() == data.size)
        val json = JSONObject(String(data.bytes, Charsets.UTF_8))
        fun field(key: String): String = (json.get(key) as? String) ?: error("invalid_history_field")
        require(field("job_id") == id)
        val recordedOwner = field("owner")
        requireOwner(recordedOwner)
        if (recordedOwner != owner) return null
        val scope = field("scope").also(::requireOwner)
        val session = field("session_id").also(::requireUuid)
        val mode = field("mode").also { require(it in setOf("sync", "async", "daemon")) }
        val backend = field("backend").also { require(it.isNotBlank() && it.length <= 256 && it.none { c -> c.isISOControl() }) }
        // Legacy state, exit_code, PID and process_start never restore live evidence or control authority.
        val command = if (json.has("command")) field("command").also {
            require(it.isNotBlank() && it.length <= 2048 && '\u0000' !in it)
        } else null
        val record = Record(id, recordedOwner, scope, session, mode, backend, command,
            scopeDrainRequired = TerminalJobCompletionEvidence.scopeDrainRequired(json, backend),
            unknownReason = app.daiyu.android.domain.TerminalUnknownDiagnostic.validatedReason(json.optString("unknown_reason")))
        // Project only on a page read; do not retain target data for every job in list().
        page?.putRecordedIdentity(json)
        val completed = TerminalJobCompletionEvidence.persisted(json.optJSONObject("completion"), record)
        if (completed != null) return record.copy(exitCode = completed)
        if (!journals.containsKey(scope)) {
            journals[scope] = runCatching {
                directory.journal(scope)?.let { journal ->
                    require(journal.size in 1..MAX_JOURNAL_BYTES.toLong() && journal.bytes.size.toLong() == journal.size)
                    JSONObject(String(journal.bytes, Charsets.UTF_8))
                }
            }.getOrNull()
        }
        return record.copy(exitCode = TerminalJobCompletionEvidence.committed(journals[scope], record))
    }
    private fun requireOwner(owner: String) { require(owner.matches(OWNER_PATTERN)) }
    private fun requireUuid(id: String) { require(UUID.fromString(id).toString() == id) }

    companion object {
        const val BATCH_SIZE = 32
        private val OWNER_PATTERN = Regex("[A-Za-z0-9_-]{1,128}")
        private const val LINUX_O_CLOEXEC = 0x80000
        private const val LINUX_F_DUPFD_CLOEXEC = 1030
        // Bounds only the legacy fallback read; never consulted for command admission.
        const val MAX_JOURNAL_BYTES = 4 * 1024 * 1024
        const val MAX_METADATA_BYTES = 16384
        const val MAX_LOG_BYTES = 262144
        const val MAX_PAGE_BYTES = 65536
    }
}

/** Display evidence only. Never infer identity from settings, output, or the process reading the log. */
internal fun JSONObject.putRecordedIdentity(record: JSONObject) {
    fun uid(key: String): Int? {
        val value = record.opt(key)
        if (value !is Int && value !is Long) return null
        return (value as Number).toLong().takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
    }
    val linux = when (record.opt("backend")) {
        "linux:debian", "linux:alpine" -> true
        "android" -> false
        else -> return
    }
    val uid = uid("uid")
    val guest = uid("guest_uid")
    val root = record.opt("root") as? Boolean
    val host = record.opt("host_root") as? Boolean
    // Dropping just one malformed field could make the other look authoritative.
    if ((!record.isNull("uid") && uid == null) || (!record.isNull("guest_uid") && guest == null) ||
        (!record.isNull("root") && root == null) || (!record.isNull("host_root") && host == null)) return
    if (root != null && host != null && root != host) return
    if (linux) {
        if (uid != null && guest != null && uid != guest) return
    } else {
        if (guest != null || uid == null) return
        val privileged = host ?: root
        if (privileged != null && privileged != (uid == 0)) return
    }
    if (uid == null && guest == null) return
    put("uid", uid).put("guest_uid", guest).put("root", root).put("host_root", host)
}

/** Bounded, process-local fast path. No commands, status, logs or durable index. */
internal object TerminalJobHints {
    private val byOwner = linkedMapOf<String, LinkedHashSet<String>>()

    @Synchronized fun saved(owner: String, id: String) {
        val ids = byOwner.remove(owner) ?: linkedSetOf<String>()
        ids.remove(id)
        ids.add(id)
        if (ids.size > TerminalJobHistoryReader.BATCH_SIZE) ids.remove(ids.first())
        byOwner[owner] = ids
        if (byOwner.size > 32) byOwner.remove(byOwner.keys.first())
    }

    @Synchronized fun rememberFirst(owner: String, batch: List<TerminalJobHistoryReader.Record>) {
        if (owner !in byOwner) batch.asReversed().forEach { saved(owner, it.jobId) }
    }

    @Synchronized fun recent(owner: String): List<String> = byOwner[owner]?.toList()?.asReversed().orEmpty()
}
