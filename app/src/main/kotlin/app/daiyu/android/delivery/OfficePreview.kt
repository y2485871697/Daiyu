package app.daiyu.android.delivery

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.DataInputStream
import java.io.StringReader
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

/** Small read-only OOXML subset. Never resolve URLs, open embedded objects or evaluate formulas. */
internal class OfficePreview(private val zip: ZipFile) {
    private var bytesLeft = 12L * 1024 * 1024
    private var partial = false

    fun read(extension: String): FileContentPreview = when (extension) {
        "docx" -> FileContentPreview("Word · 正文摘录", sections = listOf(
            PreviewSection("", textPart("word/document.xml", 65536))), partial = partial)
        "pptx" -> {
            val slides = parts("ppt", "presentation", "sldId", "slides", 50)
            val sections = slides.mapIndexed { i, (_, path) ->
                PreviewSection("第 ${i + 1} 页", textPart(path, 8192).ifBlank { "本页没有可预览的文字" })
            }
            FileContentPreview("演示文稿 · 文字摘录", sections = sections, partial = partial)
        }
        "xlsx" -> {
            val sheets = parts("xl", "workbook", "sheet", "worksheets", 8)
            val strings = sharedStrings()
            val tables = sheets.map { (name, path) -> sheet(name, path, strings) }
            FileContentPreview("Excel · 原始值", sheets = tables, partial = partial)
        }
        else -> error("Unsupported format")
    }

    // Parse with an explicit character source: neither an encoding declaration nor a BOM can
    // change the text checked for DTDs. Bound both declared and actual expanded bytes.
    private fun parse(path: String, start: (String, Attributes) -> Unit = { _, _ -> },
        end: (String) -> Unit = {}, content: (String, String) -> Unit = { _, _ -> }) {
        val entry = requireNotNull(zip.getEntry(path))
        require(entry.size in 1L..minOf(bytesLeft, 4L * 1024 * 1024))
        bytesLeft -= entry.size
        val bytes = ByteArray(entry.size.toInt())
        DataInputStream(zip.getInputStream(entry).buffered()).use {
            it.readFully(bytes)
            require(it.read() == -1)
        }
        val xml = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        require("<!DOCTYPE" !in xml && '\u0000' !in xml)
        val handler = object : DefaultHandler() {
            private val tags = ArrayList<String>()
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource = error("External entity")
            override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
                require(tags.size < 96)
                val tag = qName.ifEmpty { localName }.substringAfterLast(':')
                tags.add(tag)
                start(tag, attributes)
            }
            override fun characters(ch: CharArray, offset: Int, length: Int) {
                tags.lastOrNull()?.let { content(it, String(ch, offset, length)) }
            }
            override fun endElement(uri: String, localName: String, qName: String) {
                end(tags.removeAt(tags.lastIndex))
            }
        }
        SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(xml)), handler)
    }

    // Relationship order and part numbering need not match the order visible in Office.
    private fun parts(root: String, index: String, tagName: String, folder: String, limit: Int): List<Pair<String, String>> {
        val paths = mutableMapOf<String, String>()
        parse("$root/_rels/$index.xml.rels", start = { tag, attrs ->
            if (tag == "Relationship" && attrs.getValue("TargetMode") != "External") {
                val path = attrs.getValue("Target").orEmpty().removePrefix("/$root/")
                if (path.startsWith("$folder/") && path.endsWith(".xml") && '/' !in path.substringAfter('/')) {
                    require(paths.size < 4096)
                    paths[requireNotNull(attrs.getValue("Id"))] = "$root/$path"
                }
            }
        })
        val parts = mutableListOf<Pair<String, String>>()
        parse("$root/$index.xml", start = { tag, attrs ->
            if (tag == tagName && attrs.getValue("state").let { it == null || it == "visible" }) {
                val id = (0 until attrs.length).firstOrNull { attrs.getQName(it).endsWith(":id") }
                val path = id?.let { paths[attrs.getValue(it)] }
                if (path == null || parts.size == limit) partial = true
                else parts.add(attrs.getValue("name").orEmpty().take(64) to path)
            }
        })
        require(parts.isNotEmpty())
        return parts
    }

    private fun textPart(path: String, limit: Int): String {
        val text = StringBuilder()
        fun add(value: String) {
            val remaining = limit - text.length
            if (value.length > remaining) partial = true
            text.append(value.take(remaining))
        }
        parse(path, start = { tag, _ ->
            when (tag) {
                "br", "cr" -> add("\n")
                "tab" -> add("\t")
            }
        }, end = { if (it == "p") add("\n") }, content = { tag, value -> if (tag == "t") add(value) })
        return text.toString().trim()
    }

    private fun sharedStrings(): List<String> {
        val path = "xl/sharedStrings.xml"
        if (zip.getEntry(path) == null) return emptyList()
        val strings = mutableListOf<String>()
        val value = StringBuilder()
        parse(path, start = { tag, _ -> if (tag == "si") value.clear() }, end = { tag ->
            if (tag == "si" && strings.size < 50000) strings.add(value.toString())
        }, content = { tag, text -> if (tag == "t") value.append(text) })
        return strings
    }

    private fun sheet(name: String, path: String, strings: List<String>): PreviewSheet {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        var column = 0
        var type = ""
        var formula = false
        var clipped = false
        var remaining = 128 * 1024
        val value = StringBuilder()
        parse(path, start = { tag, attrs ->
            when (tag) {
                "row" -> {
                    row = mutableListOf()
                    val number = attrs.getValue("r")?.toIntOrNull() ?: (rows.size + 1)
                    while (rows.size < PREVIEW_ROWS && rows.size + 1 < number) rows.add(emptyList())
                }
                "c" -> {
                    column = attrs.getValue("r")?.let { cellColumn(it) } ?: row.size
                    type = attrs.getValue("t").orEmpty()
                    formula = false
                    value.clear()
                }
                "f" -> formula = true
            }
        }, end = { tag ->
            when (tag) {
                "c" -> if (column !in 0 until PREVIEW_COLUMNS || rows.size >= PREVIEW_ROWS) clipped = true else {
                    while (row.size <= column) row.add("")
                    val raw = value.toString()
                    val cell = when {
                        raw.isEmpty() && formula -> "（公式无缓存值）"
                        type == "s" -> strings.getOrNull(raw.toIntOrNull() ?: -1) ?: run { clipped = true; "…" }
                        type == "b" -> if (raw == "1") "TRUE" else "FALSE"
                        else -> raw
                    }
                    val count = minOf(remaining, CELL_CHARS, cell.length)
                    remaining -= count
                    row[column] = if (count < cell.length) { clipped = true; cell.take(count) + "…" } else cell
                }
                "row" -> if (rows.size < PREVIEW_ROWS) rows.add(row) else clipped = true
            }
        }, content = { tag, text -> if (tag == "v" || tag == "t") value.append(text) })
        return PreviewSheet(name, rows, clipped)
    }

    private fun cellColumn(reference: String): Int {
        var index = 0
        for (c in reference) {
            if (c !in 'A'..'Z' || index > PREVIEW_COLUMNS) break
            index = index * 26 + (c - 'A') + 1
        }
        return index - 1
    }
}
