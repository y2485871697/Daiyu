package app.daiyu.android.diagnostics

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DmrExportTest {
    @Test fun providerMustReturnExactlyTheFrozenContent() {
        val dir = Files.createTempDirectory("dmr-doc").toFile()
        try {
            val store = DiagnosticLogStore(java.io.File(dir, "diagnostic.json"))
            store.load()
            fun export(change: (ByteArray) -> ByteArray): ByteArray {
                val out = ByteArrayOutputStream()
                store.exportDocument(dir, { out }, { change(out.toByteArray()).inputStream() })
                return out.toByteArray()
            }
            val document = JSONObject(export { it }.toString(Charsets.UTF_8))
            assertTrue(document.has("memory_runtime"))
            assertThrows(IllegalStateException::class.java) { export { byteArrayOf() } }
            assertThrows(IllegalStateException::class.java) { export { it.copyOf(it.size - 1) } }
            assertThrows(IllegalStateException::class.java) { export { it + 0.toByte() } }
            assertThrows(IllegalStateException::class.java) { export { it.apply { this[0] = 0 } } }
            assertFalse(dir.listFiles().orEmpty().any { it.extension == "tmp" })
        } finally { dir.deleteRecursively() }
    }
}
