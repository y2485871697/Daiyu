package app.daiyu.android.terminal

import android.system.Os
import java.io.File
import java.security.MessageDigest

/** Standalone ART test: real file replacements in a private scratch directory. Never replaces or runs su. */
object SuTransportDeviceCheck {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args.first()).canonicalFile
        require(args.size == 1 || (args.size == 3 && args[1] == "--ksu-read-only"))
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
        fun reason(id: String, prior: String = old, eligible: Boolean = false) =
            proof.rejection(registry(prior), registry(id), eligible)
        check(reason(copy, eligible = true) == "unconfirmed_exit")
        check(reason(upgrade) == "different_content")
        check(proof.workspaceRejection(installation(old), installation(upgrade)) == "different_content")
        check(proof.workspaceRejection(installation(old), installation(upgrade, "other")) == null)
        check(reason(capture(ancestor = 9)) == "different_chain")
        check(reason(capture(readable = false)) == "proof_ok_unknown")
        val label = "reuse:su:transport:component:inode"
        fun parse(why: String) = app.daiyu.android.domain.tools.TerminalPathChange.parse(
            "backend_path_changed_not_executed", label, why)?.renewal
        check(parse("proof_missing_missing") == "proof_missing_missing")
        check(parse(reason(upgrade)) == "different_content")
        check(parse("proof_missing_" + file.path) == null && parse(hash) == null)
        check(!proof.installationMatches(installation(old), installation(upgrade), true))
        proof.confirmForNewLaunches(upgrade)
        check(proof.installationMatches(installation(old), installation(upgrade), true))
        check(!proof.installationMatches(installation(old), installation(upgrade)))
        check(!proof.canReuse(registry(old), registry(upgrade)))
        replace("binary-3")
        check(!proof.installationMatches(installation(old), installation(capture()), true))
        val pins = KsuWitness.Pins(old, hash)
        check(!pins.record("unseen", copy, hash) && !pins.knows(copy))
        check(!pins.record(old, copy, "") && !pins.record(old, copy, "f".repeat(64)))
        check(pins.record(old, copy, hash) && pins.knows(copy))
        check(!KsuWitness.Pins(copy, hash).knows(old))
        repeat(40) { check(pins.record(old, "next-$it", hash)) }
        check(pins.knows(old) && !pins.knows(copy))
        val expected = KsuWitness.Expected(10, 11, 12, 13, 14, 15, 16)
        val date = "1970-01-01 00:00:"
        val frame = "10:11:0:0:81ed:12:13:15|${date}13.000000014 +0000|${date}15.000000016 +0000|$hash"
        check(expected.accept(frame) == hash)
        check(expected.copy(ino = 12).accept(frame) == null)
        check(expected.copy(mNs = 1).accept(frame) == null)
        check(expected.accept(frame.replace("81ed", "81ff")) == null)
        check(expected.accept("$frame|extra") == null && expected.accept(frame.dropLast(1)) == null)
        check(file.delete())
        println("PASS: witness frame validation, hash mismatch, unseen pin, eviction, isolation")
        // Optional real-device read of the fixed path only; never execute it or look for another binary.
        val fixed = try { Os.lstat(path) } catch (_: Exception) { null }
        if (fixed != null && android.system.OsConstants.S_ISREG(fixed.st_mode)) {
            val ino = fixed.st_ino.toString()
            val observation = proof.capture("${ino.length}:${ino}1:0", fixed)
            println("DEVICE: callerUid=${Os.getuid()}, fixed su stat=ok, digest=${proof.readEvidence(observation)}")
        }
        if (args.size == 3) {
            check(Os.getuid() == 0 && fixed != null)
            val ino = fixed.st_ino.toString()
            val stamp = checkNotNull(proof.virtualStamp(proof.capture("${ino.length}:${ino}1:0", fixed)))
            val helper = File(args[2]).canonicalFile
            check(helper.isFile && helper.canExecute() && helper.name == "libdaiyu_pty.so")
            val id = java.util.UUID.randomUUID().toString().replace("-", "")
            val server = android.net.LocalServerSocket("dy-ksu-$id")
            val request = KsuWitness.prefix(helper, id) + "exec /system/bin/id -u"
            // Already running as root in this optional test. Do not request su or start a guest.
            val child = ProcessBuilder("/system/bin/sh", "-c", request).redirectErrorStream(true).start()
            try {
                check(child.waitFor(4, java.util.concurrent.TimeUnit.SECONDS) && child.exitValue() == 0)
                check(child.inputStream.bufferedReader().readText().trim() == "0")
                val peer = KsuWitness.accept(server)
                try {
                    val digest = KsuWitness.measure(peer, stamp)
                    check(digest == KsuWitness.measure(peer, stamp))
                    check(digest == proof.digestFile("/data/adb/ksud", fixed))
                    peer.shutdownOutput()
                    check(peer.inputStream.read() == -1)
                    println("PASS: foreground UID exit, authenticated socket, two live KSU readings, fd digest and EOF")
                } finally { peer.close() }
            } finally {
                server.close()
                if (child.isAlive) child.destroyForcibly()
            }
        }
        println("PASS: closed diagnostic vocabulary, unreadable, different image, multiple trust fields, settlement")
        println("PASS: inode renewal, digest, race, trust, denial, explicit approval, old task isolation")
    }
}
