package app.daiyu.android.spacemanagement

import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.Process
import android.os.storage.StorageManager
import android.system.Os
import android.system.OsConstants
import app.daiyu.android.ChatApplication
import app.daiyu.android.attachments.OpenedFileStore
import app.daiyu.android.terminal.LinuxBackupProcess
import app.daiyu.android.terminal.LinuxStorage
import app.daiyu.android.terminal.TerminalApplicationState
import app.daiyu.android.runningmode.AndroidRunningModeStore
import app.daiyu.android.runningmode.RunningMode
import java.io.File
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class Space(val title: String) {
    LINUX("Linux 工具环境"), CHAT("会话与上下文"), CACHE("应用缓存"), WORK("工作区"),
    MEDIA("图片与视频"), TERMINAL("终端记录"), OTHER("应用及其他")
}
internal enum class Reclaim(val title: String) { TEMP("Linux 临时文件"), DELIVERY("文件交付缓存"), APT("APT 软件包缓存") }
internal data class UsageSnapshot(
    val parts: Map<Space, Map<String, Long>>, val system: Long?, val partial: Boolean,
    val linux: LinuxStorage?, val deliveries: List<CacheEntry>,
    val linuxError: String? = null, val incomplete: Set<Space> = emptySet(),
) {
    val sizes = parts.mapValues { it.value.values.sum() }
    val total = sizes.values.sum()
    val suggestions = mapOf(Reclaim.TEMP to (linux?.proof?.get(0)?.toLong() ?: 0L),
        Reclaim.DELIVERY to deliveries.sumOf { it.bytes }, Reclaim.APT to (linux?.proof?.get(1)?.toLong() ?: 0L))
    fun selectable(kind: Reclaim) = suggestions.getValue(kind) > 0 &&
        (kind == Reclaim.DELIVERY || (linux != null && linux.blocked == null))
    val available = Reclaim.entries.filter(::selectable).sumOf { suggestions.getValue(it) }
}

internal fun storageFailure(reason: String?): String = when (reason) {
    "linux_environment_not_selected" -> "未选择环境"
    "linux_root_mode_required", "linux_backup_permission_denied", "linux_backup_root_required" -> "需要 Root 权限"
    "linux_rootfs_in_use", "linux_environment_in_use" -> "正在使用"
    "linux_runner_generation_unknown" -> "占用待确认"
    "linux_backup_mounted_directory" -> "存在挂载目录"
    "linux_storage_limit" -> "目录规模超限"
    "linux_storage_changed" -> "目录已变化，请刷新"
    "linux_catalog_loading" -> "环境加载中"
    "linux_trusted_installation_unavailable", "linux_trusted_installation_mismatch" -> "环境不可用"
    else -> "扫描失败"
}
internal fun storageSize(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> String.format(Locale.ROOT, "%.2f GB", bytes / 1e9)
    bytes >= 1_000_000 -> String.format(Locale.ROOT, "%.0f MB", bytes / 1e6)
    bytes > 0 -> "${(bytes / 1000).coerceAtLeast(1)} KB"
    else -> "0 MB"
}

