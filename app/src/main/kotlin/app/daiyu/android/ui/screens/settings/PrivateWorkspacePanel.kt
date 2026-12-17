package app.daiyu.android.ui.screens.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import app.daiyu.android.delivery.DeliveryAction
import app.daiyu.android.delivery.DeliveryActions
import app.daiyu.android.delivery.DeliveryHtmlDocument
import app.daiyu.android.delivery.MAX_BROWSER_HTML_BYTES
import app.daiyu.android.delivery.NamedFile
import app.daiyu.android.ui.screens.browser.DeliveryHtmlBrowser
import app.daiyu.android.ui.screens.chat.conversation.FileMenuAction
import app.daiyu.android.ui.screens.chat.conversation.FilePreview
import app.daiyu.android.ui.screens.chat.conversation.fileMenuOptions
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.io.ByteArrayOutputStream
import java.io.File
import android.provider.OpenableColumns
import android.text.format.Formatter
import app.daiyu.android.ui.haptics.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import app.daiyu.android.ui.haptics.hapticClick
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.components.WorkspaceEntryDialogs
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.haptics.miuix.IconButton
import app.daiyu.android.ui.icons.DaiyuIcon
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import app.daiyu.android.workspace.PrivateWorkspaceFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private class WorkspaceTransfer(val directory: PrivateWorkspaceFiles.Entry?, val source: PrivateWorkspaceFiles.Entry?)
private class WorkspaceAction(val entry: PrivateWorkspaceFiles.Entry, val epoch: Long) : NamedFile {
    override val name get() = entry.name
}
private class WorkspaceNewFolder(val directory: PrivateWorkspaceFiles.Entry, val epoch: Long)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun rememberPrivateWorkspacePanel(suppliedFiles: PrivateWorkspaceFiles? = null,
    parentVisit: AtomicBoolean = remember { AtomicBoolean(true) }, initialFile: String? = null, onFileLocated: (Int) -> Unit = {},
    sharedBusy: () -> Boolean = { false }, onOccupied: (Boolean) -> Unit = {}, compact: Boolean = false,
    ownerCurrent: () -> Boolean = { true }, onDirectoryChanged: () -> Unit = {}): LinuxFilePanel {
    val context = LocalContext.current
    val files = suppliedFiles ?: remember(context) { PrivateWorkspaceFiles(context.applicationContext) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestOwnerCurrent by rememberUpdatedState(ownerCurrent)
    val scope = rememberCoroutineScope()
    val visit = remember(files, lifecycle) { AtomicBoolean(true) }
    val epoch = remember(files, lifecycle) { AtomicLong() }
    var locatedOnce by remember(files, initialFile) { mutableStateOf(false) }
    var listing by remember(files) { mutableStateOf<PrivateWorkspaceFiles.Listing?>(null) }
    var request by remember(files) { mutableStateOf<Any?>(null) }
    var readCancellation by remember(files) { mutableStateOf<AtomicBoolean?>(null) }
    var pending by remember(files) { mutableStateOf<WorkspaceTransfer?>(null) }
    var actions by remember(files) { mutableStateOf<WorkspaceAction?>(null) }
    var creating by remember(files) { mutableStateOf<WorkspaceNewFolder?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val transferred = remember(files) { AtomicLong() }
    var transferBytes by remember(files) { mutableLongStateOf(0L) }
    var transferTotal by remember(files) { mutableStateOf<Long?>(null) }
    var transferCancellation by remember(files) { mutableStateOf<AtomicBoolean?>(null) }
    var transferCancelling by remember(files) { mutableStateOf(false) }
    LaunchedEffect(transferCancellation) {
        while (transferCancellation != null) {
            transferBytes = transferred.get()
            delay(100)
        }
    }
    fun current() = visit.get() && parentVisit.get() && latestOwnerCurrent() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    fun permitted(at: Long) = visit.get() && parentVisit.get() && latestOwnerCurrent() && epoch.get() == at
    fun load(directory: PrivateWorkspaceFiles.Entry? = listing?.directory, parent: Boolean = false, clearNotice: Boolean = true) {
        if (!current() || busy || pending != null || creating != null || sharedBusy()) return
        actions = null
        readCancellation?.set(true)
        val cancellation = AtomicBoolean(false); readCancellation = cancellation
        val token = Any(); request = token
        val at = epoch.get()
        val target = initialFile.takeIf { !locatedOnce && directory == null && !parent }
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val cancelled = { !permitted(at) || cancellation.get() }
                    when {
                        target != null -> files.listAll(files.directoryAt(target.substringBeforeLast('/', ""), cancelled), cancelled)
                        parent && directory != null -> files.parentAll(directory, cancelled)
                        else -> files.listAll(directory, cancelled)
                    }
                }
                if (current() && permitted(at) && request === token) {
                    val changedDirectory = listing?.directory?.relative?.let { it != result.directory.relative } == true
                    listing = result
                    if (changedDirectory) onDirectoryChanged()
                    if (clearNotice) notice = null
                    if (target != null) {
                        locatedOnce = true
                        val index = result.entries.indexOfFirst { it.isLocatedFile(target) }
                        if (index >= 0) onFileLocated(index) else notice = "当前目录中已找不到交付文件"
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (current() && permitted(at) && request === token) {
                listing = null
                notice = if (target != null) "无法读取交付文件所在目录" else "私有目录未读取，请重试"
            } }
            finally { if (request === token) request = null }
        }
    }
    DisposableEffect(files, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) { epoch.incrementAndGet(); readCancellation?.set(true); request = null; actions = null; creating = null }
            if (event == Lifecycle.Event.ON_RESUME && pending == null && !busy) load()
        }
        lifecycle.addObserver(observer)
        onDispose { visit.set(false); epoch.incrementAndGet(); readCancellation?.set(true); request = null; pending = null; actions = null; creating = null; onOccupied(false); lifecycle.removeObserver(observer) }
    }
    fun transfer(uri: Uri?, importing: Boolean) {
        val ticket = pending ?: return
        if ((ticket.directory != null) != importing) return
        if (uri == null || uri.scheme != "content") { pending = null; onOccupied(false); return }
        scope.launch {
            var operation: Any? = null
            try {
                val at = lifecycle.withResumed {
                    check(visit.get() && parentVisit.get() && pending === ticket && !busy && !sharedBusy())
                    pending = null; notice = null; busy = true; readCancellation?.set(true); request = null
                    transferred.set(0); transferBytes = 0; transferTotal = ticket.source?.size
                    transferCancelling = false; transferCancellation = AtomicBoolean(false)
                    Any().also { operation = it; request = it }
                    epoch.get()
                }
                val cancellation = checkNotNull(transferCancellation)
                withContext(Dispatchers.IO) {
                    fun cancelled() = !permitted(at) || cancellation.get()
                    if (cancelled()) throw InterruptedException()
                    if (importing) {
                        val metadata = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) to
                                (if (cursor.isNull(1)) null else cursor.getLong(1).takeIf { it >= 0 }) else null
                        }
                        withContext(Dispatchers.Main) {
                            if (request === operation) transferTotal = metadata?.second
                        }
                        val name = metadata?.first ?: "文件"
                        files.importFile(checkNotNull(ticket.directory), name, {
                            if (cancelled()) throw InterruptedException()
                            checkNotNull(context.contentResolver.openInputStream(uri)) { "workspace_source_unavailable" }
                        }, ::cancelled, transferred::set)
                    } else files.exportFile(checkNotNull(ticket.source), {
                        if (cancelled()) throw InterruptedException()
                        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")) { "workspace_destination_unavailable" }
                    }, ::cancelled, transferred::set)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (current() && visit.get() && request === operation) notice = when {
                    transferCancellation?.get() == true || failure is InterruptedException ->
                        if (importing) "已取消导入；未发布不完整文件" else "已取消导出；目标可能包含部分内容"
                    generateSequence<Throwable>(failure) { it.cause }.any {
                        it.message == "workspace_storage_full" ||
                            it is android.system.ErrnoException && it.errno in setOf(android.system.OsConstants.ENOSPC,
                                android.system.OsConstants.EDQUOT)
                    } -> "存储空间不足，文件未完成传输；导入临时文件已清理"
                    failure is SecurityException -> "文件访问授权已失效，请重新选择文件"
                    else -> "文件传输失败，请刷新查看结果"
                }
            }
            finally {
                if (pending === ticket) pending = null
                onOccupied(false)
                if (operation != null) { transferBytes = transferred.get(); transferCancellation = null; busy = false; if (request === operation) request = null; if (current()) load(clearNotice = false) }
            }
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { transfer(it, true) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { transfer(it, false) }
    val action = actions
    fun actionCurrent(ticket: WorkspaceAction) = actions === ticket && current() && permitted(ticket.epoch) &&
        !busy && !sharedBusy() && pending == null && creating == null && request == null && listing?.entries?.any { it === ticket.entry } == true
    fun modify(ticket: WorkspaceAction, name: String?) {
        if (!actionCurrent(ticket)) return
        actions = null; notice = null; busy = true; onOccupied(true); readCancellation?.set(true)
        val token = Any(); request = token
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (name == null) files.deleteTree(ticket.entry) { !permitted(ticket.epoch) }
                    else files.rename(ticket.entry, name) { !permitted(ticket.epoch) }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (current() && request === token) notice = if (name == null)
                "删除未完成；部分内容可能已移除，请刷新检查" else "重命名失败；名称可能已存在或条目已变更" }
            finally { busy = false; onOccupied(false); if (request === token) request = null; if (current()) load(clearNotice = false) }
        }
    }
    if (action != null) key(action) {
        var selected by remember { mutableStateOf<FileMenuAction?>(null) }
        var html by remember { mutableStateOf<DeliveryHtmlDocument?>(null) }
        val choice = selected
        fun dismiss() { if (actions === action) actions = null }
        suspend fun stage(): File {
            val job = currentCoroutineContext()
            return DeliveryActions.stageCopy(context, action) { output ->
                files.copySelected(action.entry, output) { !job.isActive || !permitted(action.epoch) }
            }
        }
        if (choice == null) {
            WorkspaceEntryDialogs(action.entry.name, action.entry.directory, enabled = { actionCurrent(action) },
                onRename = { modify(action, it) }, onDelete = { modify(action, null) },
                onDismiss = { if (actions === action) actions = null },
                fileOptions = if (action.entry.directory || action.entry.symbolicLink) emptyList() else
                    fileMenuOptions(action) { if (actionCurrent(action)) selected = it },
                onExport = if (action.entry.directory) null else ({
                    if (actionCurrent(action)) {
                        actions = null; pending = WorkspaceTransfer(null, action.entry); onOccupied(true)
                        try { exporter.launch(action.entry.name) }
                        catch (_: Exception) { pending = null; onOccupied(false); notice = "未能打开导出选择器" }
                    }
                }))
        } else if (actionCurrent(action)) {
            when (choice) {
                FileMenuAction.PREVIEW -> FilePreview(action, stage = { stage() }, onDismiss = ::dismiss)
                FileMenuAction.BROWSE -> html?.let { DeliveryHtmlBrowser(it, onDismiss = ::dismiss) }
                else -> Unit
            }
            LaunchedEffect(choice) {
                var copy: File? = null
                try {
                    if (!actionCurrent(action)) return@LaunchedEffect
                    when (choice) {
                        FileMenuAction.PREVIEW -> return@LaunchedEffect
                        FileMenuAction.COPY -> {
                            checkNotNull(context.getSystemService(ClipboardManager::class.java))
                                .setPrimaryClip(ClipData.newPlainText("工作区相对路径", action.entry.relative))
                            notice = "已复制工作区相对路径"
                        }
                        FileMenuAction.BROWSE -> {
                            if (action.entry.size > MAX_BROWSER_HTML_BYTES) {
                                notice = "网页文件超过 2 MB，请选择用其他应用打开"
                            } else {
                                val document = withContext(Dispatchers.IO) {
                                    val output = ByteArrayOutputStream(action.entry.size.toInt())
                                    files.copySelected(action.entry, output) { !isActive || !permitted(action.epoch) }
                                    DeliveryHtmlDocument(action.name, output.toString("UTF-8").removePrefix("\uFEFF"))
                                }
                                if (actionCurrent(action)) html = document
                                return@LaunchedEffect
                            }
                        }
                        FileMenuAction.OPEN, FileMenuAction.SHARE -> {
                            val staged = withContext(Dispatchers.IO) { stage().also { copy = it } }
                            if (!actionCurrent(action)) return@LaunchedEffect
                            DeliveryActions.launchCopy(context, action, staged,
                                if (choice == FileMenuAction.SHARE) DeliveryAction.SHARE else DeliveryAction.OPEN)
                            copy = null // The recipient reads the private copy asynchronously.
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    if (actionCurrent(action)) notice = "文件操作失败，请刷新或检查文件是否可用"
                } finally {
                    copy?.let { withContext(NonCancellable + Dispatchers.IO) { DeliveryActions.discard(it) } }
                }
                dismiss()
            }
        }
    }
    val creation = creating
    if (creation != null) app.daiyu.android.ui.components.WorkspaceCreateFolderDialog(
        onConfirm = { name ->
            if (creating === creation && current() && permitted(creation.epoch) && !busy && !sharedBusy() &&
                pending == null && request == null && listing?.directory === creation.directory) {
                creating = null; notice = null; busy = true; onOccupied(true)
                val token = Any(); request = token
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { files.createDirectory(creation.directory, name) { !permitted(creation.epoch) } }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        if (current() && permitted(creation.epoch) && request === token) notice =
                            if (failure.message == "workspace_directory_exists") "同名文件或文件夹已存在"
                            else "新建文件夹未完成，请刷新检查目录"
                    } finally {
                        busy = false; onOccupied(false)
                        if (request === token) request = null
                        if (current()) load(clearNotice = false)
                    }
                }
            }
        }, onDismiss = { if (creating === creation) creating = null })
    val createFolder: (() -> Unit)? = if (current() && !busy && !sharedBusy() && pending == null && request == null &&
        creating == null && listing != null) ({
            val directory = listing?.directory
            if (current() && !busy && !sharedBusy() && pending == null && request == null && creating == null && directory != null) {
                actions = null; creating = WorkspaceNewFolder(directory, epoch.get())
            }
        }) else null
    val importFile: () -> Unit = {
        val directory = listing?.directory
        if (current() && !busy && !sharedBusy() && pending == null && request == null && directory != null && creating == null) {
            pending = WorkspaceTransfer(directory, null); onOccupied(true)
            try { importer.launch(arrayOf("*/*")) } catch (_: Exception) { pending = null; onOccupied(false); notice = "未能打开文件选择器" }
        }
    }
    return LinuxFilePanel(actions = {
        if (compact) {
            val controlsEnabled = current() && !busy && !sharedBusy() && pending == null && request == null && creating == null
            val importEnabled = controlsEnabled && listing != null
            val refreshFiles: () -> Unit = { load() }
            val semanticImport = hapticClick(importEnabled, importFile)
            val semanticRefresh = hapticClick(controlsEnabled, refreshFiles)
            // Miuix removes its clickable modifier when disabled; our explicit semantics
            // must then expose Disabled, not an action that reports success without doing anything.
            IconButton(onClick = importFile, enabled = importEnabled,
                modifier = Modifier.size(48.dp).testTag("workspace-private-import").semantics {
                    if (importEnabled) onClick { semanticImport(); true } else disabled()
                }) {
                DaiyuIcon(DaiyuIcons.Export, "上传文件", size = 22.dp)
            }
            IconButton(onClick = refreshFiles, enabled = controlsEnabled,
                modifier = Modifier.size(48.dp).testTag("workspace-private-refresh").semantics {
                    if (controlsEnabled) onClick { semanticRefresh(); true } else disabled()
                }) {
                DaiyuIcon(DaiyuIcons.Refresh, "刷新", size = 22.dp)
            }
        }
    }, content = {
        val shown = listing
        item(key = "private-workspace") {
            Column {
                if (!compact) {
                    SettingsSectionTitle("私有工作区")
                    SettingsNote("应用专属目录，与共享目录和 Linux 挂载分开。导入按可用存储空间处理，无固定单文件大小门槛；删除文件夹会同时删除其中的内容。")
                    SettingsCard { SettingsRow("导入文件", tag = "workspace-private-import", onClick = importFile) }
                }
                notice?.let { SettingsNote(it) }
                if (transferCancellation != null) {
                    val copied = Formatter.formatShortFileSize(context, transferBytes)
                    val total = transferTotal?.let { Formatter.formatShortFileSize(context, it) }
                    if (transferCancelling) SettingsNote("正在取消，等待当前读写结束")
                    else SettingsNote(if (total == null) "正在传输：$copied" else "正在传输：$copied / $total")
                    val cancellation = transferCancellation
                    SettingsRow("取消传输", tag = "workspace-private-cancel-transfer", onClick = {
                        if (current() && transferCancellation === cancellation) {
                            cancellation?.set(true)
                            transferCancelling = true
                        }
                    })
                } else if (busy) SettingsNote("正在处理私有文件")
                if (shown == null && notice != null && !busy && request == null) SettingsCard {
                    SettingsRow("重试读取目录", onClick = { load(null) }, tag = "workspace-private-retry")
                }
                if (shown != null) {
                    if (compact) LinuxFileDirectoryHeader(shown.directory.relative, "workspace-private-parent",
                        onParent = if (shown.directory.relative.isNotEmpty()) ({ load(parent = true) }) else null,
                        createTag = "workspace-private-create-folder", onCreate = createFolder)
                    else SettingsSectionTitle(shown.directory.relative.ifEmpty { "/" })
                    if (!compact && shown.directory.relative.isNotEmpty()) {
                        SettingsCard { SettingsRow("上级目录", onClick = { load(parent = true) }, tag = "workspace-private-parent") }
                    }
                    if (shown.entries.isEmpty()) {
                        if (compact) LinuxFileEmptyState("此私有目录为空") else SettingsNote("此私有目录为空")
                    }
                }
            }
        }
        if (shown != null) {
            items(shown.entries, key = { "workspace-private-entry:${it.relative}" }) { entry ->
                val renderedEpoch = epoch.get()
                fun entryCurrent() = current() && permitted(renderedEpoch) && listing === shown && !busy && !sharedBusy() && pending == null && creating == null && request == null
                val entryContent: @Composable () -> Unit = {
                    SettingsRow(entry.name, summary = if (compact) entry.relative else if (entry.directory) "目录" else Formatter.formatShortFileSize(context, entry.size),
                        leading = { SettingsIcon(if (entry.directory) DaiyuIcons.Folder else DaiyuIcons.File) },
                        modifier = (if (compact) Modifier.heightIn(min = 80.dp) else Modifier).combinedClickable(
                            enabled = current() && !busy && !sharedBusy() && pending == null && request == null,
                            onClick = { if (entryCurrent() && entry.directory) load(entry) },
                            onLongClickLabel = "文件操作", onLongClick = {
                                if (entryCurrent()) {
                                    actions = WorkspaceAction(entry, renderedEpoch)
                                }
                            }), tag = "workspace-private-entry:${entry.relative}")
                }
                if (compact) LinuxFileEntryCard(located = entry.isLocatedFile(initialFile)) { entryContent() }
                else SettingsCard { entryContent() }
            }
        }
    })
}
