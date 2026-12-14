package app.daiyu.android.spacemanagement

import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.Process
import android.os.storage.StorageManager
import android.system.Os
import android.system.OsConstants
import app.daiyu.android.ChatApplication
import app.daiyu.android.terminal.LinuxBackupProcess
import app.daiyu.android.terminal.LinuxStorage
import app.daiyu.android.terminal.TerminalApplicationState
import java.io.File
import java.util.Locale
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
) {
    val sizes = parts.mapValues { it.value.values.sum() }
    val total = sizes.values.sum()
    val suggestions = mapOf(Reclaim.TEMP to (linux?.proof?.get(0)?.toLong() ?: 0L),
        Reclaim.DELIVERY to deliveries.sumOf { it.bytes }, Reclaim.APT to (linux?.proof?.get(1)?.toLong() ?: 0L))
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

internal object StorageUsage {
    private val gate = Mutex()
    private fun linux(context: Context, old: LinuxStorage? = null, mask: Int = 0): LinuxStorage {
        val provider = (context.applicationContext as ChatApplication).terminalProvider
        val owner = (provider.state.value as TerminalApplicationState.Ready).application
        return owner.withSelectedRootfsBackup { installation ->
            LinuxBackupProcess(context).storage(installation, old?.cutoff ?: System.currentTimeMillis() / 1000 - 86401, old, mask)
        }
    }

    /** Ordinary entry never starts a privileged process. A user-requested deep scan
     * can use the existing selected, idle Linux environment in its approved mode. */
    suspend fun scan(context: Context, deep: Boolean): UsageSnapshot = gate.withLock {
        val job = currentCoroutineContext()
        val system = runCatching {
            val stats = checkNotNull(context.getSystemService(StorageStatsManager::class.java))
            val uuid = checkNotNull(context.getSystemService(StorageManager::class.java)).getUuidForPath(context.dataDir)
            stats.queryStatsForUid(uuid, Process.myUid())
        }.getOrNull()
        val parts = Space.entries.associateWith { linkedMapOf<String, Long>() }
        fun add(group: Space, part: String, size: Long) {
            val values = parts.getValue(group)
            values[part] = (values[part] ?: 0L) + size
        }
        val guest = if (deep) runCatching { linux(context) }.getOrNull() else null
        if (guest != null) {
            add(Space.LINUX, "临时目录", guest.tmp)
            add(Space.LINUX, "软件包缓存", guest.apt)
            add(Space.LINUX, "系统与依赖", guest.total - guest.tmp - guest.apt)
        }
        val mounts = runCatching { File("/proc/self/mountinfo").useLines { lines ->
            lines.mapNotNull { it.split(' ', limit = 6).getOrNull(4)?.replace("\\040", " ") }.toSet()
        } }.getOrNull()
        var partial = mounts == null || system == null
        val seen = hashSetOf<Pair<Long, Long>>()
        var visited = 0
        fun visit(base: File) {
            val root = base.canonicalFile
            val device = Os.lstat(root.path).st_dev
            val stack = ArrayDeque<File>()
            stack.add(root)
            while (stack.isNotEmpty()) {
                job.ensureActive()
                if (++visited > 750_000) { partial = true; break }
                val file = stack.removeLast()
                if (file == guest?.root || (file != root && mounts?.contains(file.path) == true)) continue
                val stat = try { Os.lstat(file.path) } catch (_: Exception) { partial = true; continue }
                if (stat.st_dev != device || (stat.st_nlink > 1 && !seen.add(stat.st_dev to stat.st_ino))) continue
                val path = file.path.removePrefix(root.path).removePrefix("/")
                val (group, part) = storagePart(path)
                add(group, part, stat.st_blocks * 512L)
                if (!OsConstants.S_ISDIR(stat.st_mode)) continue
                if (file.canonicalFile != file || (mounts == null && (group == Space.LINUX || group == Space.WORK))) {
                    partial = true; continue
                }
                val children = file.listFiles()
                if (children == null || children.size + stack.size > 200_000) partial = true
                else stack.addAll(children.asList())
            }
        }
        visit(context.dataDir)
        val de = context.createDeviceProtectedStorageContext().dataDir
        if (de != context.dataDir && de.exists()) visit(de)
        add(Space.OTHER, "应用本体", system?.appBytes ?: File(context.applicationInfo.sourceDir).length())
        UsageSnapshot(parts, system?.let { it.appBytes + it.dataBytes }, partial, guest, StorageCaches.delivery(context.cacheDir))
    }

    suspend fun clean(context: Context, snapshot: UsageSnapshot, selected: Set<Reclaim>): Boolean = gate.withLock {
        require(selected.isNotEmpty() && selected.all { snapshot.suggestions.getValue(it) > 0 })
        val mask = (if (Reclaim.TEMP in selected) 1 else 0) + (if (Reclaim.APT in selected) 2 else 0)
        if (mask != 0) linux(context, checkNotNull(snapshot.linux), mask)
        Reclaim.DELIVERY !in selected || StorageCaches.removeDelivery(context.cacheDir, snapshot.deliveries)
    }
}