internal fun storagePart(path: String): Pair<Space, String> {
    val first = path.substringBefore('/')
    val relative = path.substringAfter('/', "")
    val child = relative.substringBefore('/')
    return when (first) {
        "cache", "code_cache" -> Space.CACHE to when (child) {
            "delivery-out" -> "文件交付缓存"
            "WebView" -> "网页缓存"
            "message-video-covers-v1", "message-image-thumbnails-v1" -> "缩略图"
            else -> "其他缓存"
        }
        "databases" -> if (child.startsWith("conversations.db")) Space.CHAT to "会话数据库" else Space.OTHER to "其他数据库"
        "no_backup" -> Space.OTHER to if (child == "speech") "语音资源" else "本地数据"
        "files" -> when (child) {
            "linux-installations", "linux-chroot-installations" -> Space.LINUX to when {
                "/rootfs/tmp/" in "$path/" -> "临时目录"
                "/rootfs/var/cache/apt/" in "$path/" -> "软件包缓存"
                else -> "系统与依赖"
            }
            "workspace" -> Space.WORK to when {
                "/.git/" in "$path/" -> "Git 版本记录"
                path.endsWith(".apk", ignoreCase = true) -> "安装包"
                else -> "项目文件"
            }
            OpenedFileStore.COPY_DIRECTORY -> Space.CHAT to "历史附件"
            "neutral-context-blobs" -> Space.CHAT to "上下文数据"
            "media-video-assets" -> Space.MEDIA to "视频"
            "media-message-images", "media-screen-images", "media-draft-images" -> Space.MEDIA to "图片"
            "terminal-journal" -> Space.TERMINAL to "终端执行日志"
            "terminal-jobs" -> Space.TERMINAL to "任务记录"
            "terminal-command-pty", "user-terminal" -> Space.TERMINAL to "交互终端记录"
            else -> Space.OTHER to "本地数据"
        }
        else -> Space.OTHER to "本地数据"
    }
}

/** A cold start can enter settings before the selected installation has loaded. */
internal suspend fun awaitStorageCatalog(states: StateFlow<TerminalApplicationState>): TerminalApplicationState =
    withTimeoutOrNull(5_000L) { states.first { it != TerminalApplicationState.Loading } } ?: states.value

internal object StorageUsage {
    private val gate = Mutex()
    private suspend fun linux(context: Context, old: LinuxStorage? = null, mask: Int = 0): LinuxStorage {
        val provider = (context.applicationContext as ChatApplication).terminalProvider
        val state = if (mask == 0) awaitStorageCatalog(provider.state) else provider.state.value
        if (state == TerminalApplicationState.Loading) error("linux_catalog_loading")
        val owner = (state as? TerminalApplicationState.Ready)?.application ?: error("linux_trusted_installation_unavailable")
        val process = LinuxBackupProcess(context)
        if (mask == 0) return owner.readSelectedStorage(process, System.currentTimeMillis() / 1000 - 86401)
        val preview = checkNotNull(old)
        return owner.withSelectedRootfsBackup { installation ->
            process.storage(installation, preview.cutoff, preview, mask)
        }
    }

    /** Entry and explicit refresh build both totals and the read-only preview. */
    suspend fun scan(context: Context): UsageSnapshot = gate.withLock {
        coroutineScope {
            val selected = async(Dispatchers.IO) {
                try { linux(context) to null }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { null to storageFailure(error.message) }
            }
            val fixed = async(Dispatchers.IO) {
                if (AndroidRunningModeStore.get(context).mode.value != RunningMode.ROOT) return@async null to null
                val process = LinuxBackupProcess(context)
                val work = runCatching { process.workspaceUsage() }.getOrNull()
                currentCoroutineContext().ensureActive()
                work to runCatching { process.diagnosticUsage() }.getOrNull()
            }
            val system = runCatching {
                val stats = checkNotNull(context.getSystemService(StorageStatsManager::class.java))
                val uuid = checkNotNull(context.getSystemService(StorageManager::class.java)).getUuidForPath(context.dataDir)
                stats.queryStatsForUid(uuid, Process.myUid())
            }.getOrNull()
            val (guest, linuxError) = selected.await()
            val (work, diagnostics) = fixed.await()
            collect(context, system, guest, linuxError, work, diagnostics)
        }
    }

