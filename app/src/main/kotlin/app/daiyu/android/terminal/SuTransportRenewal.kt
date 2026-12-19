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
    private data class Sample(val raw: String, val stamp: Stamp, val proof: String, val missingOnOpen: Boolean)
    @Volatile private var last: Sample? = null
    @Volatile private var confirmed: String? = null

    // Diagnostic metadata is not part of the proof, and cannot change an admission decision.
    // Keep a bounded history for comparisons against a task pin even after the one-entry cache rolls.
    private val unavailable = linkedMapOf<String, String>()
    private fun rememberFailure(proof: String, cause: String) = synchronized(unavailable) {
        unavailable[proof] = cause
        if (unavailable.size > 8) unavailable.remove(unavailable.keys.first())
    }
    private fun readStatus(proof: String): String = if (digestPattern.matches(image(proof))) "ok"
        else synchronized(unavailable) { unavailable[proof] ?: "unknown" }

    // Only a direct, already trusted regular file. No links, arbitrary command paths or privileged reads.
    internal fun capture(raw: String, leaf: StructStat): String {
        val key = stamp(leaf)
        last?.let { if (it.raw == raw && it.stamp == key) return it.proof }
        var cause = when {
            android.os.Build.VERSION.SDK_INT < 27 -> "unsupported"
            key.size !in 1..MAX_BYTES -> "size"
            else -> "unstable"
        }
        var missingOnOpen = false
        val image = if (android.os.Build.VERSION.SDK_INT < 27) null else try {
            digestFile(PATH, leaf) { missingOnOpen = true }
        } catch (e: android.system.ErrnoException) {
            cause = when (e.errno) {
                OsConstants.ENOENT -> "missing"
                OsConstants.EACCES, OsConstants.EPERM -> "denied"
                else -> "io"
            }
            null
        } catch (_: SecurityException) { cause = "denied"; null }
        catch (_: Exception) { cause = "io"; null }
        val result = encode(raw, leaf, image)
        if (image == null) rememberFailure(result, cause)
        last = Sample(raw, key, result, missingOnOpen)
        return result
    }

    internal fun digestFile(path: String, expected: StructStat): String? = digestFile(path, expected) {}

    private fun digestFile(path: String, expected: StructStat, missing: () -> Unit): String? {
        if (!OsConstants.S_ISREG(expected.st_mode) || expected.st_size !in 1..MAX_BYTES) return null
        val key = stamp(expected)
        val fd = try { Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or
            0x80000 /* O_CLOEXEC */, 0) } catch (e: android.system.ErrnoException) {
            if (e.errno == OsConstants.ENOENT) missing()
            throw e
        }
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

    // Only KSU virtual entries with an ENOENT open are candidates. A denied read or a
    // partially readable file must not become another way to accept a changed binary.
    internal fun virtualStamp(proof: String, rejected: (KsuWitness.Phase) -> Unit = {}): KsuWitness.Expected? {
        fun reject(phase: KsuWitness.Phase): KsuWitness.Expected? { rejected(phase); return null }
        val observation = last ?: return reject(KsuWitness.Phase.NO_SAMPLE)
        if (observation.proof != proof) return reject(KsuWitness.Phase.OTHER_SAMPLE)
        if (!proof.startsWith(PREFIX) || image(proof) != "-") return reject(KsuWitness.Phase.NOT_VIRTUAL)
        if (!observation.missingOnOpen || android.os.Build.VERSION.SDK_INT < 27) return reject(KsuWitness.Phase.NOT_MISSING)
        val s = observation.stamp
        if (s.uid != 0 || s.gid != 0 || s.mode != 0x81ed) return reject(KsuWitness.Phase.BAD_OWNER_MODE)
        if (s.size !in 1L..MAX_BYTES) return reject(KsuWitness.Phase.BAD_SIZE)
        return KsuWitness.Expected(s.dev, s.ino, s.size, s.mSec, s.mNs, s.cSec, s.cNs)
    }

    internal fun sameProgram(old: String, now: String, approved: String? = null): Boolean {
        if (!old.startsWith(PREFIX) || !now.startsWith(PREFIX) || !digestPattern.matches(shape(old)) ||
            shape(old) != shape(now) || '\n' !in old || '\n' !in now) return false
        if (approved == now) return true
        val hash = image(old)
        if (digestPattern.matches(hash)) return hash == image(now)
        if (hash != "-" || image(now) != "-") return false
        val expected = virtualStamp(now) ?: return false
        // A channel opened after a replacement cannot vouch for an older, unseen pin.
        return KsuWitness.equivalent(old, now, expected)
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

    // Never return the raw proof to a diagnostic consumer.
    internal fun readEvidence(proof: String): String = readStatus(proof)
    internal fun workspaceRejection(pin: List<String>, current: List<String>): String? {
        if (pin.size != current.size) return null
        val index = pin.indices.singleOrNull { pin[it] != current[it] } ?: return null
        if (!pin[index].startsWith(TRANSPORT + PREFIX) || !current[index].startsWith(TRANSPORT + PREFIX)) return null
        return classify(pin[index].removePrefix(TRANSPORT), current[index].removePrefix(TRANSPORT))
    }

    /** Post-rejection only. No new path lookup, command, probe or raw metadata in the journal. */
    fun rejection(old: List<BackendPathIdentity>, now: List<BackendPathIdentity>, eligible: Boolean): String {
        if (eligible) return "unconfirmed_exit"
        if (old.size != now.size) return "multiple_changes"
        val i = old.indices.singleOrNull { old[it] != now[it] } ?: return "multiple_changes"
        val a = old[i] as? BackendPathIdentity.ChrootTransport ?: return "unsupported_path"
        val b = now[i] as? BackendPathIdentity.ChrootTransport ?: return "unsupported_path"
        if (a.path != PATH || b.path != PATH) return "unsupported_path"
        return classify(a.identity, b.identity)
    }

    private fun classify(first: String, second: String): String {
        if (!first.startsWith(PREFIX) || !second.startsWith(PREFIX) || shape(first) != shape(second))
            return "different_chain"
        val before = readStatus(first)
        val after = readStatus(second)
        return if (before != "ok" || after != "ok") "proof_${before}_${after}"
            else if (image(first) != image(second)) "different_content" else "unsupported_path"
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
