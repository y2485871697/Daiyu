package app.daiyu.android.attachments

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import app.daiyu.android.references.TerminalReference
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID

/** The index is private, outside the editable workspace. Never use a path from a message to delete a file. */
internal class WorkspaceImports(private val filesDir: File) {
    data class Item(val id: String, val file: File, val guest: String, val bytes: Long, val digest: String = "") {
        fun reference() = "文件引用（未读取）：${file.path}\n附件信息（按需读取）：已导入 · ${file.name}（$bytes 字节）；" +
            "仅读写此工作区文件，不回写来源。Android 用上方路径，Linux 绑定此工作区时用 $guest，路径按字面量安全引用。" +
            TerminalReference.MARK + TerminalReference.tag(file.path)
    }
    class SpaceLow : java.io.IOException()
    private val root get() = filesDir.canonicalFile
    private val index get() = File(root, "chat-import-index")
    private fun record(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(index, "$id.json")
    }
    private fun directory(dir: File) {
        check(dir.parentFile!!.canonicalFile == dir.parentFile)
        check(dir.mkdir() || Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
        check(dir.canonicalFile == dir)
    }
    // Pin the checked directory while publishing/unlinking; never follow a replaced parent.
    private fun <T> pinned(dir: File, attempt: AttachmentAttempt? = null, block: (File, Int) -> T): T {
        check(dir.toPath().startsWith(root.toPath()) && dir.canonicalFile == dir && dir.name == FOLDER)
        val fd = Os.open(dir.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW, 0)
        val handle = try { ParcelFileDescriptor.dup(fd) } finally { Os.close(fd) }
        return handle.use {
            val path = File("/proc/self/fd/${it.fd}")
            attempt?.step = AttachmentAttempt.Step.VERIFY_FOLDER
            check(Os.readlink(path.path) == dir.path)
            block(path, it.fd)
        }
    }
    private fun safeName(raw: String): String {
        val clean = raw.filterNot { it.isISOControl() || it in "/\\；\u2028\u2029" || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
            .trim().trimStart('.').ifBlank { "附件" }
        if (clean.toByteArray().size <= 220) return clean
        val suffix = clean.substringAfterLast('.', "").takeIf { it.length in 1..16 }?.let { ".$it" }.orEmpty()
        return clean.take(50).trimEnd { it.isHighSurrogate() } + suffix
    }
    private fun fingerprint(file: File): String {
        val stat = Os.lstat(file.path)
        check(OsConstants.S_ISREG(stat.st_mode))
        return "${stat.st_dev}:${stat.st_ino}:${stat.st_size}:${stat.st_mtime}"
    }
    private fun MessageDigest.hex() = digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    fun save(host: File, linux: String, rawName: String, input: InputStream, expected: Long,
        signal: CancellationSignal, attempt: AttachmentAttempt = AttachmentAttempt(), progress: (String, Long, Long) -> Unit): Item {
        signal.throwIfCanceled()
        attempt.step = AttachmentAttempt.Step.CHECK_ROOT
        check(host.toPath().startsWith(root.toPath()) && host.canonicalFile == host && host != root)
        val dir = File(host, FOLDER)
        attempt.step = AttachmentAttempt.Step.CREATE_FOLDER
        directory(dir)
        attempt.step = AttachmentAttempt.Step.CREATE_INDEX
        directory(index)
        val id = UUID.randomUUID().toString()
        val part = File(index, "$id.part")
        val name = safeName(rawName)
        val hash = MessageDigest.getInstance("SHA-256")
        var size = 0L
        var published = false
        synchronized(lock) { active.add(id) }
        try {
            attempt.step = AttachmentAttempt.Step.SPACE
            var available = index.usableSpace - RESERVE
            if (available < 0 || expected > available) throw SpaceLow()
            progress(name, 0, expected)
            attempt.step = AttachmentAttempt.Step.CREATE_PART
            check(part.createNewFile())
            part.outputStream().use { output ->
                val buffer = ByteArray(128 * 1024)
                var last = System.nanoTime()
                var checkpoint = 0L
                while (true) {
                    signal.throwIfCanceled()
                    attempt.step = AttachmentAttempt.Step.READ
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (size - checkpoint >= 4L * 1024 * 1024) {
                        attempt.step = AttachmentAttempt.Step.SPACE
                        available = index.usableSpace - RESERVE
                        checkpoint = size
                    }
                    if (count > available) { attempt.step = AttachmentAttempt.Step.SPACE; throw SpaceLow() }
                    available -= count
                    attempt.step = AttachmentAttempt.Step.WRITE
                    output.write(buffer, 0, count); hash.update(buffer, 0, count); size += count
                    if (System.nanoTime() - last >= 150_000_000L) {
                        progress(name, size, expected); last = System.nanoTime()
                    }
                }
                attempt.step = AttachmentAttempt.Step.CHECK_LENGTH
                if (expected >= 0 && size != expected)
                    attempt.length = if (size < expected) AttachmentAttempt.Length.SHORT else AttachmentAttempt.Length.LONG
                check(expected < 0 || size == expected) { "incomplete_stream" }
                attempt.step = AttachmentAttempt.Step.SYNC
                output.fd.sync()
                attempt.step = AttachmentAttempt.Step.CLOSE_PART
            }
            progress(name, size, expected)
            attempt.step = AttachmentAttempt.Step.FINGERPRINT
            val stamp = fingerprint(part)
            val digest = hash.hex()
            val base = name.substringBeforeLast('.')
            val ext = name.removePrefix(base)
            attempt.step = AttachmentAttempt.Step.OPEN_FOLDER
            return pinned(dir, attempt) { handle, directoryFd ->
                var number = 0
                while (true) {
                    signal.throwIfCanceled()
                    val label = if (number == 0) name else "$base ($number)$ext"
                    val target = File(handle, label)
                    val file = File(dir, label)
                    number++
                    attempt.step = AttachmentAttempt.Step.NAME_CHECK
                    if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) continue
                    attempt.step = AttachmentAttempt.Step.WRITE_INDEX
                    record(id).writeText(JSONObject().put("path", file.path).put("stamp", stamp).put("hash", digest).toString())
                    // Atomic no-replace publication on the same private filesystem.
                    attempt.step = AttachmentAttempt.Step.PUBLISH
                    signal.throwIfCanceled()
                    if (!ImportPublication.publish(part, directoryFd, label)) continue
                    attempt.step = AttachmentAttempt.Step.CLOSE_FOLDER
                    published = true
                    return@pinned Item(id, file, "${linux.trimEnd('/')}/$FOLDER/$label", size, digest)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
        } finally {
            part.delete()
            if (!published) synchronized(lock) { record(id).delete(); active.remove(id) }
        }
    }

    fun finish(item: Item, accepted: Boolean) {
        synchronized(lock) { active.remove(item.id) }
        if (!accepted) discard(mapOf(item.id to item.file.path))
    }
    fun candidates(): Map<String, String> = synchronized(lock) {
        if (!Files.isDirectory(index.toPath(), NOFOLLOW_LINKS)) return emptyMap()
        buildMap {
            for (entry in checkNotNull(index.listFiles())) {
                val id = entry.nameWithoutExtension
                if (id in active || runCatching { record(id) }.isFailure || !Files.isRegularFile(entry.toPath(), NOFOLLOW_LINKS)) continue
                if (entry.extension == "part") entry.delete()
                if (entry.extension == "json" && entry.length() <= 32768) {
                    val path = runCatching { JSONObject(entry.readText()).getString("path") }.getOrNull() ?: continue
                    put(id, path)
                }
            }
        }
    }
    /** A typed or pasted path is never sufficient. Require the original private index,
     * current workspace, immutable fingerprint and digest; open relative to the pinned parent. */
    fun openSelected(host: File, path: String, digest: String): InputStream {
        val directory = File(host, FOLDER)
        val file = File(path)
        require(file.parentFile == directory && File(directory, file.name).path == path)
        val id = candidates().entries.single { it.value == path }.key
        val meta = JSONObject(record(id).readText())
        require(meta.getString("path") == path && meta.getString("hash") == digest)
        return pinned(directory) { dir, _ ->
            val entry = File(dir, file.name)
            require(fingerprint(entry) == meta.getString("stamp"))
            Files.newInputStream(entry.toPath(), NOFOLLOW_LINKS)
        }
    }

    fun keep(path: String): Boolean = synchronized(lock) {
        val entry = candidates().entries.firstOrNull { it.value == path } ?: return false
        record(entry.key).delete()
    }
    fun discard(unused: Map<String, String>): Boolean {
        var complete = true
        for ((id, path) in unused) try {
            val meta = record(id)
            if (!meta.exists()) continue
            val data = JSONObject(meta.readText())
            val file = File(path)
            check(data.getString("path") == file.path && file.toPath().normalize() == file.toPath())
            if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) pinned(file.parentFile!!) { dir, _ ->
                val target = File(dir, file.name)
                val stamp = data.getString("stamp")
                if (fingerprint(target) != stamp) return@pinned
                val hash = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(target.toPath(), NOFOLLOW_LINKS).use { input ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        hash.update(buffer, 0, count)
                    }
                }
                synchronized(lock) {
                    if (meta.exists() && id !in active && hash.hex() == data.getString("hash") && fingerprint(target) == stamp)
                        Files.delete(target.toPath())
                }
            }
            if (!meta.delete() && meta.exists()) complete = false
        } catch (_: Exception) { complete = false }
        return complete
    }
    companion object {
        private val lock = Any()
        private val active = mutableSetOf<String>()
        private const val FOLDER = "导入文件"
        private const val RESERVE = 64L * 1024 * 1024
    }
}
