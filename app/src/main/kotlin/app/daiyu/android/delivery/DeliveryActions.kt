package app.daiyu.android.delivery

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import app.daiyu.android.ChatController
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.ConversationId
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.*

class DeliveryProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r")
        return super.openFile(uri, mode) ?: throw java.io.FileNotFoundException("交付文件不可用")
    }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

internal const val APK_MIME = "application/vnd.android.package-archive"
internal val NamedFile.textual: Boolean get() = extension in setOf("json", "jsonl", "xml", "yaml", "yml", "txt", "log", "md",
    "csv", "tsv", "markdown", "kt", "kts", "java", "py", "js", "ts", "css", "html", "htm", "sh", "toml", "ini", "c", "cpp", "h", "rs", "go")
internal val NamedFile.mime: String get() = when (extension) {
    "apk" -> APK_MIME
    "json" -> "application/json"
    "html", "htm" -> "text/html"
    "xml" -> "application/xml"
    "pdf" -> "application/pdf"
    "zip" -> "application/zip"
    else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: if (textual) "text/plain" else "application/octet-stream"
}

internal enum class DeliveryAction { OPEN, BROWSE_HTML, SHARE, INSTALL, SAVE, COPY, LOCATE }

internal class DeliveryActions(
    private val activity: ComponentActivity,
    private val controller: () -> ChatController,
    private val current: (String) -> Boolean,
    private val openLocation: (DeliveryWorkspaceLocation) -> Unit,
    private val openHtml: (DeliveryHtmlDocument) -> Unit,
) {
    private data class Save(val owner: String, val items: List<DeliveryFile>)
    private var saving: Save? = null
    private var busy = false
    private val restored = RestoredDeliveryFiles(activity)
    private val picker = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = saving
        saving = null
        val uri = result.data?.data
        if (request != null && result.resultCode == Activity.RESULT_OK && uri?.scheme == "content" && current(request.owner)) {
            export(request, uri)
        }
    }

    private fun notify(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    fun run(owner: String, entries: List<DeliveryFile>, action: DeliveryAction) {
        val file = entries.firstOrNull() ?: return
        if (!current(owner) || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (busy || saving != null) return notify("正在处理文件，请稍候")
        try {
            when (action) {
                DeliveryAction.SAVE -> {
                    val intent = if (entries.size == 1) Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType(file.mime).putExtra(Intent.EXTRA_TITLE, file.name)
                    else Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    saving = Save(owner, entries)
                    picker.launch(intent)
                }
                DeliveryAction.COPY -> activity.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("工作区相对路径", file.request.path))
                DeliveryAction.LOCATE -> locate(owner, file)
                DeliveryAction.BROWSE_HTML -> browseHtml(owner, file)
                else -> send(owner, file, action)
            }
        } catch (_: Exception) {
            saving = null
            notify("无法打开系统界面")
        }
    }

    private fun browseHtml(owner: String, file: DeliveryFile) {
        if (!file.html) return
        if (file.bytes > MAX_BROWSER_HTML_BYTES) return notify("网页文件超过 2 MB，请选择用其他应用打开")
        val attempt = if (ChatGeometryTrace.active) ChatGeometryTrace.newId() else null
        fun trace(phase: String) {
            if (attempt != null && ChatGeometryTrace.active) ChatGeometryTrace.sample(
                "delivery_html_preview", "attempt" to attempt, "phase" to phase)
        }
        trace("open_requested")
        busy = true
        activity.lifecycleScope.launch {
            val job = currentCoroutineContext()[Job]
            fun canNavigate() = current(owner) && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            try {
                val document = read(owner) { it.readHtml(file, attempt) { job?.isActive != true } }
                trace("read_verified")
                if (canNavigate()) {
                    openHtml(document)
                    trace("route_applied")
                } else trace("open_stale")
            } catch (cancelled: CancellationException) {
                trace("open_cancelled")
                throw cancelled
            } catch (_: Exception) {
                trace("open_failed")
                if (canNavigate()) notify("无法打开网页：文件已移动、更改或不可读")
            }
            finally { busy = false }
        }
    }

    private fun locate(owner: String, file: DeliveryFile) {
        busy = true
        activity.lifecycleScope.launch {
            val job = currentCoroutineContext()[Job]
            fun canNavigate() = current(owner) && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            try {
                val location = withContext(Dispatchers.IO) {
                    val chat = controller()
                    check(restored.find(chat.database.readableDatabase, owner, file) == null) { "delivery_in_private_backup" }
                    chat.freezeConversationWorkspaceOnWorker(ConversationId(owner)).use {
                        val workspace = it.resolved
                        DeliveryFiles(activity.filesDir, workspace.hostDirectory)
                            .locate(file, workspace.rootfs) { job?.isActive != true }
                    }
                }
                if (canNavigate()) openLocation(location)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (canNavigate()) notify(if (failure.message == "delivery_in_private_backup")
                    "此文件来自只读备份，可预览或保存" else "无法定位：文件已移动、已更改或当前工作区不可用")
            }
            finally { busy = false }
        }
    }

    suspend fun <T> read(owner: String, block: (DeliveryReader) -> T): T = withContext(Dispatchers.IO) {
        val chat = controller()
        val db = chat.database.readableDatabase
        var pin: app.daiyu.android.workspace.ConversationWorkspaceRun? = null
        var live: DeliveryFiles? = null
        fun liveReader(): DeliveryFiles = live ?: chat.freezeConversationWorkspaceOnWorker(ConversationId(owner)).let {
            pin = it
            DeliveryFiles(activity.filesDir, it.resolved.hostDirectory).also { reader -> live = reader }
        }
        try {
            block(object : DeliveryReader {
                override fun checkSize(file: DeliveryFile): Boolean = restored.find(db, owner, file)?.let {
                    restored.checkSize(it, file)
                } ?: liveReader().checkSize(file)

                override fun stage(file: DeliveryFile, output: java.io.OutputStream, cancelled: () -> Boolean) {
                    val record = restored.find(db, owner, file)
                    if (record != null) restored.stage(record, file, output, cancelled)
                    else liveReader().stage(file, output, cancelled)
                }
            })
        } finally { pin?.close() }
    }

    /** Each grant addresses a unique verified copy. Replacing the original cannot change an outstanding URI. */
    suspend fun stage(owner: String, file: DeliveryFile): File {
        val job = currentCoroutineContext()[Job]
        return read(owner) { source ->
            stageCopy(activity, file) { source.stage(file, it) { job?.isActive == false } }
        }
    }

    private fun send(owner: String, file: DeliveryFile, action: DeliveryAction) {
        if (action == DeliveryAction.INSTALL && file.extension != "apk") return
        if (action == DeliveryAction.OPEN && file.mime == APK_MIME) return
        busy = true
        activity.lifecycleScope.launch {
            var staged: File? = null
            try {
                val copy = stage(owner, file)
                staged = copy
                if (!current(owner) || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
                launchCopy(activity, file, copy, action)
                staged = null // the recipient may open it asynchronously
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { notify(if (staged == null) "文件已更改、不可用或空间不足" else "无法打开，请尝试保存到手机") }
            finally {
                busy = false
                staged?.let { withContext(NonCancellable + Dispatchers.IO) { discard(it) } }
            }
        }
    }

    private fun export(request: Save, uri: Uri) {
        busy = true
        activity.lifecycleScope.launch {
            var done = 0
            try {
                val resolver = activity.contentResolver
                for (file in request.items) {
                    if (!current(request.owner)) break
                    val copy = stage(request.owner, file)
                    try {
                        if (!current(request.owner)) break
                        withContext(Dispatchers.IO) {
                            val out = if (request.items.size == 1) uri else {
                                val parent = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
                                checkNotNull(DocumentsContract.createDocument(resolver, parent, file.mime, file.name))
                            }
                            checkNotNull(resolver.openOutputStream(out, "wt")).use { sink ->
                                copy.inputStream().use { it.copyTo(sink) }
                            }
                        }
                        done++
                    } finally { withContext(NonCancellable + Dispatchers.IO) { discard(copy) } }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* report only confirmed copies below */ }
            finally { busy = false }
            if (current(request.owner)) notify(if (done == request.items.size) "已保存 $done 个文件" else "保存未完成：$done/${request.items.size}")
        }
    }

    companion object {
        fun stageCopy(activity: android.content.Context, file: NamedFile, write: (java.io.OutputStream) -> Unit): File {
            require(file.name.isNotBlank() && file.name !in listOf(".", "..") && '/' !in file.name && '\\' !in file.name)
            val cache = File(activity.cacheDir, "delivery-out")
            check(cache.isDirectory || cache.mkdirs() || cache.isDirectory)
            check(!Files.isSymbolicLink(cache.toPath()))
            val stale = System.currentTimeMillis() - 24L * 60 * 60 * 1000
            cache.listFiles()?.filter { it.lastModified() < stale && !Files.isSymbolicLink(it.toPath()) }?.forEach { dir ->
                dir.listFiles()?.forEach { it.delete() }
                dir.delete()
            }
            val folder = File(cache, UUID.randomUUID().toString())
            check(folder.mkdir())
            val target = File(folder, file.name)
            try {
                target.outputStream().use(write)
                return target
            } catch (failure: Throwable) {
                discard(target)
                throw failure
            }
        }

        @Suppress("DEPRECATION")
        fun launchCopy(activity: android.content.Context, file: NamedFile, copy: File, action: DeliveryAction) {
            require(action == DeliveryAction.SHARE || action == DeliveryAction.OPEN && file.mime != APK_MIME ||
                action == DeliveryAction.INSTALL && file is DeliveryFile && file.extension == "apk")
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.delivery", copy)
            val stream = ClipData.newRawUri(file.name, uri)
            fun grant(intent: Intent) = intent.apply {
                clipData = stream
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            fun view(type: String) = grant(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type))
            val intent = when (action) {
                // The system installer owns source authorization and installation confirmation.
                DeliveryAction.INSTALL -> grant(Intent(Intent.ACTION_INSTALL_PACKAGE, uri))
                DeliveryAction.SHARE -> Intent.createChooser(grant(Intent(Intent.ACTION_SEND).setType(file.mime)
                    .putExtra(Intent.EXTRA_STREAM, uri)), "分享文件")
                else -> Intent.createChooser(view(file.mime), "用其他应用打开").apply {
                    if (file.textual && file.mime != "text/plain") putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(view("text/plain")))
                }
            }
            if (intent.action == Intent.ACTION_CHOOSER) intent.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                arrayOf(ComponentName(activity, app.daiyu.android.attachments.OpenAttachmentActivity::class.java)))
            activity.startActivity(intent)
        }

        fun discard(file: File) { file.delete(); file.parentFile?.delete() }
    }
}
