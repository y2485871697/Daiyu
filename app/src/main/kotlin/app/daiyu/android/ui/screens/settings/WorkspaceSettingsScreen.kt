package app.daiyu.android.ui.screens.settings

import androidx.compose.ui.platform.LocalView
import app.daiyu.android.ui.haptics.TouchHaptics
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.miuix.IconButton
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onClick as semanticsClick
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.withResumed
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.platform.PlatformSettingsAccess
import app.daiyu.android.workspace.WorkspaceFilesAccess
import app.daiyu.android.workspace.WorkspaceListing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal enum class WorkspaceSettingsSection { ALL, FILES, SHARED }

private class WorkspaceRevoke(val uri: Uri)
private data class WorkspaceDirectoryPosition(val tree: Uri, val index: Int, val offset: Int)

@Composable
internal fun WorkspaceSettingsScreen(onBack: () -> Unit, modifier: Modifier = Modifier,
    suppliedAccess: WorkspaceFilesAccess? = null, engineeringUi: Boolean = false,
    section: WorkspaceSettingsSection = WorkspaceSettingsSection.ALL, pageTitle: String = "工作区",
    integratedLinux: Boolean = false, initialDelivery: app.daiyu.android.delivery.DeliveryWorkspaceLocation? = null, rootfs: app.daiyu.android.terminal.LinuxInstallation? = null,
    onOpenTerminal: (() -> Unit)? = null, createRootfsDirectory: RootfsDirectoryCreator? = null,
    ownerCurrent: () -> Boolean = { true }, onFileOccupied: (Boolean) -> Unit = {}) {
    val context = LocalContext.current
    val access = suppliedAccess ?: remember(context) { WorkspaceFilesAccess(context.applicationContext) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val visit = remember(access, lifecycle) { AtomicBoolean(true) }
    val epoch = remember(access, lifecycle) { AtomicLong() }
    var callbackEpoch by remember(access, lifecycle) { mutableLongStateOf(0L) }
    var grants by remember(access) { mutableStateOf<List<Uri>>(emptyList()) }
    var loaded by remember(access) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var privateOccupied by remember { mutableStateOf(false) }
    var location by remember(initialDelivery) { mutableStateOf(
        if (initialDelivery?.rootfs == null) LinuxFileLocation.WORKSPACE else LinuxFileLocation.ROOTFS) }
    val initialFileScope = remember(initialDelivery) { Any() }
    var fileScope by remember(initialFileScope) { mutableStateOf(initialFileScope) }
    val renderedScope = fileScope
    val showPrivate = if (integratedLinux) location == LinuxFileLocation.WORKSPACE else section != WorkspaceSettingsSection.SHARED
    val showShared = if (integratedLinux) location == LinuxFileLocation.SHARED else engineeringUi || section == WorkspaceSettingsSection.SHARED
    var notice by remember { mutableStateOf<String?>(null) }
    var listing by remember { mutableStateOf<WorkspaceListing?>(null) }
    var shownTree by remember { mutableStateOf<Uri?>(null) }
    var lastTree by remember { mutableStateOf<Uri?>(null) }
    var restoringDirectory by remember { mutableStateOf(false) }
    var listState by remember { mutableStateOf(LazyListState()) }
    var retainedPosition by remember(access) { mutableStateOf<WorkspaceDirectoryPosition?>(null) }
    val loadingListState = rememberLazyListState()
    var pendingTree by remember { mutableStateOf<Boolean?>(null) }
    var request by remember { mutableStateOf<AtomicBoolean?>(null) }
    var revoking by remember { mutableStateOf<WorkspaceRevoke?>(null) }
    fun current() = visit.get() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    fun sharingCurrent() = current() && showShared && fileScope === renderedScope
    fun invalidateRead() { request?.set(true); request = null; listing = null; shownTree = null; restoringDirectory = false }
    fun browse(uri: Uri, restoring: Boolean = false) {
        if (!current() || !restoring && !sharingCurrent() || busy || privateOccupied || !loaded || uri !in grants) return
        if (!restoring) retainedPosition = null
        invalidateRead(); notice = null; restoringDirectory = restoring
        val token = AtomicBoolean(false); request = token
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { access.files(uri) { !visit.get() || token.get() } }
                if (current() && request === token && !token.get()) {
                    retainedPosition?.takeIf { restoring && it.tree == uri }?.let {
                        listState = LazyListState(it.index, it.offset)
                    }
                    listing = result; shownTree = uri; lastTree = uri; retainedPosition = null
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (current() && request === token && !token.get()) { lastTree = null; retainedPosition = null; notice = "目录未读取，请刷新或重新选择" }
            }
            finally { if (request === token) { request = null; restoringDirectory = false } }
        }
    }
    fun refresh(clearNotice: Boolean = true) {
        if (!current() || busy || privateOccupied) return
        invalidateRead(); revoking = null; grants = emptyList(); loaded = false
        if (clearNotice) notice = null
        val token = AtomicBoolean(false); request = token
        scope.launch {
            try {
                val values = withContext(Dispatchers.IO) { access.grants() }
                if (current() && request === token && !token.get()) {
                    grants = values; loaded = true; request = null
                    val tree = lastTree
                    if (tree != null && tree in values) browse(tree, restoring = true)
                    else { lastTree = null; retainedPosition = null }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (current() && request === token && !token.get()) { grants = emptyList(); lastTree = null; retainedPosition = null; loaded = true; request = null; notice = "共享目录暂时不可用，请刷新或重新选择" } }
        }
    }
    DisposableEffect(access, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
            if (event == Lifecycle.Event.ON_PAUSE) {
                val tree = shownTree
                if (loaded && !restoringDirectory && tree != null && listing != null) {
                    retainedPosition = WorkspaceDirectoryPosition(tree,
                        listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
                }
                callbackEpoch = epoch.incrementAndGet(); invalidateRead(); revoking = null; grants = emptyList(); loaded = false
            }
        }
        lifecycle.addObserver(observer)
        onDispose { visit.set(false); onFileOccupied(false); invalidateRead(); lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(access) { refresh() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val tree = pendingTree
        pendingTree = null
        if (visit.get() && tree != null && result.resultCode == Activity.RESULT_OK && result.data != null) {
            val data = result.data!!
            busy = true; retainedPosition = null; invalidateRead()
            val admittedEpoch = epoch.get()
            scope.launch {
                try {
                    val accepted = withContext(Dispatchers.IO) { visit.get() && access.accept(data, tree) }
                    val values = withContext(Dispatchers.IO) { access.grants() }
                    lifecycle.withResumed {
                        if (current() && epoch.get() == admittedEpoch) {
                            grants = values; loaded = true
                            notice = if (accepted) "已添加共享${if (tree) "目录" else "文件"}" else "未取得有效的持久授权，请重新选择"
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    lifecycle.withResumed {
                        if (current() && epoch.get() == admittedEpoch) notice = "共享未确认成功，请刷新并检查系统授权"
                    }
                }
                finally { if (visit.get()) { busy = false; if (current() && (epoch.get() != admittedEpoch || !loaded)) refresh(clearNotice = false) } }
            }
        }
    }
    val pickerCallbackEpoch = callbackEpoch
    fun pick(tree: Boolean) {
        if (!sharingCurrent() || epoch.get() != pickerCallbackEpoch || busy || privateOccupied || pendingTree != null) return
        pendingTree = tree; revoking = null; retainedPosition = null; invalidateRead()
        try { picker.launch(PlatformSettingsAccess.pickerIntent(tree)) }
        catch (_: Exception) { pendingTree = null; notice = "未能打开系统文件选择器" }
    }
    fun copy(uri: Uri) {
        if (!sharingCurrent() || busy || privateOccupied || !loaded) return
        val available = uri in grants || listing?.files?.any { it.uri == uri } == true
        if (!available) return
        val admitted = epoch.get()
        val tree = DocumentsContract.isTreeUri(uri) && uri.pathSegments.size == 2
        scope.launch {
            val path = withContext(Dispatchers.IO) {
                app.daiyu.android.references.TerminalReference.resolve(context, uri, tree)
            }
            if (!sharingCurrent() || epoch.get() != admitted || !loaded) return@launch
            if (path == null) { notice = "该来源没有可用的本地路径"; return@launch }
            try {
                checkNotNull(context.getSystemService(ClipboardManager::class.java))
                    .setPrimaryClip(ClipData.newPlainText("本地路径", path))
                notice = "已复制本地路径"
            } catch (_: Exception) { notice = "本地路径未复制" }
        }
    }
    val revoke = revoking
    if (revoke != null) app.daiyu.android.ui.components.DaiyuConfirmDialog(
        title = "撤销共享授权", confirmText = "撤销", destructive = true, message = "${grantName(revoke.uri)}\n撤销后，本应用将无法再读取该目录或文件。不会删除原文件。",
        onDismiss = { if (revoking === revoke) revoking = null }, onConfirm = {
            if (sharingCurrent() && !busy && !privateOccupied && loaded && revoke.uri in grants && revoking === revoke) {
                revoking = null; busy = true; retainedPosition = null; invalidateRead()
                val admittedEpoch = epoch.get()
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { if (visit.get()) access.revoke(revoke.uri) }
                        val values = withContext(Dispatchers.IO) { access.grants() }
                        if (current() && epoch.get() == admittedEpoch) { grants = values; loaded = true; notice = "共享授权已撤销" }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { if (current() && epoch.get() == admittedEpoch) notice = "撤销未确认成功，请刷新并检查系统授权" }
                    finally { if (visit.get()) { busy = false; if (current() && (epoch.get() != admittedEpoch || !loaded)) refresh() } }
                }
            }
        })
    val back: () -> Unit = { if (current()) { visit.set(false); revoking = null; invalidateRead(); onBack() } }
    BackHandler { back() }
    val fileToLocate = initialDelivery.takeIf { fileScope === initialFileScope }
    val expectedRootfs = fileToLocate?.rootfs
    val rootfsMatches = expectedRootfs == null || (rootfs != null && rootfs.environmentId == expectedRootfs.environmentId &&
        rootfs.generation == expectedRootfs.generation && rootfs.rootfs == expectedRootfs.rootfs)
    // In files-only mode the location tabs and directory header precede the file rows.
    val revealFile: (Int) -> Unit = { index -> listState.requestScrollToItem(index + if (integratedLinux) 2 else 1) }
    val privatePanel = if (showPrivate) rememberPrivateWorkspacePanel(parentVisit = visit, compact = integratedLinux,
        initialFile = fileToLocate?.takeIf { it.rootfs == null }?.relative, onFileLocated = revealFile,
        onDirectoryChanged = { listState.requestScrollToItem(0) }, ownerCurrent = { ownerCurrent() && fileScope === renderedScope },
        sharedBusy = { busy || pendingTree != null }, onOccupied = {
            privateOccupied = it; onFileOccupied(it)
            if (!it && current() && !loaded) refresh(clearNotice = false)
        }) else null
    val rootfsPanel = if (integratedLinux && location == LinuxFileLocation.ROOTFS) key(rootfs) {
        rememberLinuxRootfsPanel(rootfs?.rootfs?.takeIf { rootfsMatches }, parentVisit = visit,
            initialFile = fileToLocate?.relative, onFileLocated = revealFile,
            onDirectoryChanged = { listState.requestScrollToItem(0) }, ownerCurrent = { ownerCurrent() && fileScope === renderedScope },
            sharedBusy = { busy || pendingTree != null }, onOccupied = { privateOccupied = it; onFileOccupied(it) },
            createDirectory = if (rootfs != null && createRootfsDirectory != null) ({ directory, name, cancelled ->
                createRootfsDirectory(rootfs, directory, name, cancelled)
            }) else null)
    } else null
    // Loading must not measure the retained position against a temporarily shorter list.
    SettingsScaffoldPage(title = if (integratedLinux && location == LinuxFileLocation.WORKSPACE) "工作区" else pageTitle,
        onBack = back, modifier = modifier, compactTitle = true,
        listState = if (showShared && (!loaded || restoringDirectory)) loadingListState else listState, actions = {
        privatePanel?.actions?.invoke()
        rootfsPanel?.actions?.invoke()
        if (integratedLinux && showShared) app.daiyu.android.ui.haptics.miuix.IconButton(
            onClick = { if (sharingCurrent()) refresh() },
            enabled = loaded && !busy && !privateOccupied && pendingTree == null && request == null,
            modifier = Modifier.size(48.dp).testTag("workspace-refresh")) {
            app.daiyu.android.ui.icons.DaiyuIcon(app.daiyu.android.ui.icons.DaiyuIcons.Refresh, "刷新", size = 22.dp)
        }
        if (onOpenTerminal != null) app.daiyu.android.ui.haptics.miuix.IconButton(onClick = {
            if (current() && !busy && !privateOccupied && pendingTree == null) onOpenTerminal()
        }, modifier = Modifier.size(48.dp).testTag("linux-open-terminal")) {
            app.daiyu.android.ui.icons.DaiyuIcon(app.daiyu.android.ui.icons.DaiyuIcons.Terminal, "终端")
        }
    }) {
        if (integratedLinux) item(key = "linux-file-locations") {
            LinuxFileLocationTabs(location, !busy && !privateOccupied && pendingTree == null) {
                if (current() && fileScope === renderedScope && !busy && !privateOccupied && pendingTree == null && location != it) {
                    invalidateRead(); lastTree = null; retainedPosition = null; revoking = null; notice = null; fileScope = Any(); location = it
                    listState.requestScrollToItem(0)
                    if (it == LinuxFileLocation.SHARED && !loaded) refresh(clearNotice = false)
                }
            }
        }
        privatePanel?.content?.invoke(this)
        rootfsPanel?.content?.invoke(this)
        if (showShared) {
        item(key = "sharing") {
            if (!integratedLinux) SettingsNote("默认申请读写，实际权限由文件来源决定。复制本地路径后可在 Android 终端使用。")
            SettingsCard {
                SettingsRow("共享目录", onClick = { pick(true) }, tag = "workspace-pick-directory")
                SettingsRow("共享文件", onClick = { pick(false) }, tag = "workspace-pick-file")
                if (!integratedLinux) SettingsRow("刷新", onClick = { if (sharingCurrent()) refresh() }, tag = "workspace-refresh")
            }
            notice?.let { SettingsNote(it) }
            if (busy) SettingsNote("正在读取共享状态")
            else if (loaded && request == null && grants.isEmpty()) {
                if (integratedLinux) LinuxFileEmptyState("还没有共享目录或文件")
                else SettingsNote("还没有共享目录或文件")
            }
        }
        grants.forEachIndexed { index, uri ->
            item(key = "grant:$uri") {
                WorkspaceGrantRow(uri, index, onBrowse = { browse(uri) }, onCopy = { copy(uri) }, onRevoke = {
                    if (sharingCurrent() && !busy && !privateOccupied && loaded && uri in grants) revoking = WorkspaceRevoke(uri)
                })
            }
        }
        listing?.let { result ->
            item(key = "files-heading") {
                SettingsSectionTitle("目录中的文件")
                if (result.files.isEmpty()) SettingsNote("此目录为空")
                if (result.truncated) SettingsNote("仅显示部分文件，请在系统文件选择器中缩小目录范围")
            }
            result.files.forEachIndexed { index, file ->
                item(key = "file:${shownTree}:${file.uri}") {
                    SettingsCard { SettingsRow(file.name, summary = if (integratedLinux) null else if (file.directory) "子目录 · 点击复制路径" else "点击复制文件路径",
                        tag = "workspace-file:$index", onClick = { copy(file.uri) }) }
                }
            }
        }
        }
    }
}

// Labels only. All operations retain the original, byte-exact URI.
private fun grantName(uri: Uri): String = uri.lastPathSegment.orEmpty().trimEnd('/')
    .substringAfterLast('/').substringAfterLast(':').filterNot { it.isISOControl() }.take(200)
    .ifBlank { if (DocumentsContract.isTreeUri(uri)) "共享目录" else "共享文件" }

@Composable
private fun WorkspaceGrantRow(uri: Uri, index: Int, onBrowse: () -> Unit, onCopy: () -> Unit, onRevoke: () -> Unit) {
    val tree = DocumentsContract.isTreeUri(uri)
    val colors = MiuixTheme.colorScheme
    val feedbackView = LocalView.current
    // A retained accessibility action must reach the page guard without touching a detached click node.
    fun Modifier.grantAction(label: String, click: () -> Unit) = semantics {
        semanticsClick(label) { TouchHaptics.action(feedbackView) { click() }; true }
    }
    val name = remember(uri) { grantName(uri) }
    val parent = remember(uri) {
        uri.lastPathSegment.orEmpty().substringBeforeLast('/', "").substringAfterLast('/').substringAfterLast(':')
            .filterNot { it.isISOControl() }.take(80)
    }
    val subtitle = if (tree) "目录 · 查看文件" else if (parent.isBlank()) "共享文件" else "$parent · 文件"
    SettingsCard {
        Row(Modifier.fillMaxWidth().testTag("workspace-grant:$index").padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val browse = if (tree) Modifier.testTag("workspace-browse:$index")
                .grantAction("查看文件", onBrowse).clickable(role = Role.Button, onClick = onBrowse) else Modifier
            Row(Modifier.weight(1f).then(browse).heightIn(min = 68.dp)
                .padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                DaiyuIcon(if (tree) DaiyuIcons.Folder else DaiyuIcons.File, null, tint = colors.primary, size = 22.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.onSurface,
                        style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, lineHeight = 20.sp))
                    Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariantSummary,
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 12.sp, lineHeight = 17.sp))
                }
            }
            IconButton(onClick = onCopy, modifier = Modifier.size(48.dp).testTag("workspace-copy:$index")
                .grantAction("复制引用", onCopy)) {
                DaiyuIcon(DaiyuIcons.Copy, "复制引用：$name", size = 20.dp, tint = colors.onSurfaceVariantSummary)
            }
            Box(Modifier.testTag("workspace-revoke:$index").grantAction("撤销共享：$name", onRevoke)
                .clickable(role = Role.Button, onClick = onRevoke).sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                Text("撤销", color = colors.error, style = MiuixTheme.textStyles.body2.copy(fontSize = 14.sp))
            }
        }
    }
}
