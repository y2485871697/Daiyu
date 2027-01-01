package app.daiyu.android.diagnostics

import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.io.Writer
import org.json.JSONArray
import org.json.JSONObject

/** Encode each section as it is produced. Never retain the frame log, all runtime
 * arrays, an aggregate JSON string and a byte copy together on the SAF path. */
internal class DiagnosticDocument(private val out: Writer) {
    private var first = true
    fun put(name: String, value: Any): DiagnosticDocument {
        out.write(if (first) "{" else ",")
        first = false
        out.write(JSONObject.quote(name)); out.write(":")
        write(value)
        return this
    }
    private fun write(value: Any?) {
        when (value) {
            is JSONObject -> {
                out.write("{")
                var comma = false
                val keys = value.keys()
                while (keys.hasNext()) {
                    if (comma) out.write(",")
                    comma = true
                    val key = keys.next()
                    out.write(JSONObject.quote(key)); out.write(":"); write(value.get(key))
                }
                out.write("}")
            }
            is JSONArray -> {
                out.write("[")
                for (i in 0 until value.length()) {
                    if (i != 0) out.write(",")
                    write(value.get(i))
                }
                out.write("]")
            }
            is String -> out.write(JSONObject.quote(value))
            is Number -> out.write(JSONObject.numberToString(value))
            is Boolean -> out.write(value.toString())
            null, JSONObject.NULL -> out.write("null")
            else -> error("unsupported_diagnostic_value")
        }
    }
    fun finish() { out.write("}"); out.flush() }
}

/** Freeze before opening the user's target. Provider writes are not atomic, so verify
 * exact bytes after closing the stream and never claim success for an empty/short file. */
internal fun DiagnosticLogStore.exportDocument(directory: File, output: () -> OutputStream, readBack: () -> InputStream) {
    val capacity = Dmr.chunkBytes(32 * 1024)
    Dmr.track(DmrArea.TASK, capacity * 2L, Dmr.owner()).use {
        val path = File.createTempFile("diagnostics-", ".tmp", directory)
        try {
            RandomAccessFile(path, "rw").use { spool ->
                // Unlink first on Android: even process death cannot leave a readable snapshot.
                if (File.separatorChar == '/') check(path.delete())
                val sink = object : OutputStream() {
                    override fun write(b: Int) = spool.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) = spool.write(b, off, len)
                }
                writeSnapshot(sink)
                check(spool.length() > 0L)
                val buffer = ByteArray(capacity)
                val mirror = ByteArray(capacity)
                spool.seek(0)
                output().use { destination ->
                    while (true) {
                        val count = spool.read(buffer)
                        if (count < 0) break
                        destination.write(buffer, 0, count)
                    }
                    destination.flush()
                }
                spool.seek(0)
                readBack().use { source ->
                    while (true) {
                        val count = spool.read(buffer)
                        if (count < 0) break
                        var offset = 0
                        while (offset < count) {
                            val n = source.read(mirror, offset, count - offset)
                            check(n > 0)
                            offset += n
                        }
                        for (i in 0 until count) check(buffer[i] == mirror[i])
                    }
                    check(source.read() == -1)
                }
            }
        } finally { if (path.exists()) path.delete() }
    }
}
