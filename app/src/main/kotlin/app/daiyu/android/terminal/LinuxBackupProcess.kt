package app.daiyu.android.terminal

import android.content.Context
import app.daiyu.android.runningmode.AndroidRunningModeStore
import app.daiyu.android.runningmode.RunningMode
import java.io.*
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Fixed, package-installed host code only. Imported guest programs and helpers are never run. */
internal class LinuxBackupProcess(private val context: Context) {
    private val maxBytes = 32L * 1024 * 1024 * 1024

    /** Only fixed app subtrees; the read-only helper takes no removal mask or guest commands. */
    internal fun workspaceUsage(): List<Long> = directoryUsage(false)
    internal fun diagnosticUsage(): Long = directoryUsage(true).sum()

    private fun directoryUsage(diagnostics: Boolean): List<Long> {
        val files = context.filesDir.canonicalFile
        val root = File(files, if (diagnostics) "diagnostic-backups" else "workspace")
        val stat = android.system.Os.lstat(root.path)
        check(root == root.canonicalFile && android.system.OsConstants.S_ISDIR(stat.st_mode) &&
            stat.st_dev == android.system.Os.lstat(files.path).st_dev &&
            (stat.st_uid == android.os.Process.myUid() || (diagnostics && stat.st_uid == 0)))
        val args = listOf("--storage-workspace", root.path, stat.st_dev.toULong().toString(), stat.st_ino.toULong().toString())
        var reply = ""
        execute(LinuxExecutionMode.CHROOT, args) { process ->
            process.outputStream.close()
            reply = process.inputStream.bufferedReader(Charsets.US_ASCII).use { it.readTextBounded(128) }
        }
        val fields = reply.trim().split(' ')
        check(fields.size == 4 && fields.first() == "DSW1")
        return fields.drop(1).map { it.toLong().also { bytes -> check(bytes >= 0) } }
    }

    /** Mask zero only inspects metadata. Writes require the existing exclusive generation lease. */
    internal fun storage(installation: LinuxInstallation, cutoff: Long,
        previous: LinuxStorage? = null, mask: Int = 0): LinuxStorage {
        val root = installation.rootfs
        val stat = android.system.Os.lstat(root.path)
        val identity = listOf(installation.environmentId, installation.generation, root.path,
            stat.st_dev.toString(), stat.st_ino.toString())
        require(root.canonicalFile == root && android.system.OsConstants.S_ISDIR(stat.st_mode))
        require(if (mask == 0) previous == null else mask in 1..3 && previous?.identity == identity && previous.cutoff == cutoff && previous.blocked == null)
        val args = listOf("--storage-cache", root.path, stat.st_dev.toULong().toString(), stat.st_ino.toULong().toString(),
            cutoff.toString(), mask.toString()) + (previous?.proof ?: List(4) { "0" })
        var reply = ""
        execute(installation.executionMode, args) { process ->
            process.outputStream.close()
            reply = process.inputStream.bufferedReader(Charsets.US_ASCII).use { it.readTextBounded(256) }
        }
        val parts = reply.trim().split(' ')
        check(parts.size == 8 && parts.first() == "DST1" && parts.drop(1).all { it.toULongOrNull() != null })
        return LinuxStorage(root, identity, cutoff, parts[1].toLong(), parts[2].toLong(), parts[3].toLong(), parts.takeLast(4))
    }

    fun pack(rootfs: File, mode: LinuxExecutionMode, target: File, progress: (Long) -> Unit) {
        val source = rootfs.canonicalFile
        val stat = android.system.Os.lstat(source.path)
        val args = listOf("--rootfs-pack", source.path, stat.st_dev.toULong().toString(), stat.st_ino.toULong().toString())
        execute(mode, args, transfer = { process ->
            process.outputStream.close()
            FileOutputStream(target).use { raw ->
                GZIPOutputStream(raw, 65536).use { gzip -> copy(process.inputStream, gzip, progress) }
            }
        })
        FileOutputStream(target, true).use { it.fd.sync() }
    }

