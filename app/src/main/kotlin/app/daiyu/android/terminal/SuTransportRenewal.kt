package app.daiyu.android.terminal

import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.security.MessageDigest

/** A supplementary proof, never a replacement for the full path walk or the per-command UID probe. */
internal object SuTransportRenewal {
    const val PATH = "/system/bin/su"
    private const val PREFIX = "su-v1:"
    private const val TRANSPORT = "chroot-transport\n"
    private const val MAX_BYTES = 32L * 1024 * 1024
    private data class Stamp(val dev: Long, val ino: Long, val uid: Int, val gid: Int, val mode: Int,
        val size: Long, val mSec: Long, val mNs: Long, val cSec: Long, val cNs: Long)
    private fun stamp(s: StructStat) = if (android.os.Build.VERSION.SDK_INT >= 27)
        Stamp(s.st_dev, s.st_ino, s.st_uid, s.st_gid, s.st_mode, s.st_size,
            s.st_mtim.tv_sec, s.st_mtim.tv_nsec, s.st_ctim.tv_sec, s.st_ctim.tv_nsec)
    else Stamp(s.st_dev, s.st_ino, s.st_uid, s.st_gid, s.st_mode, s.st_size,
        s.st_mtime, 0, s.st_ctime, 0)
    private data class Sample(val raw: String, val stamp: Stamp, val proof: String)
    @Volatile private var last: Sample? = null
    @Volatile private var confirmed: String? = null

    // Only a direct, already trusted regular file. No links, arbitrary command paths or privileged reads.
    internal fun capture(raw: String, leaf: StructStat): String {
        val key = stamp(leaf)
        last?.let { if (it.raw == raw && it.stamp == key) return it.proof }
        val image = if (android.os.Build.VERSION.SDK_INT < 27) null else
            try { digestFile(PATH, leaf) } catch (_: Exception) { null }
        val result = encode(raw, leaf, image)
        last = Sample(raw, key, result)
        return result
    }

    internal fun digestFile(path: String, expected: StructStat): String? {
        if (!OsConstants.S_ISREG(expected.st_mode) || expected.st_size !in 1..MAX_BYTES) return null
        val key = stamp(expected)
        val fd = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or
            0x80000 /* O_CLOEXEC */, 0)
        try {
            if (stamp(Os.fstat(fd)) != key) return null
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            var remaining = key.size
            while (remaining > 0) {
                val n = Os.read(fd, buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (n <= 0) return null
                digest.update(buffer, 0, n)
                remaining -= n
            }
            if (Os.read(fd, buffer, 0, 1) != 0 || stamp(Os.fstat(fd)) != key || stamp(Os.lstat(path)) != key) return null
            return hex(digest.digest())
        } finally { Os.close(fd) }
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    // Keep the strict pin too. Shape includes every ancestor and all leaf fields except the inode.
    internal fun encode(raw: String, leaf: StructStat, image: String?): String {
        val ino = leaf.st_ino.toString()
        val tail = "${ino.length}:${ino}1:0"
        if (!raw.endsWith(tail)) return raw
        val fixed = raw.dropLast(tail.length) + "|gid=${leaf.st_gid}"
        val shape = hex(MessageDigest.getInstance("SHA-256").digest(fixed.toByteArray()))
        return "$PREFIX$shape:${image ?: "-"}:${stamp(leaf)}\n$raw"
    }

    fun raw(value: String): String = if (value.startsWith(PREFIX)) value.substringAfter('\n') else value
    private fun shape(value: String) = value.removePrefix(PREFIX).substringBefore(':')
    private fun image(value: String) = value.removePrefix(PREFIX).substringAfter(':').substringBefore(':')
    private val digestPattern = Regex("[0-9a-f]{64}")

    internal fun sameProgram(old: String, now: String, approved: String? = null): Boolean {
        if (!old.startsWith(PREFIX) || !now.startsWith(PREFIX) || !digestPattern.matches(shape(old)) ||
            shape(old) != shape(now) || '\n' !in old || '\n' !in now) return false
        if (approved == now) return true
        val hash = image(old)
        return digestPattern.matches(hash) && hash == image(now)
    }

    /** Settings only, after explicit user selection and successful UID=0 probe. Never authorizes an old command. */
    fun confirmForNewLaunches(verified: String) {
        confirmed = verified.takeIf { it.startsWith(PREFIX) }
    }

    fun installationMatches(old: List<String>, now: List<String>, newLaunch: Boolean = false): Boolean {
        if (old == now) return true
        if (old.size != now.size) return false
        val approval = if (newLaunch) confirmed else null
        var changed = false
        for (i in old.indices) {
            if (old[i] == now[i]) continue
            if (changed || !old[i].startsWith(TRANSPORT) || !now[i].startsWith(TRANSPORT) ||
                !sameProgram(old[i].removePrefix(TRANSPORT), now[i].removePrefix(TRANSPORT), approval)) return false
            changed = true
        }
        return changed
    }

    fun canReuse(old: List<BackendPathIdentity>, now: List<BackendPathIdentity>): Boolean {
        if (old.size != now.size) return false
        var changed = false
        for (i in old.indices) {
            if (old[i] == now[i]) continue
            val a = old[i] as? BackendPathIdentity.ChrootTransport ?: return false
            val b = now[i] as? BackendPathIdentity.ChrootTransport ?: return false
            if (changed || i == 0 || a.path != PATH || b.path != PATH || !sameProgram(a.identity, b.identity)) return false
            changed = true
        }
        return changed
    }
}
