package app.daiyu.android.attachments

import android.content.Context
import app.daiyu.android.model.DirectMediaRoute
import app.daiyu.android.model.SelectedMedia
import app.daiyu.android.platform.PlatformSafGrants
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import app.daiyu.android.references.TerminalReference

/** New shares use a terminal path. The private provider serves historical copies only. */
internal class OpenedFileStore(private val context: Context) {
    data class Document(val uri: Uri, val name: String, val mime: String, val size: Long, val path: String? = null,
        val writable: Boolean = false, val pinned: Boolean = false, val imported: WorkspaceImports.Item? = null,
        val mediaDigest: String? = null) {
        fun reference(): String {
            val original = literal()
            val format = DirectMediaRoute.canonicalMime(mime) ?: return original
            val digest = imported?.digest ?: mediaDigest ?: return original
            return SelectedMedia.mark(original, format, size, digest)
        }
        private fun literal(): String = imported?.reference() ?: if (path != null) TerminalReference.format(uri, path, false,
            "$name（${if (size >= 0) "$size 字节" else "大小未知"}）", writable) else "文件引用（未读取）：$uri\n附件信息（按需读取）：$name（${if (size >= 0) "$size 字节" else "大小未知"}）；" +
            "用 file_metadata 查看元数据；用 read_text_file 按行或 query 检索，按 next_offset_bytes 续读；不支持的文档格式应明确说明。"
    }
    val imports = WorkspaceImports(context.filesDir)
    private val root get() = File(context.filesDir, COPY_DIRECTORY)
    private val authority get() = "${context.packageName}.opened.attachments"