    fun unpack(archive: File, destination: File, mode: LinuxExecutionMode, sourceUid: Int, sourceGid: Int,
        progress: (Long) -> Unit) {
        val stat = android.system.Os.lstat(destination.path)
        val args = listOf("--rootfs-unpack", destination.path, stat.st_dev.toULong().toString(), stat.st_ino.toULong().toString(),
            sourceUid.toString(), sourceGid.toString(), android.os.Process.myUid().toString(), android.system.Os.getgid().toString())
        execute(mode, args, transfer = { process ->
            process.outputStream.use { target ->
                GZIPInputStream(archive.inputStream(), 65536).use { input -> copy(input, target, progress) }
            }
            val receipt = process.inputStream.bufferedReader(Charsets.US_ASCII).readTextBounded(128)
            check(receipt == "DRFS1 OK\n") { "linux_restore_receipt_missing" }
        })
    }

    fun remove(destination: File, mode: LinuxExecutionMode) {
        val stat = android.system.Os.lstat(destination.path)
        execute(mode, listOf("--rootfs-remove", destination.path, stat.st_dev.toULong().toString(), stat.st_ino.toULong().toString())) { process ->
            process.outputStream.close()
            check(process.inputStream.bufferedReader(Charsets.US_ASCII).readTextBounded(128) == "DRFS1 OK\n")
        }
    }

    private fun execute(mode: LinuxExecutionMode, arguments: List<String>, transfer: (Process) -> Unit) {
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { "linux_backup_worker_required" }
        val native = AndroidPtyHost.helper(context)
        val argv = listOf(native.path) + arguments
        val command = if (mode == LinuxExecutionMode.CHROOT) {
            check(AndroidRunningModeStore.get(context).mode.value == RunningMode.ROOT) { "linux_backup_root_required" }
            RootScopeLaunch.requireTrustedTransport()
            fun quote(value: String) = "'" + value.replace("'", "'\"'\"'") + "'"
            listOf("/system/bin/su", "-c", "exec " + argv.joinToString(" ") { quote(it) })
        } else argv
        val process = ProcessBuilder(command).directory(context.filesDir).apply {
            environment().clear(); environment()["PATH"] = "/system/bin:/system/xbin"
        }.start()
        // Always drain stderr, but never expose host paths or guest-controlled names in UI errors.
        var diagnostic = ""
        val errors = Thread({ diagnostic = process.errorStream.bufferedReader().use { it.readTextBounded(4096, discardOverflow = true) } },
            "daiyu-rootfs-backup-stderr").apply { isDaemon = true; start() }
        var failure: Throwable? = null
        try { transfer(process) } catch (caught: Throwable) { failure = caught }
        finally {
            runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
            // Do not release a rootfs snapshot lease or delete a destination while a helper can still use it.
            var interrupted = false
            while (true) {
                try { process.waitFor(); break } catch (_: InterruptedException) { interrupted = true }
            }
            while (errors.isAlive) try { errors.join() } catch (_: InterruptedException) { interrupted = true }
            if (interrupted) Thread.currentThread().interrupt()
        }
        if (process.exitValue() != 0 && diagnostic.contains("rootfs backup: restore hardlink:")) {
            throw IllegalStateException("linux_backup_hardlink_unavailable", failure)
        }
        failure?.let { throw it }
        check(process.exitValue() == 0) {
            when {
                diagnostic.contains("storage limit:") || diagnostic.contains("storage link limit:") -> "linux_storage_limit"
                diagnostic.contains("storage directory changed:") -> "linux_storage_changed"
                diagnostic.contains("mount") -> "linux_backup_mounted_directory"
                diagnostic.contains("Permission") || diagnostic.contains("permission") -> "linux_backup_permission_denied"
                else -> "linux_backup_native_failed"
            }
        }
    }

    private fun copy(source: InputStream, target: OutputStream, progress: (Long) -> Unit) {
        var total = 0L; val buffer = ByteArray(65536)
        while (true) {
            val count = source.read(buffer); if (count < 0) break
            require(count > 0 && total <= maxBytes - count) { "linux_backup_size_limit" }
            target.write(buffer, 0, count); total += count; progress(total)
        }
    }
    private fun Reader.readTextBounded(limit: Int, discardOverflow: Boolean = false): String {
        val result = StringBuilder(); val buffer = CharArray(1024)
        while (true) {
            val count = read(buffer); if (count < 0) break
            if (discardOverflow) result.append(buffer, 0, minOf(count, (limit - result.length).coerceAtLeast(0)))
            else { check(result.length + count <= limit); result.append(buffer, 0, count) }
        }
        return result.toString()
    }
}

internal data class LinuxStorage(val root: File, val identity: List<String>, val cutoff: Long,
    val tmp: Long, val apt: Long, val total: Long, val proof: List<String>, val blocked: String? = null)
