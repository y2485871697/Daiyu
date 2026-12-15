package app.daiyu.android.delivery

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.zip.ZipFile

internal const val PREVIEW_ROWS = 500
internal const val PREVIEW_COLUMNS = 48
internal const val CELL_CHARS = 2048
private const val TEXT_BYTES = 256 * 1024

internal data class PreviewSheet(val name: String, val rows: List<List<String>>, val partial: Boolean = false)
internal data class PreviewSection(val title: String, val text: String)
internal data class FileContentPreview(
    val label: String,
    val sheets: List<PreviewSheet> = emptyList(),
    val sections: List<PreviewSection> = emptyList(),
    val source: String? = null,
    val partial: Boolean = false,
)

internal val NamedFile.structuredPreview: Boolean get() = when (extension) {
    "csv", "tsv", "docx", "xlsx", "pptx", "zip" -> true
    else -> false
}

/** Only called on an already verified, private staging copy. No archive member is written to disk. */
internal fun readFileContentPreview(copy: File, extension: String): FileContentPreview {
    if (extension == "csv" || extension == "tsv") {
        val bytes = ByteArray(minOf(copy.length(), TEXT_BYTES.toLong()).toInt())
        copy.inputStream().use { java.io.DataInputStream(it).readFully(bytes) }
        val partial = copy.length() > bytes.size
        val text = when {
            bytes.size >= 2 && ((bytes[0] == (-1).toByte() && bytes[1] == (-2).toByte()) ||
                (bytes[0] == (-2).toByte() && bytes[1] == (-1).toByte())) -> String(bytes, Charsets.UTF_16)
            else -> try {
                // A bounded prefix may end inside a multibyte character.
                val decoder = Charsets.UTF_8.newDecoder()
                val output = java.nio.CharBuffer.allocate(bytes.size)
                val result = decoder.decode(ByteBuffer.wrap(bytes), output, !partial)
                if (result.isError) result.throwException()
                output.flip()
                output.toString().removePrefix("\uFEFF")
            } catch (_: CharacterCodingException) { String(bytes, Charset.forName("GB18030")) }
        }
        require('\u0000' !in text)
        val source = if (text.length > 16384) text.take(16384) + "\n…（仅预览前 16384 个字符）" else text.ifEmpty { "空文件" }
        return FileContentPreview(extension.uppercase(), source = source, sheets = listOf(
            delimitedPreview(text, if (extension == "tsv") '\t' else ',', partial)))
    }
    require(copy.length() <= 48L * 1024 * 1024)
    return ZipFile(copy).use { zip ->
        if (extension == "zip") {
            val sections = zip.entries().asSequence().take(PREVIEW_ROWS).map { entry ->
                val name = entry.name.take(512).filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
                PreviewSection(when {
                    entry.isDirectory -> "文件夹"
                    entry.size < 0 -> "文件"
                    else -> "${entry.size} B"
                }, if (entry.name.length > 512) "$name…" else name)
            }.toList()
            FileContentPreview("压缩包目录 · ${zip.size()} 项", sections = sections, partial = zip.size() > sections.size)
        } else OfficePreview(zip).read(extension)
    }
}

/** Quoted newlines belong to their cell. Never publish a cut-off record as a complete row. */
internal fun delimitedPreview(text: String, separator: Char, partial: Boolean): PreviewSheet {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val cell = StringBuilder()
    var quoted = false
    var clipped = partial
    var index = 0
    var recordStart = 0
    fun finishCell() {
        if (row.size < PREVIEW_COLUMNS) row.add(cell.toString()) else clipped = true
        cell.clear()
    }
    fun finishRow() {
        finishCell()
        rows.add(row)
        row = mutableListOf()
        recordStart = index
    }
    while (index < text.length && rows.size < PREVIEW_ROWS) {
        val ch = text[index++]
        when {
            ch == '"' && quoted && text.getOrNull(index) == '"' -> index++
            ch == '"' && (quoted || cell.isEmpty()) -> { quoted = !quoted; continue }
            !quoted && ch == separator -> { finishCell(); continue }
            !quoted && (ch == '\r' || ch == '\n') -> {
                if (ch == '\r' && text.getOrNull(index) == '\n') index++
                finishRow()
                continue
            }
        }
        if (cell.length < CELL_CHARS) cell.append(ch) else if (cell.length == CELL_CHARS) {
            cell.append('…')
            clipped = true
        }
    }
    if (index < text.length || quoted) clipped = true
    else if (!partial && recordStart < index) finishRow()
    return PreviewSheet("", rows, clipped)
}
