package app.daiyu.android.platform

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract

/** Explicit settings UI actions only. Never called from a Catalog leaf or a model request. */
internal object PlatformSettingsAccess {
    fun runtimePermissions(tool: PlatformReadTool, api: Int = Build.VERSION.SDK_INT): List<String> = when (tool) {
        PlatformReadTool.NETWORK -> if (api >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()
        PlatformReadTool.LAST_KNOWN_LOCATION -> listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        PlatformReadTool.CONTACTS -> listOf(Manifest.permission.READ_CONTACTS)
        PlatformReadTool.CALENDAR -> listOf(Manifest.permission.READ_CALENDAR)
        PlatformReadTool.MEDIA -> if (api >= 33) buildList {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
            add(Manifest.permission.READ_MEDIA_AUDIO)
            if (api >= 34) add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        } else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        else -> emptyList()
    }

    fun permissionRequest(tool: PlatformReadTool, permission: String, api: Int = Build.VERSION.SDK_INT): Array<String> {
        require(permission in runtimePermissions(tool, api))
        // Android 12+ fine requests must include coarse; the user's approximate choice remains valid.
        if (tool == PlatformReadTool.LAST_KNOWN_LOCATION && permission == Manifest.permission.ACCESS_FINE_LOCATION)
            return arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        // Android 14 lets the system present selected-only visual access, never treats it as full access.
        return if (api >= 34 && permission in listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO))
            arrayOf(permission, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) else arrayOf(permission)
    }

    fun status(context: Context, tool: PlatformReadTool): String = when (tool) {
        PlatformReadTool.LAST_KNOWN_LOCATION -> {
            val precision = when {
                hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) -> "精确"
                hasPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) -> "大致"
                else -> "未授权，调用将拒绝"
            }
            "前台位置权限：$precision；只读最多3个固定来源的已有缓存，可能无记录或已陈旧；不请求更新、不唤醒GPS、不后台定位、不读取SSID"
        }
        PlatformReadTool.NETWORK -> {
            val bluetooth = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_CONNECT else Manifest.permission.BLUETOOTH
            val missing = listOf(Manifest.permission.ACCESS_NETWORK_STATE, Manifest.permission.ACCESS_WIFI_STATE, bluetooth)
                .filterNot { hasPermission(context, it) }
            if (missing.isEmpty()) "网络/WiFi/蓝牙开关状态权限已授予；不读取SSID、地址或设备清单"
            else "缺少 ${missing.joinToString()}；对应网络/子状态读取将拒绝"
        }
        PlatformReadTool.CONTACTS, PlatformReadTool.CALENDAR -> {
            val missing = runtimePermissions(tool).filterNot { hasPermission(context, it) }
            if (missing.isEmpty()) "系统权限已授予（可随时在系统中撤回）" else "缺少 ${missing.joinToString()}；调用将拒绝"
        }
        PlatformReadTool.MEDIA -> {
            val granted = runtimePermissions(tool).filter { hasPermission(context, it) }
            "媒体按种类检查权限；未授权种类将拒绝。当前：${granted.joinToString().ifEmpty { "无" }}" +
                if (Build.VERSION.SDK_INT >= 34) "；仅选中视觉媒体不等于完整媒体库" else ""
        }
        PlatformReadTool.FILES -> "须精确持久化的只读SAF树授权；缺授权将拒绝；仅直接子项"
        PlatformReadTool.FILE_METADATA, PlatformReadTool.FILE_TEXT -> "须明确的content URI只读授权；缺授权将拒绝；不访问原始路径"
        PlatformReadTool.APPS -> "读取系统允许本应用可见的已安装应用；结果受系统策略和扫描上限约束"
        PlatformReadTool.NOTIFICATIONS -> "仅本应用当前通知；不读其他应用，不需要通知监听或发通知权限"
        PlatformReadTool.CROSS_APP_NOTIFICATIONS, PlatformReadTool.NOTIFICATION_HISTORY -> CrossAppNotifications.from(context).status()
        else -> "无需危险系统权限；SDK不可用或限制时安全拒绝"
    }

    fun pickerIntent(tree: Boolean): Intent = Intent(if (tree) Intent.ACTION_OPEN_DOCUMENT_TREE else Intent.ACTION_OPEN_DOCUMENT).apply {
        if (!tree) { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }

    /** A result never becomes an ambient filesystem grant or ancestor-tree grant. */
    fun acceptedUri(data: Intent, tree: Boolean): Uri? {
        if (data.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0) return null
        return readableUri(data, tree)
    }

    fun readableUri(data: Intent, tree: Boolean): Uri? {
        val uri = data.data ?: return null
        if (uri.toString().length > 2048) return null // Same bound as the existing Catalog URI schema.
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (data.flags and flags != flags || uri.scheme != "content" || uri.authority.isNullOrBlank() ||
            uri.userInfo != null || uri.fragment != null || DocumentsContract.isTreeUri(uri) != tree) return null
        // A descendant document URI with a tree prefix must not masquerade as its ancestor grant.
        if (tree && (uri.pathSegments.size != 2 || uri.pathSegments[0] != "tree" || uri.pathSegments[1].isEmpty() || uri.query != null)) return null
        return uri
    }
}

