package app.daiyu.android.terminal

import android.system.Os
import java.io.File
import java.security.MessageDigest

/** Standalone ART test: real file replacements in a private scratch directory. Never replaces or runs su. */
object SuTransportDeviceCheck {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args.single()).canonicalFile
        check(root.name.startsWith("dy-su-test-") && root.list()?.isEmpty() == true)
        val path = SuTransportRenewal.PATH
        val file = File(root, "fixture")
        val proof = SuTransportRenewal
        fun replace(text: String) {
            val temp = File(root, "next")
            temp.writeText(text)
            Os.rename(temp.path, file.path)
        }
        fun capture(ancestor: Long = 7, dev: Long = 42, mode: Int = 0x81ed, readable: Boolean = true): String {
            val stat = Os.lstat(file.path)
            val raw = ChrootTransportTrust.requireTrusted(File(path)) {
                if (it.path == path) ChrootTransportTrust.Entry(0, mode, dev = dev, ino = stat.st_ino)
                else ChrootTransportTrust.Entry(0, 0x41ed, dev = 1, ino = ancestor)
            }
            val digest = if (readable) checkNotNull(proof.digestFile(file.path, stat)) else null
            return proof.encode(raw, stat, digest)
        }
        fun registry(id: String, sh: String = "stable", name: String = path) = listOf(
            BackendPathIdentity.ChrootTransport("/system/bin/sh", sh), BackendPathIdentity.ChrootTransport(name, id))
        fun installation(id: String, fs: String = "original") = listOf(fs, "chroot-transport\n$id", "shell")
        replace("binary-1")
        val old = capture()
        val stat = Os.lstat(file.path)
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        check(proof.digestFile(file.path, stat) == hash)
        replace("binary-1")
        val copy = capture()
        check(proof.digestFile(file.path, stat) == null)
        check(old != copy && proof.canReuse(registry(old), registry(copy)))
        check(ChrootTransportTrust.difference(path, old, copy) == "transport:component:inode")
        check(proof.installationMatches(installation(old), installation(copy)))
        check(!proof.installationMatches(installation(old), installation(copy, "other")))
        check(!proof.canReuse(registry(old), registry(copy, "changed")))
        check(!proof.canReuse(registry(old, name = "other"), registry(copy, name = "other")))
        check(!proof.sameProgram(old, capture(ancestor = 8)))
        check(!proof.sameProgram(old, capture(dev = 43)))
        check(!proof.sameProgram(old, capture(mode = 0x81c0)))
        check(runCatching { capture(mode = 0x81ff) }.isFailure)
        check(!proof.sameProgram(old, capture(readable = false)))
        replace("binary-2")
        val upgrade = capture()
        check(!proof.canReuse(registry(old), registry(upgrade)))
        check(!proof.installationMatches(installation(old), installation(upgrade), true))
        proof.confirmForNewLaunches(upgrade)
        check(proof.installationMatches(installation(old), installation(upgrade), true))
        check(!proof.installationMatches(installation(old), installation(upgrade)))
        check(!proof.canReuse(registry(old), registry(upgrade)))
        replace("binary-3")
        check(!proof.installationMatches(installation(old), installation(capture()), true))
        check(file.delete())
        println("PASS: inode renewal, digest, race, trust, denial, explicit approval, old task isolation")
    }
}
