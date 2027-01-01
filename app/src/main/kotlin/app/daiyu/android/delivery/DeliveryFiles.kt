package app.daiyu.android.delivery

import app.daiyu.android.workspace.PrivateWorkspaceFiles
import app.daiyu.android.workspace.PrivateWorkspacePaths
import app.daiyu.android.workspace.PrivateWorkspaceRecovery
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
        require(path.length <= 512 && Charsets.UTF_8.newEncoder().canEncode(path) && parts.size <= 32 && parts.none {
            it.isBlank() || it == "." || it == ".." || '\\' in it || it.toByteArray().size > 255
        })
        require(description.length <= 100 && (path + description).none {
            it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
        })
    }
}

/** File type metadata only. Access still requires a receipt or a pinned workspace entry. */
internal interface NamedFile {
    val name: String
    val extension get() = name.substringAfterLast('.', "").lowercase()
    val html get() = extension == "html" || extension == "htm"
}

internal data class DeliveryFile(val request: DeliveryRequest, val bytes: Long, val fingerprint: String) : NamedFile {
    override val name get() = request.path.substringAfterLast('/')
    init { require(bytes in 0..MAX_BYTES && fingerprint.matches(Regex("[a-f0-9]{64}"))) }
}

internal class DeliveryHtmlDocument(val name: String, val markup: String, val openAttempt: Long? = null)

/** Relative to the file browser's root, not to the conversation's working directory. */
internal data class DeliveryWorkspaceLocation(val relative: String, val rootfs: WorkspaceRootfsRoot?)

/** Common read-only surface for live and restored, verified originals. */
internal interface DeliveryReader {
    fun checkSize(file: DeliveryFile): Boolean
    fun stage(file: DeliveryFile, output: OutputStream, cancelled: () -> Boolean)

    fun readHtml(file: DeliveryFile, openAttempt: Long? = null, cancelled: () -> Boolean): DeliveryHtmlDocument {
        require(file.html && file.bytes <= MAX_BROWSER_HTML_BYTES)
        val output = ByteArrayOutputStream(file.bytes.toInt())
        stage(file, output, cancelled)
        return DeliveryHtmlDocument(file.name, output.toString(Charsets.UTF_8.name()).removePrefix("\uFEFF"), openAttempt)
    }
}

/** A receipt is descriptive only. Live reads start at the conversation's pinned root. */
internal class DeliveryFiles(private val filesDir: File, root: File) : DeliveryReader {
    private val paths = PrivateWorkspacePaths.existingRoot(filesDir, root)
    private val files = PrivateWorkspaceFiles(paths)

    fun register(requests: List<DeliveryRequest>, recovery: PrivateWorkspaceRecovery? = null, cancelled: () -> Boolean): String {
        var remaining = MAX_BYTES
        val originals = requests.map { request ->
            inspect(request, remaining, null, cancelled, exact = false, recovery = recovery).also { remaining -= it.bytes }
        }
        return encodeReceipt(originals)
    }

    override fun checkSize(file: DeliveryFile) = files.withDeliveryFile(file.request.path, { false }) { _, size -> size == file.bytes }

    fun locate(file: DeliveryFile, rootfs: WorkspaceRootfsRoot?, cancelled: () -> Boolean): DeliveryWorkspaceLocation {
        val browserRoot = if (rootfs == null) PrivateWorkspacePaths(filesDir)
            else PrivateWorkspacePaths.existingRoot(filesDir, rootfs.rootfs)
        val prefix = browserRoot.rootParts
        check(paths.rootParts.take(prefix.size) == prefix) { "delivery_outside_file_browser" }
        check(inspect(file.request, file.bytes, null, cancelled) == file) { "delivery_file_changed" }
        val relative = (paths.rootParts.drop(prefix.size) + file.request.path).joinToString("/")
        return DeliveryWorkspaceLocation(relative, rootfs)
    }

    // The legacy receipt binds its digest to this salt. It is metadata, never an import target.
    internal val fingerprintRoot: String get() = paths.rootParts.joinToString("/")

    /** Write only into a private staging area, never directly into an external target. */
    override fun stage(file: DeliveryFile, output: OutputStream, cancelled: () -> Boolean) {
        check(inspect(file.request, file.bytes, output, cancelled) == file) { "delivery_file_changed" }
    }

    private fun inspect(request: DeliveryRequest, limit: Long, output: OutputStream?, cancelled: () -> Boolean,
        exact: Boolean = true, recovery: PrivateWorkspaceRecovery? = null) =
        files.withDeliveryFile(request.path, cancelled, recovery, limit) { input: InputStream, size ->
            require(size in 0..limit) { "delivery_too_large" }
            require(!exact || size == limit) { "delivery_file_changed" }
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(deliveryFingerprintPrefix(fingerprintRoot, request.path))
            val buffer = ByteArray(64 * 1024)
            var remaining = size
            while (remaining > 0) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                check(count > 0) { "delivery_file_changed" }
                digest.update(buffer, 0, count)
                output?.write(buffer, 0, count)
                remaining -= count
            }
            check(input.read() == -1) { "delivery_file_changed" }
            DeliveryFile(request, size, digest.digest().toHexString())
        }

    companion object {
        internal fun encodeReceipt(files: List<DeliveryFile>): String = JSONObject().put("ok", true)
            .put("files", JSONArray().apply { files.forEach { file ->
                put(JSONObject().put("path", file.request.path).put("description", file.request.description)
                    .put("bytes", file.bytes).put("fingerprint", file.fingerprint))
            } }).toString()

        fun decode(raw: String): List<DeliveryFile> = try {
            require(raw.length <= 32768)
            val receipt = app.daiyu.android.model.MessagesRequest.jsonObject(raw, maxDepth = 3, rejectDuplicateKeys = true)
            require(receipt.keys().asSequence().toSet() == setOf("ok", "files"))
            require(receipt.opt("ok") == true)
            val rows = receipt.getJSONArray("files")
            require(rows.length() in 1..MAX_FILES)
            List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                require(row.keys().asSequence().toSet() == setOf("path", "description", "bytes", "fingerprint"))
                val size = row.get("bytes")
                require(size is Int || size is Long)
                DeliveryFile(DeliveryRequest(row.get("path") as String, row.get("description") as String),
                    (size as Number).toLong(), row.get("fingerprint") as String)
            }.also { files ->
                require(files.distinctBy { it.request.path }.size == files.size && files.sumOf { it.bytes } <= MAX_BYTES)
            }
        } catch (_: Exception) { emptyList() }
    }
}

internal fun deliveryFingerprintPrefix(root: String, path: String) = "$root\u0000$path\u0000".toByteArray(Charsets.UTF_8)
