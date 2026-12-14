package app.daiyu.android.delivery

import app.daiyu.android.workspace.PrivateWorkspaceFiles
import app.daiyu.android.workspace.PrivateWorkspacePaths
import app.daiyu.android.workspace.WorkspaceRootfsRoot
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

internal const val DELIVERY_TOOL = "deliver_files"
internal const val MAX_FILES = 12
internal const val MAX_BROWSER_HTML_BYTES = 2 * 1024 * 1024
private const val MAX_BYTES = 512L * 1024 * 1024

internal data class DeliveryRequest(val path: String, val description: String) {
    init {
        val parts = path.split('/')
        require(path.length <= 512 && parts.size <= 32 && parts.none {
            it.isBlank() || it == "." || it == ".." || '\\' in it || it.toByteArray().size > 255
        })
        require(description.length <= 100 && (path + description).none {
            it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
        })
    }
}

internal data class DeliveryFile(val request: DeliveryRequest, val bytes: Long, val fingerprint: String) {
    val name get() = request.path.substringAfterLast('/')
    val extension get() = name.substringAfterLast('.', "").lowercase()
    val html get() = extension == "html" || extension == "htm"
    init { require(bytes in 0..MAX_BYTES && fingerprint.matches(Regex("[a-f0-9]{64}"))) }
}

internal class DeliveryHtmlDocument(val name: String, val markup: String, val openAttempt: Long? = null)

/** Relative to the file browser's root, not to the conversation's working directory. */
internal data class DeliveryWorkspaceLocation(val relative: String, val rootfs: WorkspaceRootfsRoot?)

/** A receipt is descriptive only. The reader always starts at the conversation's live, pinned root. */
internal class DeliveryFiles(private val filesDir: File, root: File) {
    private val paths = PrivateWorkspacePaths.existingRoot(filesDir, root)
    private val files = PrivateWorkspaceFiles(paths)

    fun register(requests: List<DeliveryRequest>, cancelled: () -> Boolean): String {
        val rows = JSONArray()
        var remaining = MAX_BYTES
        for (request in requests) {
            val file = inspect(request, remaining, null, cancelled)
            remaining -= file.bytes
            rows.put(JSONObject().put("path", request.path).put("description", request.description)
                .put("bytes", file.bytes).put("fingerprint", file.fingerprint))
        }
        return JSONObject().put("ok", true).put("files", rows).toString()
    }

    fun checkSize(file: DeliveryFile) = files.withDeliveryFile(file.request.path, { false }) { _, size -> size == file.bytes }

    fun locate(file: DeliveryFile, rootfs: WorkspaceRootfsRoot?, cancelled: () -> Boolean): DeliveryWorkspaceLocation {
        val browserRoot = if (rootfs == null) PrivateWorkspacePaths(filesDir)
            else PrivateWorkspacePaths.existingRoot(filesDir, rootfs.rootfs)
        val prefix = browserRoot.rootParts
        check(paths.rootParts.take(prefix.size) == prefix) { "delivery_outside_file_browser" }
        check(inspect(file.request, file.bytes, null, cancelled) == file) { "delivery_file_changed" }
        val relative = (paths.rootParts.drop(prefix.size) + file.request.path).joinToString("/")
        return DeliveryWorkspaceLocation(relative, rootfs)
    }

    fun readHtml(file: DeliveryFile, openAttempt: Long? = null, cancelled: () -> Boolean): DeliveryHtmlDocument {
        require(file.html && file.bytes <= MAX_BROWSER_HTML_BYTES)
        val output = ByteArrayOutputStream(file.bytes.toInt())
        check(inspect(file.request, file.bytes, output, cancelled) == file) { "delivery_file_changed" }
        return DeliveryHtmlDocument(file.name, output.toString(Charsets.UTF_8.name()).removePrefix("\uFEFF"), openAttempt)
    }

    /** Write only into a private staging area, never directly into an external target. */
    fun stage(file: DeliveryFile, output: OutputStream, cancelled: () -> Boolean) {
        check(inspect(file.request, file.bytes, output, cancelled) == file) { "delivery_file_changed" }
    }

    private fun inspect(request: DeliveryRequest, limit: Long, output: OutputStream?, cancelled: () -> Boolean) =
        files.withDeliveryFile(request.path, cancelled) { input: InputStream, size ->
            require(size in 0..limit)
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update((paths.rootParts.joinToString("/") + "\u0000" + request.path + "\u0000").toByteArray())
            val buffer = ByteArray(64 * 1024)
            var remaining = size
            while (remaining > 0) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                check(count > 0)
                digest.update(buffer, 0, count)
                output?.write(buffer, 0, count)
                remaining -= count
            }
            check(input.read() == -1)
            DeliveryFile(request, size, digest.digest().joinToString("") { "%02x".format(it) })
        }

    companion object {
        fun decode(raw: String): List<DeliveryFile> = try {
            require(raw.length <= 32768)
            val receipt = JSONObject(raw)
            require(receipt.opt("ok") == true)
            val rows = receipt.getJSONArray("files")
            require(rows.length() in 1..MAX_FILES)
            List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                DeliveryFile(DeliveryRequest(row.getString("path"), row.getString("description")),
                    row.getLong("bytes"), row.getString("fingerprint"))
            }.also { require(it.sumOf { file -> file.bytes } <= MAX_BYTES) }
        } catch (_: Exception) { emptyList() }
    }
}