/** A single system permission can back both a manual share and a chat reference. */
internal class PlatformSafGrants internal constructor(private val preferences: android.content.SharedPreferences,
    private val persistedReads: () -> List<Uri>, private val takeRead: (Uri) -> Unit,
    private val releaseRead: (Uri) -> Unit,
    private val takeWrite: (Uri) -> Unit = {},
    private val writable: (Uri) -> Boolean = { false },
    private val resolvePath: (Uri, Boolean) -> String? = { _, _ -> null }) {
    constructor(context: Context) : this(context.getSharedPreferences("platform-read-saf", Context.MODE_PRIVATE),
        { context.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri } },
        { context.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) },
        { uri ->
            val write = context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
            context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or
                (if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0))
        },
        { context.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) },
        { uri -> context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission } },
        { uri, tree -> app.daiyu.android.references.TerminalReference.resolve(context, uri, tree) })

    fun path(uri: Uri, tree: Boolean): String? = resolvePath(uri, tree)

    fun canWrite(uri: Uri) = runCatching { writable(uri) }.getOrDefault(false)
    private fun requestWrite(uri: Uri, flags: Int) {
        val needed = Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (flags and needed == needed && !canWrite(uri)) runCatching { takeWrite(uri) }
    }

    private companion object {
        // The pre-release registry contains chat picks. Only an explicit share promotes a URI.
        const val CHAT = "exact-read-uris"
        const val MANUAL = "manual-read-uris"
        const val ORGANIZED = "chat-grants-organized"
        val lock = Any()
        var revision = 0L
        val receiving = mutableMapOf<String, PendingRead>()
    }

    private fun entries(key: String) = preferences.getStringSet(key, emptySet()).orEmpty().toSet()
    private fun visible(keys: Set<String>) = persistedReads().filter { it.toString() in keys }.distinct()
    fun grants(): List<Uri> = try { visible(entries(MANUAL) + entries(CHAT)) } catch (_: RuntimeException) { emptyList() }
    fun shared(): List<Uri> = try { visible(entries(MANUAL)) } catch (_: RuntimeException) { emptyList() }

    fun accept(data: Intent, tree: Boolean): Boolean = save(data, tree, manual = true)
    fun acceptChat(data: Intent, tree: Boolean): Boolean = save(data, tree, manual = false)

    private class PendingRead(var count: Int, var rollback: Boolean)

    /** Pin the exact URI until the editor has committed its draft. Never manufacture grant flags. */
    fun beginIncoming(uri: Uri, flags: Int): Boolean = synchronized(lock) {
        val raw = uri.toString()
        if (!DocumentReadPolicy.validUriEncoding(raw) || raw.any { it.isWhitespace() || it.isISOControl() } ||
            DocumentsContract.isTreeUri(uri)) return false
        try {
            val existing = uri in persistedReads()
            val registered = raw in entries(CHAT) || raw in entries(MANUAL)
            if (existing) {
                // Do not adopt unrelated system grants into the chat cleanup set.
                if (!registered) return false
                requestWrite(uri, flags)
            } else if (!save(Intent().setData(uri).setFlags(flags), tree = false, manual = false)) return false
            receiving.getOrPut(raw) { PendingRead(0, !existing && !registered) }.count++
            revision++
            true
        } catch (_: RuntimeException) { false }
    }

    fun endIncoming(uri: Uri, accepted: Boolean) = synchronized(lock) {
        val raw = uri.toString()
        val pending = receiving[raw] ?: return@synchronized
        if (accepted) pending.rollback = false
        if (--pending.count > 0) return@synchronized
        receiving.remove(raw)
        if (pending.rollback && raw !in entries(MANUAL) && raw in entries(CHAT)) {
            // A failed release remains registered for a later collection.
            runCatching { revoke(uri) }
        }
        Unit
    }

    private fun save(data: Intent, tree: Boolean, manual: Boolean): Boolean = synchronized(lock) {
        val uri = PlatformSettingsAccess.acceptedUri(data, tree) ?: return false
        val raw = uri.toString()
        try {
            val alreadyGranted = uri in persistedReads()
            val shares = entries(MANUAL)
            val chats = entries(CHAT)
            val shared = manual || (alreadyGranted && raw in shares)
            takeRead(uri)
            if (uri !in persistedReads()) return false
            revision++
            val saved = preferences.edit().putStringSet(MANUAL, if (shared) shares + raw else shares - raw)
                .putStringSet(CHAT, if (shared) chats - raw else chats + raw).commit()
            if (saved) {
                receiving[raw]?.rollback = false
                requestWrite(uri, data.flags)
            }
            if (!saved && !alreadyGranted) releaseRead(uri)
            saved
        } catch (_: RuntimeException) { false }
    }

    fun revoke(uri: Uri) = synchronized(lock) {
        require(uri in grants())
        revision++
        releaseRead(uri)
        val raw = uri.toString()
        check(preferences.edit().putStringSet(MANUAL, entries(MANUAL) - raw)
            .putStringSet(CHAT, entries(CHAT) - raw).commit())
    }

    /** The SQL snapshot never holds the grant lock. A concurrent pick invalidates the cleanup. */
    fun collectChatReads(initial: Boolean = false, retained: (Set<String>) -> Set<String>): Boolean {
        val (before, candidates, pinned) = synchronized(lock) {
            if (initial && preferences.getBoolean(ORGANIZED, false)) return true
            Triple(revision, entries(CHAT) - entries(MANUAL), receiving.keys.toSet())
        }
        if (candidates.isEmpty()) return !initial || preferences.edit().putBoolean(ORGANIZED, true).commit()
        val keep = retained(candidates)
        return synchronized(lock) {
            if (revision != before) return false
            val unused = candidates - keep - pinned
            for (uri in visible(unused)) {
                try { releaseRead(uri) } catch (_: RuntimeException) { /* verify actual state below */ }
            }
            val remaining = visible(candidates).mapTo(mutableSetOf()) { it.toString() }
            val complete = remaining.none { it in unused }
            revision++
            preferences.edit().putStringSet(CHAT, remaining).putBoolean(ORGANIZED, complete).commit() && complete
        }
    }
}
