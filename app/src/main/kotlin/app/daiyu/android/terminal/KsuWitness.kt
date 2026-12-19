package app.daiyu.android.terminal

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.File
import java.io.InputStream
import java.util.UUID

/** Piggyback on one already requested root launch. No su probe, launcher or retry here. */
internal object KsuWitness {
    private val lock = Any()
    private class Host(val authorized: () -> Boolean, val helper: () -> File)
    @Volatile private var host: Host? = null
    @Volatile private var session: Session? = null
    private var pending: Join? = null
    private var attempted = false
    private val format = Regex("[0-9a-f]{64}")
    private val time = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\\.([0-9]{9}) [+]0000")

    internal data class Expected(val dev: Long, val ino: Long, val size: Long,
        val mSec: Long, val mNs: Long, val cSec: Long, val cNs: Long) {
        fun accept(line: String): String? {
            if (size !in 1L..33554432L || line.length > 320) return null
            val fields = line.split('|')
            if (fields.size != 4 || fields[0] != "$dev:$ino:0:0:81ed:$size:$mSec:$cSec") return null
            fun nanos(text: String) = time.matchEntire(text)?.groupValues?.get(1)?.toLongOrNull()
            if (nanos(fields[1]) != mNs || nanos(fields[2]) != cNs) return null
            return fields[3].takeIf { format.matches(it) }
        }
    }

    internal class Pins(private val anchor: String, private val digest: String) {
        private val accepted = linkedSetOf(anchor)
        init { require(format.matches(digest)) }
        fun knows(pin: String) = pin in accepted
        fun record(old: String, now: String, measured: String): Boolean {
            if (!knows(old) || measured != digest) return false
            if (accepted.size >= 32 && !knows(now)) accepted.remove(accepted.first { it != anchor })
            accepted.add(now)
            return true
        }
    }

    private fun line(input: InputStream): String {
        val out = StringBuilder()
        while (out.length <= 320) {
            val c = input.read()
            if (c == 10) return out.toString()
            check(c in 32..126)
            out.append(c.toChar())
        }
        error("ksu_witness_frame")
    }

    private class Session(val socket: LocalSocket, val pins: Pins, var latest: String)

    internal class Join(val server: LocalServerSocket, val prefix: String,
                        val transport: List<String>, val pin: String, val expected: Expected) {
        @Volatile var socket: LocalSocket? = null
        fun close() {
            runCatching { server.close() }
            socket?.let { drop(it) }
        }
    }

    private fun drop(socket: LocalSocket) {
        runCatching { socket.shutdownOutput() }
        runCatching { socket.close() }
    }
    fun bind(authorized: () -> Boolean, helper: () -> File) {
        synchronized(lock) { if (host == null) host = Host(authorized, helper) }
    }
    fun stop() = synchronized(lock) {
        val old = session
        session = null
        pending?.close()
        pending = null
        attempted = false
        old?.let { drop(it.socket) }
        Unit
    }

    private fun transport() = ChrootTransportTrust.Component.entries.map { ChrootTransportTrust.fixedIdentity(it) }
    internal fun prefix(helper: File, id: String): String {
        require(id.matches(Regex("[0-9a-f]{32}")))
        val path = helper.path.replace("'", "'\"'\"'")
        // Never inherit the command's stdin, stdout, stderr or environment. The foreground
        // exec and its original exit/drain protocol are unchanged. No guest arguments here.
        return "/system/bin/env -i PATH=/system/bin HOME=/ '$path' --ksu-read-only $id " +
            "${android.os.Process.myUid()} ${android.os.Process.myPid()} </dev/null >/dev/null 2>&1 & "
    }

    fun prepare(su: String, installed: File? = null): Join? {
        val app = host ?: return null
        if (su != SuTransportRenewal.PATH || !app.authorized() || session != null ||
            Looper.myLooper() == Looper.getMainLooper()) return null
        return synchronized(lock) {
            if (attempted || pending != null || session != null || !app.authorized()) return@synchronized null
            try {
                val snapshot = transport()
                val pin = ChrootTransportTrust.fixedIdentity(ChrootTransportTrust.Component.SU)
                val expected = SuTransportRenewal.virtualStamp(pin) ?: return@synchronized null
                if (pin !in snapshot) return@synchronized null
                val helper = app.helper()
                if (installed != null && installed != helper) return@synchronized null
                val id = UUID.randomUUID().toString().replace("-", "")
                val command = prefix(helper, id)
                val join = Join(LocalServerSocket("dy-ksu-$id"), command, snapshot, pin, expected)
                attempted = true
                pending = join
                join
            } catch (_: Exception) { null }
        }
    }

    internal fun accept(server: LocalServerSocket): LocalSocket {
        val fd = StructPollfd().apply { this.fd = server.fileDescriptor; events = OsConstants.POLLIN.toShort() }
        check(Os.poll(arrayOf(fd), 1500) == 1 && (fd.revents.toInt() and OsConstants.POLLIN.toInt()) != 0)
        val peer = server.accept()
        try {
            check(peer.peerCredentials.uid == 0)
            peer.soTimeout = 2500
            return peer
        } catch (e: Exception) { drop(peer); throw e }
    }

    internal fun measure(socket: LocalSocket, expected: Expected): String {
        socket.outputStream.write(86) // V; not a command line
        socket.outputStream.flush()
        return checkNotNull(expected.accept(line(socket.inputStream)))
    }

    // Never turn a successful launch into a failure, or an unsuccessful one into a retry.
    fun finish(join: Join?, authorizedLaunch: Boolean) {
        if (join == null) return
        try {
            if (!authorizedLaunch || synchronized(lock) { pending !== join }) return
            val peer = accept(join.server)
            join.socket = peer
            if (synchronized(lock) { pending !== join }) return
            val hash = measure(peer, join.expected)
            if (transport() != join.transport || ChrootTransportTrust.fixedIdentity(ChrootTransportTrust.Component.SU) != join.pin) return
            synchronized(lock) {
                if (pending === join && host?.authorized?.invoke() == true) {
                    session = Session(peer, Pins(join.pin, hash), join.pin)
                    join.socket = null
                }
            }
        } catch (_: Exception) { /* Unavailable proof: strict comparison remains in effect. */ }
        finally {
            synchronized(lock) { if (pending === join) pending = null }
            join.close()
        }
    }

    fun equivalent(old: String, now: String, expected: Expected): Boolean {
        val current = session ?: return false
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        return synchronized(current) {
            if (session !== current || host?.authorized?.invoke() != true || !current.pins.knows(old)) return@synchronized false
            try {
                // Repeated lease checks of the same exact pin need not hash megabytes again.
                // No outstanding reply is permitted, so any event (including EOF) revokes it.
                if (current.latest == now) {
                    val fd = StructPollfd().apply {
                        this.fd = current.socket.fileDescriptor
                        events = OsConstants.POLLIN.toShort()
                    }
                    check(Os.poll(arrayOf(fd), 0) == 0)
                    return@synchronized session === current && host?.authorized?.invoke() == true
                }
                val hash = measure(current.socket, expected)
                check(ChrootTransportTrust.fixedIdentity(ChrootTransportTrust.Component.SU) == now)
                check(current.pins.record(old, now, hash))
                current.latest = now
                session === current && host?.authorized?.invoke() == true
            } catch (_: Exception) {
                synchronized(lock) { if (session === current) session = null }
                drop(current.socket)
                false
            }
        }
    }
}