    fun import(uri: Uri, fallbackMime: String?, cancellation: CancellationSignal,
        grants: PlatformSafGrants, flags: Int,
        workspace: (() -> app.daiyu.android.workspace.ConversationWorkspaceRun)? = null,
        fromTree: Uri? = null, attempt: AttachmentAttempt = AttachmentAttempt(),
        progress: (String, Long, Long) -> Unit = { _, _, _ -> }): Document {
        attempt.step = AttachmentAttempt.Step.METADATA
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank() && uri.userInfo == null && uri.fragment == null)
        if (fromTree == null) require(!android.provider.DocumentsContract.isTreeUri(uri))
        else require(uri == android.provider.DocumentsContract.buildDocumentUriUsingTree(fromTree,
            android.provider.DocumentsContract.getDocumentId(uri)))
        cancellation.throwIfCanceled()
        if (uri.authority == authority) return document(uri) // historic private reference; never re-copy
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "附件"
        var reportedSize = -1L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null, cancellation)?.use {
                if (it.moveToFirst()) {
                    val label = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val bytes = it.getColumnIndex(OpenableColumns.SIZE)
                    if (label >= 0 && !it.isNull(label)) name = it.getString(label)
                    if (bytes >= 0 && !it.isNull(bytes)) reportedSize = it.getLong(bytes).coerceAtLeast(-1L)
                }
            }
        } catch (cancel: android.os.OperationCanceledException) { throw cancel }
        catch (_: Exception) { /* optional provider columns */ }
        name = name.filterNot { it.isISOControl() || it == '\u2028' || it == '\u2029' }.take(200).ifBlank { "附件" }
        fun mimeValue(raw: String?): String? = raw?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)
            ?.takeIf { it.length <= 127 && MIME.matches(it) }
        val reported = mimeValue(runCatching { context.contentResolver.getType(uri) }.getOrNull()) ?: mimeValue(fallbackMime)
        val mime = reported?.takeUnless { it == "application/octet-stream" }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        cancellation.throwIfCanceled()
        require(mime != android.provider.DocumentsContract.Document.MIME_TYPE_DIR)
        attempt.step = AttachmentAttempt.Step.OPEN_SOURCE
        val asset = context.contentResolver.openAssetFileDescriptor(uri, "r", cancellation)
            ?: throw FileNotFoundException("source_unavailable")
        return asset.use {
            // A pipe may only be opened once. Probe and, if needed, consume the same descriptor.
            attempt.step = AttachmentAttempt.Step.RESOLVE_PATH
            val path = if (fromTree == null) TerminalReference.resolve(context, uri, false, cancellation, asset) else null
            cancellation.throwIfCanceled()
            val length = asset.length.takeIf { it >= 0 } ?: reportedSize
            val media = DirectMediaRoute.canonicalMime(mime) != null && length in 1..DirectMediaRoute.MAX_BYTES
            val pinned = if (path == null) false else {
                attempt.step = AttachmentAttempt.Step.LOCAL_GRANT
                grants.beginIncoming(uri, flags)
            }
            // A transient share may disappear before send. Import it through the existing
            // workspace transaction if we can't retain read access to this media item.
            if (path != null && (pinned || !media || workspace == null)) {
                val writable = grants.canWrite(uri) || flags and android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0
                attempt.step = AttachmentAttempt.Step.CLOSE_SOURCE
                val digest = if (media && pinned) try {
                    val hash = java.security.MessageDigest.getInstance("SHA-256")
                    asset.createInputStream().use { source ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            cancellation.throwIfCanceled()
                            val count = source.read(buffer)
                            if (count < 0) break
                            total += count
                            check(total <= length)
                            hash.update(buffer, 0, count)
                        }
                        check(total == length)
                    }
                    hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
                } catch (failure: Exception) {
                    grants.endIncoming(uri, false)
                    throw failure
                } else null
                Document(uri, name, mime, if (media) length else reportedSize, path, writable, pinned, mediaDigest = digest)
            } else {
                attempt.step = AttachmentAttempt.Step.WORKSPACE
                val open = workspace ?: throw FileNotFoundException("workspace_unavailable")
                val item = open().use { run ->
                    attempt.step = AttachmentAttempt.Step.OPEN_STREAM
                    val input = asset.createInputStream()
                    cancellation.setOnCancelListener { runCatching { input.close() } }
                    try {
                        attempt.step = AttachmentAttempt.Step.MEASURE
                        val length = asset.length
                        val expected = length.takeIf { it >= 0 } ?: reportedSize.takeIf { it > 0 } ?: -1L
                        attempt.length = when {
                            length >= 0 -> AttachmentAttempt.Length.DESCRIPTOR
                            reportedSize > 0 -> AttachmentAttempt.Length.METADATA
                            else -> AttachmentAttempt.Length.UNKNOWN
                        }
                        imports.save(run.resolved.hostDirectory, run.resolved.guestDirectory ?: "/workspace", name,
                            input, expected, cancellation, attempt, progress)
                    } finally { cancellation.setOnCancelListener(null) }
                }
                attempt.step = AttachmentAttempt.Step.CLOSE_SOURCE
                Document(uri, item.file.name, mime, item.bytes, item.file.path, writable = true, imported = item)
            }
        }
    }

    fun openSelected(media: SelectedMedia, host: File): java.io.InputStream {
        if (TerminalReference.tag(media.path) == media.tag) return imports.openSelected(host, media.path, media.digest)
        val uri = PlatformSafGrants(context).grants().single {
            !android.provider.DocumentsContract.isTreeUri(it) && TerminalReference.tag(it.toString()) == media.tag
        }
        val asset = context.contentResolver.openAssetFileDescriptor(uri, "r") ?: throw FileNotFoundException()
        try {
            require(TerminalReference.resolve(context, uri, false, opened = asset) == media.path)
            require(asset.length == media.bytes)
            return asset.createInputStream() // AutoCloseInputStream owns this descriptor.
        } catch (failure: Exception) {
            asset.close()
            throw failure
        }
    }

    private fun localUri(id: String) = Uri.Builder().scheme("content").authority(authority).appendPath(id).build()

    fun finish(documents: List<Document>, accepted: Boolean, grants: PlatformSafGrants) {
        documents.mapNotNull { it.imported }.forEach { imports.finish(it, accepted) }
        documents.filter { it.pinned }.forEach { grants.endIncoming(it.uri, accepted) }
    }

    /** Never enumerate outside the legacy private directory or follow redirected entries. */
    fun candidates(): Set<String> {
        if (!root.isDirectory || java.nio.file.Files.isSymbolicLink(root.toPath())) return emptySet()
        val result = mutableSetOf<String>()
        for (entry in checkNotNull(root.listFiles())) {
            val id = entry.name.removePrefix(".")
            if (!ID.matches(id) || entry.canonicalFile != File(root.canonicalFile, entry.name) || !entry.isDirectory) continue
            if (entry.name == id) result += localUri(id).toString()
            else entry.deleteRecursively() // staging directory left by process death
        }
        if (result.isEmpty()) root.delete() // empty directory only
        return result
    }

    fun discardUnused(unused: Set<String>): Boolean {
        var complete = true
        for (raw in unused) {
            val folder = directory(Uri.parse(raw))
            if (!folder.deleteRecursively() && folder.exists()) complete = false
        }
        if (root.isDirectory && !java.nio.file.Files.isSymbolicLink(root.toPath())) root.delete() // never recursive
        return complete
    }

    private fun directory(uri: Uri): File {
        val id = uri.pathSegments.singleOrNull()
        require(uri.scheme == "content" && uri.authority == authority && uri.query == null && uri.fragment == null &&
            id != null && ID.matches(id))
        return File(root, id).also { require(it.canonicalFile.parentFile == root.canonicalFile) }
    }
    fun document(uri: Uri): Document {
        val directory = directory(uri)
        val metadata = File(directory, "metadata.json")
        if (!metadata.isFile || metadata.length() > 4096 || !File(directory, "content").isFile)
            throw FileNotFoundException("attachment_unavailable")
        val value = JSONObject(metadata.readText(Charsets.UTF_8))
        return Document(uri, value.getString("name"), value.getString("mime"), File(directory, "content").length())
    }
    fun owns(uri: Uri): Boolean = try { document(uri); true } catch (_: Exception) { false }
    fun file(uri: Uri): File { document(uri); return File(directory(uri), "content") }
    fun remove(document: Document) { directory(document.uri).deleteRecursively() }

    companion object {
        const val COPY_DIRECTORY = "opened-attachments"
        private val MIME = Regex("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")
        private val ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
