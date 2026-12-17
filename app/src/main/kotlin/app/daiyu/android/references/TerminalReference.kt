package app.daiyu.android.references

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.security.MessageDigest

/** A display name, _data column or arbitrary provider document ID is never a shell path. */
internal object TerminalReference {
    private const val EXTERNAL = "com.android.externalstorage.documents"
    private const val DOWNLOADS = "com.android.providers.downloads.documents"
    const val MARK = "；共享标识："
    private val volumeId = Regex("[0-9a-fA-F]{4}-[0-9a-fA-F]{4}")

    // Stable exact-grant identity for draft/fork collection, not an access credential.
    fun tag(raw: String): String = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    fun format(uri: Uri, path: String, tree: Boolean, label: String, writable: Boolean): String {
        val kind = if (tree) "目录" else "文件"
        val scope = if (tree) "仅限所选目录及其子目录，不跟随越界链接" else "仅限此文件，不扩展到父目录"
        val mode = if (writable) "按任务读写原件" else "来源只读，不修改原件"
        return "${kind}引用（未读取）：$path\n附件信息（按需读取）：$label；使用 Android 终端（environment=android），" +
            "路径按字面量安全引用，$scope，$mode；终端权限以实际结果为准。$MARK${tag(uri.toString())}"
    }

    internal fun checked(root: File, relative: String): String? {
        if (!root.isAbsolute || relative.isBlank() || relative.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return null
        val parts = relative.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (parts.first().equals("Android", true) && (parts.size == 1 ||
            parts[1].lowercase() in setOf("data", "obb", "sandbox"))) return null
        val path = File(root, relative)
        if (path.canonicalFile != path || path.path.length > 4096) return null
        return path.path
    }

    @Suppress("DEPRECATION")
    fun resolve(context: Context, uri: Uri, tree: Boolean, signal: CancellationSignal? = null,
        opened: android.content.res.AssetFileDescriptor? = null): String? = try {
        find(context, uri, tree, signal, opened)
    } catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
    catch (_: Exception) { null }

    @Suppress("DEPRECATION")
    private fun find(context: Context, uri: Uri, tree: Boolean, signal: CancellationSignal?,
        opened: android.content.res.AssetFileDescriptor?): String? {
        if (uri.scheme != "content" || uri.userInfo != null || uri.fragment != null) return null
        val primary = Environment.getExternalStorageDirectory().canonicalFile
        val roots = mutableMapOf("primary" to primary)
        val manager = context.getSystemService(StorageManager::class.java)
        for (volume in manager?.storageVolumes.orEmpty()) {
            val id = volume.uuid ?: continue
            if (!volumeId.matches(id)) continue
            val dir = if (Build.VERSION.SDK_INT >= 30) volume.directory else File("/storage/$id")
            if (dir != null && dir.path == "/storage/$id") roots[id.lowercase()] = dir
        }
        fun absolute(value: String): String? {
            for (root in roots.values) {
                val prefix = root.path + "/"
                if (value.startsWith(prefix)) return checked(root, value.removePrefix(prefix))
            }
            return null
        }
        if (tree || (DocumentsContract.isTreeUri(uri) && uri.authority == EXTERNAL)) {
            if (!DocumentsContract.isTreeUri(uri)) return null
            val base = DocumentsContract.getTreeDocumentId(uri)
            val id = if (uri.pathSegments.size == 2) base else DocumentsContract.getDocumentId(uri)
            if (id != base && !id.startsWith(base.trimEnd('/') + "/")) return null
            val document = DocumentsContract.buildDocumentUriUsingTree(uri, id)
            // Confirm the provider still serves this exact directory, not a guessed ancestor.
            val mime = DocumentsContract.Document.COLUMN_MIME_TYPE
            val valid = context.contentResolver.query(document, arrayOf(mime), null, null, null, signal)?.use {
                it.moveToFirst() && (!tree || it.getString(0) == DocumentsContract.Document.MIME_TYPE_DIR)
            } == true
            if (!valid) return null
            return when (uri.authority) {
                EXTERNAL -> checked(roots[id.substringBefore(':').lowercase()] ?: return null, id.substringAfter(':', ""))
                DOWNLOADS -> if (id.startsWith("raw:")) absolute(id.removePrefix("raw:")) else null
                else -> null
            }
        }
        // Resolve the actual open file, not the sender's name. Reject pipes, slices and private/cache paths.
        fun original(asset: android.content.res.AssetFileDescriptor): String? {
            val fd = asset.parcelFileDescriptor
            val stat = Os.fstat(fd.fileDescriptor)
            if (!OsConstants.S_ISREG(stat.st_mode) || asset.startOffset != 0L ||
                (asset.declaredLength >= 0 && asset.declaredLength != stat.st_size)) return null
            val actual = Os.readlink("/proc/self/fd/${fd.fd}")
            if (actual.endsWith(" (deleted)")) return null
            return absolute(actual)
        }
        return if (opened != null) original(opened) else context.contentResolver.openAssetFileDescriptor(uri, "r", signal)?.use(::original)
    }
}