    private suspend fun collect(context: Context, system: android.app.usage.StorageStats?, guest: LinuxStorage?,
        linuxError: String?, work: List<Long>?, diagnostics: Long?): UsageSnapshot {
        val job = currentCoroutineContext()
        val parts = Space.entries.associateWith { linkedMapOf<String, Long>() }
        fun add(group: Space, part: String, size: Long) {
            val values = parts.getValue(group)
            values[part] = (values[part] ?: 0L) + size
        }
        // Skip exactly the successful subtrees, never a whole category or device-protected sibling.
        val skip = mutableSetOf<File>()
        val files = context.filesDir.canonicalFile
        if (work != null) {
            skip += File(files, "workspace")
            listOf("Git 版本记录", "安装包", "项目文件").forEachIndexed { i, name -> add(Space.WORK, name, work[i]) }
        }
        if (diagnostics != null) {
            skip += File(files, "diagnostic-backups")
            add(Space.OTHER, "诊断备份", diagnostics)
        }
        if (guest != null) {
            skip += guest.root.canonicalFile
            add(Space.LINUX, "临时目录", guest.tmp)
            add(Space.LINUX, "软件包缓存", guest.apt)
            add(Space.LINUX, "系统与依赖", guest.total - guest.tmp - guest.apt)
        }
        val mounts = runCatching { File("/proc/self/mountinfo").useLines { lines ->
            lines.mapNotNull { it.split(' ', limit = 6).getOrNull(4)?.replace("\\040", " ") }.toSet()
        } }.getOrNull()
        val incomplete = mutableSetOf<Space>()
        val partial = mounts == null || system == null
        val seen = hashSetOf<Pair<Long, Long>>()
        fun visit(base: File) {
            val root = base.canonicalFile
            val device = Os.lstat(root.path).st_dev
            // Stream siblings instead of queuing a whole tree. A failed subtree cannot exhaust
            // a shared entry budget and silently truncate later categories or the second root.
            fun walk(file: File, depth: Int) {
                job.ensureActive()
                if (file in skip || (file != root && mounts?.contains(file.path) == true)) return
                val path = file.path.removePrefix(root.path).removePrefix("/")
                val (group, part) = storagePart(path)
                val stat = try { Os.lstat(file.path) } catch (e: android.system.ErrnoException) {
                    if (e.errno != OsConstants.ENOENT) incomplete += group
                    return
                }
                if (stat.st_dev != device || (stat.st_nlink > 1 && !seen.add(stat.st_dev to stat.st_ino))) return
                add(group, part, stat.st_blocks * 512L)
                if (!OsConstants.S_ISDIR(stat.st_mode)) return
                try {
                    if (depth >= 128 || file.canonicalFile != file ||
                        (mounts == null && (group == Space.LINUX || group == Space.WORK))) {
                        incomplete += group
                        return
                    }
                    Files.newDirectoryStream(file.toPath()).use { children ->
                        for (child in children) walk(child.toFile(), depth + 1)
                    }
                } catch (_: java.nio.file.NoSuchFileException) {
                    // A transient directory disappeared after lstat.
                } catch (_: java.io.IOException) { incomplete += group }
                catch (_: java.nio.file.DirectoryIteratorException) { incomplete += group }
                catch (_: SecurityException) { incomplete += group }
            }
            walk(root, 0)
        }
        visit(context.dataDir)
        val de = context.createDeviceProtectedStorageContext().dataDir
        if (de != context.dataDir && de.exists()) visit(de)
        job.ensureActive()
        add(Space.OTHER, "应用本体", system?.appBytes ?: File(context.applicationInfo.sourceDir).length())
        return UsageSnapshot(parts, system?.let { it.appBytes + it.dataBytes }, partial || incomplete.isNotEmpty(), guest,
            StorageCaches.delivery(context.cacheDir), linuxError, incomplete.toSet())
    }

    suspend fun clean(context: Context, snapshot: UsageSnapshot, selected: Set<Reclaim>): Boolean = gate.withLock {
        require(selected.isNotEmpty() && selected.all(snapshot::selectable))
        val mask = (if (Reclaim.TEMP in selected) 1 else 0) + (if (Reclaim.APT in selected) 2 else 0)
        if (mask != 0) linux(context, checkNotNull(snapshot.linux), mask)
        Reclaim.DELIVERY !in selected || StorageCaches.removeDelivery(context.cacheDir, snapshot.deliveries)
    }
}
