package app.daiyu.android.attachments

import android.system.Os
import android.system.OsConstants
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal data class CopyStamp(val device: Long, val inode: Long, val changed: Long, val modified: Long,
    val length: Long, val bytes: Long)

internal data class AttachmentCopy(val id: String, val name: String, val mime: String,
    val folder: CopyStamp, val content: CopyStamp, val metadata: CopyStamp) {
    val bytes = folder.bytes + content.bytes + metadata.bytes
}

private fun stamp(file: File, directory: Boolean): CopyStamp {
    val s = Os.lstat(file.path)
    require(if (directory) OsConstants.S_ISDIR(s.st_mode) else OsConstants.S_ISREG(s.st_mode) && s.st_nlink == 1L)
    return CopyStamp(s.st_dev, s.st_ino, s.st_ctime, file.lastModified(), s.st_size, s.st_blocks * 512L)
}

/** Manual cleanup only. Unlike the chat garbage collector, listing must never remove staging files. */
internal class AttachmentCopies(private val files: File,
    private val stat: (File, Boolean) -> CopyStamp = ::stamp) {
    private val root = File(files.canonicalFile, OpenedFileStore.COPY_DIRECTORY)

    private fun inspect(id: String): AttachmentCopy? = runCatching {
        if (!OpenedFileStore.published(id)) return null
        val dir = File(root, id)
        require(dir.canonicalFile == dir && root.canonicalFile == root)
        val folder = stat(dir, true)
        require(folder.device == stat(files, true).device)
        require(dir.list()?.toSet() == setOf("content", "metadata.json"))
        val body = File(dir, "content")
        val info = File(dir, "metadata.json")
        val content = stat(body, false)
        val metadata = stat(info, false)
        require(content.device == folder.device && metadata.device == folder.device && metadata.length in 1L..4096L)
        val json = JSONObject(info.readText(Charsets.UTF_8))
        require(json.getLong("size") == content.length)
        val name = json.getString("name").filterNot { it.isISOControl() }.take(200).ifBlank { "附件" }
        AttachmentCopy(id, name, json.getString("mime"), folder, content, metadata)
    }.getOrNull()

    suspend fun scan(): List<AttachmentCopy> {
        if (root.canonicalFile != root || !root.isDirectory) return emptyList()
        val job = currentCoroutineContext()
        return root.list().orEmpty().mapNotNull { job.ensureActive(); inspect(it) }
            .sortedByDescending { it.bytes }
    }

    suspend fun remove(preview: Set<AttachmentCopy>): Boolean {
        val job = currentCoroutineContext()
        if (preview.isEmpty() || preview.any { job.ensureActive(); inspect(it.id) != it }) return false
        return preview.all { copy ->
            job.ensureActive()
            val dir = File(root, copy.id)
            // No wildcard, URI or recursive deletion: new or unexpected entries never join a selection.
            inspect(copy.id) == copy && File(dir, "content").delete() &&
                File(dir, "metadata.json").delete() && dir.delete()
        }
    }
}
