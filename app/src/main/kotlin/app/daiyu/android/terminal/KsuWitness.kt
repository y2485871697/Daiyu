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
    // A failed join releases only the in-flight reservation. It never moves this boundary.
    // The only way to move the SU slot is an authenticated measurement on the old socket.
    private class Boundary(val snapshot: List<String>, val helper: File) {
        var pins: Pins? = null
        var latest = snapshot[ChrootTransportTrust.Component.SU.ordinal]
        fun matches(observed: List<String>, installed: File): Boolean =
            helper == installed && observed.size == snapshot.size && observed.indices.all { index ->
                observed[index] == if (index == ChrootTransportTrust.Component.SU.ordinal) latest else snapshot[index]
            }
    }
    private var boundary: Boundary? = null
    @Volatile private var modeEpoch = Any()

    // Process-local observations only. Keep the first failed join even if the next one succeeds.
    internal enum class Phase {
        NOT_STARTED, STOPPED, MODE, MAIN_THREAD, TRANSPORT, VIRTUAL_STAMP, SNAPSHOT,
        NO_SAMPLE, OTHER_SAMPLE, NOT_VIRTUAL, NOT_MISSING, BAD_OWNER_MODE, BAD_SIZE,
        HELPER, HELPER_MISMATCH, LISTEN, PENDING, LAUNCH_FAILED, WAIT_PEER, ACCEPT,
        PEER_UID, TIMEOUT_SETUP, WRITE, READ, EOF, INVALID_FRAME, METADATA, MTIME,
        CTIME, DIGEST_FORMAT, RECHECK, AUTHORIZATION, READY, NO_SESSION, UNSEEN_PIN,
        POLL, CONTENT, RENEWED, CACHED, REVOKED, BOUNDARY_CHANGED, DISCONNECTED,
        READER_UID, DIRECTORY, FILE_MODE, STAT, SIZE_READ, SIZE_RANGE, FD_BEFORE,
        HASH_READ, FD_AFTER, FILE_AFTER, SU_AFTER
    }
    private class Trace {
        @Volatile var origin = "none"
        @Volatile var setup = Phase.NOT_STARTED
        @Volatile var renewal = Phase.NOT_STARTED
        @Volatile var firstFailure: Phase? = null
    }
    @Volatile private var trace = Trace()
    internal fun diagnostic(): String = trace.let {
        "${it.origin}:${it.setup.name}:${it.renewal.name}:${it.firstFailure?.name ?: "NONE"}"
    }

    private val format = Regex("[0-9a-f]{64}")
    private val time = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\\.([0-9]{9}) [+]0000")

    internal data class Expected(val dev: Long, val ino: Long, val size: Long,
        val mSec: Long, val mNs: Long, val cSec: Long, val cNs: Long) {
        fun accept(line: String): String? = inspect(line) {}
        internal fun inspect(line: String, mark: (Phase) -> Unit): String? {
            mark(Phase.INVALID_FRAME)
            if (size !in 1L..33554432L || line.length > 320) return null
            val fields = line.split('|')
            if (fields.size != 4) {
                readerFailures[line]?.let(mark)
                return null
            }
            mark(Phase.METADATA)
            if (fields[0] != "$dev:$ino:0:0:81ed:$size:$mSec:$cSec") return null
            fun nanos(text: String) = time.matchEntire(text)?.groupValues?.get(1)?.toLongOrNull()
            mark(Phase.MTIME)
            if (nanos(fields[1]) != mNs) return null
            mark(Phase.CTIME)
            if (nanos(fields[2]) != cNs) return null
            mark(Phase.DIGEST_FORMAT)
            return fields[3].takeIf { format.matches(it) }
        }
    }

    internal class Pins(private val anchor: String, private val digest: String) {
        private val accepted = linkedSetOf(anchor)
        init { require(format.matches(digest)) }
        fun knows(pin: String) = pin in accepted
        fun confirms(pin: String, measured: String) = knows(pin) && measured == digest
        fun record(old: String, now: String, measured: String): Boolean {
            if (!confirms(old, measured)) return false
            if (accepted.size >= 32 && !knows(now)) accepted.remove(accepted.first { it != anchor })
            accepted.add(now)
            return true
        }
    }

    // Only these fixed negative replies are classified. They can never be proof frames.
    private val readerFailures = mapOf(
        "E1" to Phase.READER_UID, "E3" to Phase.DIRECTORY, "E4" to Phase.FILE_MODE,
        "E5" to Phase.STAT, "E6" to Phase.SIZE_READ, "E7" to Phase.SIZE_RANGE,
        "E8" to Phase.FD_BEFORE, "E9" to Phase.HASH_READ, "E10" to Phase.FD_AFTER,
        "E11" to Phase.FILE_AFTER, "E12" to Phase.SU_AFTER,
    )

    private fun line(input: InputStream, mark: (Phase) -> Unit): String {
        val out = StringBuilder()
        while (out.length <= 320) {
            val c = input.read()
            if (c == 10) return out.toString()
            if (c !in 32..126) mark(if (c == -1) Phase.EOF else Phase.INVALID_FRAME)
            check(c in 32..126)
            out.append(c.toChar())
        }
        mark(Phase.INVALID_FRAME)
        error("ksu_witness_frame")
    }

    private class Session(val socket: LocalSocket, val pins: Pins, val owner: Boundary)

    // No bytes are expected between requests. Only poll while holding the session monitor:
    // otherwise a concurrent legitimate reply could be mistaken for a dead channel.
    private fun idle(socket: LocalSocket): Boolean {
        val fd = StructPollfd().apply {
            this.fd = socket.fileDescriptor
            events = OsConstants.POLLIN.toShort()
        }
        return Os.poll(arrayOf(fd), 0) == 0
    }

    private fun retireIfDisconnected(current: Session) = synchronized(current) {
        if (session !== current || runCatching { idle(current.socket) }.getOrDefault(false)) return@synchronized
        synchronized(lock) {
            if (session === current) {
                session = null
                trace.renewal = Phase.DISCONNECTED
            }
        }
        drop(current.socket)
    }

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
        boundary = null
        modeEpoch = Any()
        trace = Trace().apply { setup = Phase.STOPPED }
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
        val epoch = modeEpoch
        if (su != SuTransportRenewal.PATH || !app.authorized()) return null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            trace.let { if (it.setup == Phase.NOT_STARTED) it.setup = Phase.MAIN_THREAD }
            return null
        }
        // Never take a session monitor under lock. No new launch, probe or command is issued here.
        session?.let { retireIfDisconnected(it) }
        return synchronized(lock) {
            if (modeEpoch !== epoch || pending != null || session != null || !app.authorized()) return@synchronized null
            try {
                trace.origin = if (installed == null) "android" else "chroot"
                trace.setup = Phase.TRANSPORT
                val snapshot = transport()
                val pin = ChrootTransportTrust.fixedIdentity(ChrootTransportTrust.Component.SU)
                trace.setup = Phase.VIRTUAL_STAMP
                val expected = SuTransportRenewal.virtualStamp(pin) { trace.setup = it } ?: return@synchronized null
                trace.setup = Phase.SNAPSHOT
                if (pin != snapshot[ChrootTransportTrust.Component.SU.ordinal]) return@synchronized null
                trace.setup = Phase.HELPER
                val helper = app.helper()
                trace.setup = Phase.HELPER_MISMATCH
                if (installed != null && installed != helper) return@synchronized null
                val previous = boundary
                if (previous != null && !previous.matches(snapshot, helper)) {
                    trace.setup = Phase.BOUNDARY_CHANGED
                    return@synchronized null
                }
                if (previous == null) boundary = Boundary(snapshot, helper)
                trace.setup = Phase.LISTEN
                val id = UUID.randomUUID().toString().replace("-", "")
                val command = prefix(helper, id)
                val join = Join(LocalServerSocket("dy-ksu-$id"), command, snapshot, pin, expected)
                trace.setup = Phase.PENDING
                pending = join
                join
            } catch (_: Exception) { null }
        }
    }

    internal fun accept(server: LocalServerSocket): LocalSocket = accept(server) {}
    private fun accept(server: LocalServerSocket, mark: (Phase) -> Unit): LocalSocket {
        mark(Phase.WAIT_PEER)
        val fd = StructPollfd().apply { this.fd = server.fileDescriptor; events = OsConstants.POLLIN.toShort() }
        check(Os.poll(arrayOf(fd), 1500) == 1 && (fd.revents.toInt() and OsConstants.POLLIN.toInt()) != 0)
        mark(Phase.ACCEPT)
        val peer = server.accept()
        try {
            mark(Phase.PEER_UID)
            check(peer.peerCredentials.uid == 0)
            mark(Phase.TIMEOUT_SETUP)
            peer.soTimeout = 2500
            return peer
        } catch (e: Exception) { drop(peer); throw e }
    }

    internal fun measure(socket: LocalSocket, expected: Expected): String = measure(socket, expected) {}
    private fun measure(socket: LocalSocket, expected: Expected, mark: (Phase) -> Unit): String {
        mark(Phase.WRITE)
        socket.outputStream.write(86) // V; not a command line
        socket.outputStream.flush()
        mark(Phase.READ)
        return checkNotNull(expected.inspect(line(socket.inputStream, mark), mark))
    }

    // Never turn a successful launch into a failure, or an unsuccessful one into a retry.
    fun finish(join: Join?, authorizedLaunch: Boolean) {
        if (join == null) return
        try {
            val observation = synchronized(lock) {
                if (pending !== join) return
                trace
            }
            if (!authorizedLaunch) { observation.setup = Phase.LAUNCH_FAILED; return }
            val peer = accept(join.server) { observation.setup = it }
            join.socket = peer
            if (synchronized(lock) { pending !== join }) return
            val hash = measure(peer, join.expected) { observation.setup = it }
            observation.setup = Phase.RECHECK
            if (transport() != join.transport || ChrootTransportTrust.fixedIdentity(ChrootTransportTrust.Component.SU) != join.pin) return
            synchronized(lock) {
                observation.setup = Phase.AUTHORIZATION
                if (pending === join && host?.authorized?.invoke() == true) {
                    val owner = checkNotNull(boundary)
                    observation.setup = Phase.CONTENT
                    val pins = owner.pins ?: Pins(join.pin, hash)
                    if (owner.latest != join.pin || !pins.confirms(join.pin, hash)) return
                    owner.pins = pins
                    session = Session(peer, pins, owner)
                    join.socket = null
                    observation.setup = Phase.READY
                }
            }
        } catch (_: Exception) { /* Unavailable proof: strict comparison remains in effect. */ }
        finally {
            synchronized(lock) {
                if (pending === join) {
                    if (session == null && trace.firstFailure == null) trace.firstFailure = trace.setup
                    pending = null
                }
            }
            join.close()
        }
    }

    fun equivalent(old: String, now: String, expected: Expected): Boolean {
        val observation = trace
        val current = session ?: run {
            if (observation.renewal == Phase.NOT_STARTED) observation.renewal = Phase.NO_SESSION
            return false
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            observation.renewal = Phase.MAIN_THREAD
            return false
        }
        return synchronized(current) {
            if (session !== current) return@synchronized false
            observation.renewal = Phase.MODE
            if (host?.authorized?.invoke() != true) return@synchronized false
            observation.renewal = Phase.UNSEEN_PIN
            if (!current.pins.knows(old)) return@synchronized false
            try {
                // Repeated lease checks of the same exact pin need not hash megabytes again.
                // No outstanding reply is permitted, so any event (including EOF) revokes it.
                if (current.owner.latest == now) {
                    observation.renewal = Phase.POLL
                    check(idle(current.socket))
                    return@synchronized (session === current && host?.authorized?.invoke() == true).also {
                        observation.renewal = if (it) Phase.CACHED else Phase.REVOKED
                    }
                }
                val hash = measure(current.socket, expected) { observation.renewal = it }
                observation.renewal = Phase.RECHECK
                check(ChrootTransportTrust.fixedIdentity(ChrootTransportTrust.Component.SU) == now)
                observation.renewal = Phase.CONTENT
                synchronized(lock) {
                    if (session !== current || boundary !== current.owner || host?.authorized?.invoke() != true) {
                        observation.renewal = Phase.REVOKED
                        false
                    } else {
                        check(current.pins.record(old, now, hash))
                        current.owner.latest = now
                        observation.renewal = Phase.RENEWED
                        true
                    }
                }
            } catch (_: Exception) {
                synchronized(lock) { if (session === current) session = null }
                drop(current.socket)
                false
            }
        }
    }
}
