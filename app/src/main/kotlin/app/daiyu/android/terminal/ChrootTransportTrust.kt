package app.daiyu.android.terminal

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File

/** Fixed system transports: inspect ownership/mode rather than su-specific access() hooks. */
internal object ChrootTransportTrust {
    enum class Component(val location: String) {
        SU("/system/bin/su"), CHROOT("/system/bin/chroot"), ENV("/system/bin/env"), SH("/system/bin/sh")
    }
    enum class Check {
        CALLER, ROOT_DIRECTORY, ANCESTOR_OWNER, FILE_OWNER, LINK_LIMIT, LINK_TARGET,
        ANCESTOR_WRITABLE, FILE_WRITABLE, ANCESTOR_TYPE, FILE_TYPE, EXECUTABLE,
        LSTAT_COMPONENT, LSTAT_ANCESTOR, LSTAT_LINK_TARGET, READLINK, PERMISSION, OTHER
    }
    // Keep the public error code stable; do not carry the original exception or any path.
    class Unavailable(val component: Component, val check: Check, errno: Int? = null) :
        IllegalStateException("linux_chroot_transport_unavailable") {
        val errno = errno?.takeIf { it in 1..4095 }
    }
    private class Rejected(val check: Check) : IllegalArgumentException("Failed requirement.")
    private fun verify(condition: Boolean, check: Check) {
        if (!condition) throw Rejected(check)
    }

    internal data class Entry(val uid: Int, val mode: Int, val link: String? = null,
        val dev: Long = 0, val ino: Long = 0)

    fun requireTrusted(file: File) { identity(file) }

    internal fun identity(file: File): String = identity(file, null)

    internal fun fixedIdentity(component: Component): String = try {
        identity(File(component.location), component)
    } catch (failure: Unavailable) {
        throw failure
    } catch (failure: Exception) {
        throw Unavailable(component, when (failure) {
            is Rejected -> failure.check
            is SecurityException -> Check.PERMISSION
            else -> Check.OTHER
        })
    }

    private fun identity(file: File, component: Component?): String {
        verify(android.os.Process.myUid() >= 10000, Check.CALLER)
        var direct = file.path == SuTransportRenewal.PATH
        var leaf: android.system.StructStat? = null
        val raw = requireTrusted(file) { path ->
            val stat = try { Os.lstat(path.path) } catch (failure: ErrnoException) {
                if (component == null) throw failure
                val check = when {
                    path == file -> Check.LSTAT_COMPONENT
                    file.toPath().startsWith(path.toPath()) -> Check.LSTAT_ANCESTOR
                    else -> Check.LSTAT_LINK_TARGET
                }
                throw Unavailable(component, check, failure.errno)
            }
            if (path == file) leaf = stat
            val target = if (OsConstants.S_ISLNK(stat.st_mode)) {
                direct = false
                try { Os.readlink(path.path) } catch (failure: ErrnoException) {
                    if (component == null) throw failure
                    throw Unavailable(component, Check.READLINK, failure.errno)
                }
            } else null
            Entry(stat.st_uid, stat.st_mode, target, stat.st_dev, stat.st_ino)
        }
        return if (direct) SuTransportRenewal.capture(raw, checkNotNull(leaf)) else raw
    }

    // Only after strict equality failed. The pin itself stays opaque to the caller and unchanged.
    internal fun difference(component: String, pinned: String, observed: String): String {
        val fields = listOf("path", "owner", "mode", "device", "inode", "link")
        // Same length-prefixed UTF-16 format as readAndRecord; no split on arbitrary link text.
        fun cursor(snapshot: String): () -> String? {
            var pos = 0
            return next@{
                val end = snapshot.indexOf(':', pos)
                if (end <= pos || end - pos > 9) return@next null
                val size = snapshot.substring(pos, end).toIntOrNull() ?: return@next null
                val start = end + 1
                if (size !in 0..(snapshot.length - start)) return@next null
                pos = start + size
                snapshot.substring(start, pos)
            }
        }
        val before = cursor(SuTransportRenewal.raw(pinned))
        val after = cursor(SuTransportRenewal.raw(observed))
        var location = "target"
        while (true) {
            for (field in fields) {
                val old = before() ?: return "transport"
                val current = after() ?: return "transport"
                if (field == "path") location = when {
                    old == component -> "component"
                    old == "/" || component.startsWith("$old/") -> "ancestor"
                    else -> "target"
                }
                if (old != current) return "transport:$location:$field"
            }
        }
    }

    internal fun requireTrusted(file: File, read: (File) -> Entry): String {
        require(file.isAbsolute && file.toPath() == file.toPath().normalize())
        val snapshot = StringBuilder()
        fun readAndRecord(path: File): Entry = read(path).also { entry ->
            for (part in listOf(path.path, entry.uid.toString(), entry.mode.toString(),
                entry.dev.toString(), entry.ino.toString(), entry.link?.let { "1$it" } ?: "0")) {
                snapshot.append(part.length).append(':').append(part)
            }
        }
        var links = 0
        fun inspect(input: File) {
            val path = input.toPath().normalize()
            require(path.isAbsolute)
            var current = path.root
            val root = readAndRecord(current.toFile())
            verify(root.uid == 0 && root.mode and 0xf000 == 0x4000 && root.mode and 0x12 == 0, Check.ROOT_DIRECTORY)
            val parts = path.map { it.toString() }
            for ((index, part) in parts.withIndex()) {
                current = current.resolve(part)
                val entry = readAndRecord(current.toFile())
                val leaf = index == parts.lastIndex
                verify(entry.uid == 0, if (leaf) Check.FILE_OWNER else Check.ANCESTOR_OWNER)
                if (entry.mode and 0xf000 == 0xa000) {
                    verify(++links <= 40, Check.LINK_LIMIT)
                    val target = File(requireNotNull(entry.link))
                    verify(target.path.isNotEmpty() && target.toPath().none { it.toString() in setOf(".", "..") },
                        Check.LINK_TARGET)
                    var resolved = if (target.isAbsolute) target.toPath() else current.parent.resolve(target.path)
                    for (remaining in parts.drop(index + 1)) resolved = resolved.resolve(remaining)
                    inspect(resolved.toFile())
                    return
                }
                verify(entry.mode and 0x12 == 0, if (leaf) Check.FILE_WRITABLE else Check.ANCESTOR_WRITABLE)
                verify(entry.mode and 0xf000 == (if (leaf) 0x8000 else 0x4000),
                    if (leaf) Check.FILE_TYPE else Check.ANCESTOR_TYPE)
                if (leaf) verify(entry.mode and 0x49 != 0, Check.EXECUTABLE)
            }
            require(parts.isNotEmpty())
        }
        inspect(file)
        return snapshot.toString()
    }
}
