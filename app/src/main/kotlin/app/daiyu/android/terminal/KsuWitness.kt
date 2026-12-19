package app.daiyu.android.terminal

import android.os.Looper
import java.io.InputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Opt-in, process-local. Only foreground Settings can start a channel. Never start a new su
 * from a comparison, even after a timeout. The fixed script accepts no arguments or paths. */
internal object KsuWitness {
    private val lock = Any()
    private val enabled = MutableStateFlow(false)
    val active = enabled.asStateFlow()
    private var epoch = 0L
    @Volatile private var session: Session? = null
    private var starting = false
    private var enrolling: Process? = null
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

    private class Session(val process: Process, anchor: String, digest: String) {
        val pins = Pins(anchor, digest)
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

    internal fun measure(process: Process, expected: Expected, seconds: Long): String {
        val task = FutureTask<String> {
            process.outputStream.write(86) // V; not a command line
            process.outputStream.flush()
            checkNotNull(expected.accept(line(process.inputStream)))
        }
        Thread(task, "ksu-fixed-read").apply { isDaemon = true; start() }
        return task.get(seconds, TimeUnit.SECONDS)
    }

    private fun dispose(p: Process) {
        Thread({
            runCatching { p.outputStream.close() }
            runCatching { if (!p.waitFor(1, TimeUnit.SECONDS)) p.destroyForcibly() }
            runCatching { p.inputStream.close() }
            runCatching { p.errorStream.close() }
        }, "ksu-witness-close").apply { isDaemon = true; start() }
    }

    // A late EOF from an older session cannot revoke its successor.
    private fun detach(only: Session? = null) {
        val prior = synchronized(lock) {
            if (only != null && session !== only) return
            epoch++
            enrolling?.let { dispose(it) }
            enrolling = null
            val current = session
            session = null
            enabled.value = false
            current
        }
        prior?.let { dispose(it.process) }
    }
    fun stop() = detach()

    /** User gesture only. Acquire the initial measurement before publishing the session. */
    fun enable(stillAuthorized: () -> Boolean): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper())
        val ticket = synchronized(lock) {
            if (starting || session != null || !stillAuthorized()) return false
            starting = true
            epoch += 1
            epoch
        }
        var pending: Process? = null
        try {
            fun transport() = ChrootTransportTrust.Component.entries.map { ChrootTransportTrust.fixedIdentity(it) }
            val before = transport()
            val proof = ChrootTransportTrust.fixedIdentity(ChrootTransportTrust.Component.SU)
            val expected = SuTransportRenewal.virtualStamp(proof) ?: return false
            if (synchronized(lock) { epoch != ticket || !stillAuthorized() }) return false
            val builder = ProcessBuilder(SuTransportRenewal.PATH, "-c", SCRIPT).redirectErrorStream(true)
            builder.environment().apply { clear(); put("PATH", "/system/bin"); put("HOME", "/") }
            val p = builder.start()
            pending = p
            synchronized(lock) {
                if (epoch != ticket || !stillAuthorized()) return false
                enrolling = p
                pending = null
            }
            val hash = measure(p, expected, 45)
            if (transport() != before ||
                ChrootTransportTrust.fixedIdentity(ChrootTransportTrust.Component.SU) != proof) return false
            val opened = Session(p, proof, hash)
            synchronized(lock) {
                if (epoch != ticket || !stillAuthorized() || !p.isAlive) return false
                session = opened
                enrolling = null
                pending = null
                enabled.value = true
            }
            Thread({
                try { p.waitFor() } finally { detach(opened) }
            }, "ksu-witness-exit").apply { isDaemon = true; start() }
            return true
        } catch (_: Exception) { return false }
        finally {
            val failed = synchronized(lock) {
                val abandoned = enrolling
                enrolling = null
                starting = false
                abandoned
            }
            (failed ?: pending)?.let { dispose(it) }
        }
    }

    /** Never treat two missing digests as equal. Both exact pins must have been observed by
     * this very channel, with the same content. No new process, no retry on communication error. */
    fun equivalent(old: String, now: String, expected: Expected): Boolean {
        val current = session ?: return false
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        return synchronized(current) {
            if (session !== current || !current.process.isAlive || !current.pins.knows(old)) return@synchronized false
            if (current.pins.knows(now)) return@synchronized session === current && current.process.isAlive
            try {
                val hash = measure(current.process, expected, 4)
                if (!current.process.isAlive || session !== current ||
                    ChrootTransportTrust.fixedIdentity(ChrootTransportTrust.Component.SU) != now ||
                    !current.pins.record(old, now, hash)) {
                    detach(current)
                    return@synchronized false
                }
                session === current && current.process.isAlive
            } catch (_: Exception) { detach(current); false }
        }
    }

    internal val SCRIPT = """
set -eu
umask 077
export PATH=/system/bin LC_ALL=C TZ=UTC0
cd / || exit 1
[ "${'$'}(/system/bin/id -u)" = 0 ] || exit 1
file=/data/adb/ksud
fmt='%d:%i:%u:%g:%f:%s:%Y:%Z|%y|%z'
while IFS= read -r -n 1 req; do
    [ "${'$'}req" = V ] || exit 2
    [ "${'$'}(/system/bin/stat -c '%u:%g:%f' /data/adb)" = 0:0:41c0 ] || exit 3
    [ "${'$'}(/system/bin/stat -c '%u:%g:%f' "${'$'}file")" = 0:0:81ed ] || exit 4
    first=${'$'}(/system/bin/stat -c "${'$'}fmt" "${'$'}file") || exit 5
    bytes=${'$'}(/system/bin/stat -c %s "${'$'}file") || exit 6
    [ "${'$'}bytes" -ge 1 ] && [ "${'$'}bytes" -le 33554432 ] || exit 7
    {
        [ "${'$'}(/system/bin/stat -L -c "${'$'}fmt" /proc/self/fd/0)" = "${'$'}first" ] || exit 8
        sum=${'$'}(/system/bin/sha256sum) || exit 9
        [ "${'$'}(/system/bin/stat -L -c "${'$'}fmt" /proc/self/fd/0)" = "${'$'}first" ] || exit 10
    } < "${'$'}file"
    [ "${'$'}(/system/bin/stat -c "${'$'}fmt" "${'$'}file")" = "${'$'}first" ] || exit 11
    [ "${'$'}(/system/bin/stat -c "${'$'}fmt" /system/bin/su)" = "${'$'}first" ] || exit 12
    printf '%s|%s\n' "${'$'}first" "${'$'}{sum%% *}"
done
""".trimIndent()
}
