package app.daiyu.android.delivery

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FileContentPreviewTest {
    @get:Rule val temp = TemporaryFolder()

    private fun archive(extension: String, vararg parts: Pair<String, String>): FileContentPreview {
        val copy = temp.newFile()
        ZipOutputStream(copy.outputStream()).use { output ->
            for ((path, xml) in parts) {
                output.putNextEntry(ZipEntry(path))
                output.write(xml.toByteArray())
                output.closeEntry()
            }
        }
        return readFileContentPreview(copy, extension)
    }

    @Test fun slowFrameCsvKeepsTwentyColumnsAndStripsBom() {
        val file = temp.newFile()
        file.writeText("\uFEFF估算开始时间(UTC+8),页面," + (1..18).joinToString(",") + "\r\n" +
            "19:58:40.675,聊天,32.649" + ",0".repeat(17) + "\r\n")
        val sheet = readFileContentPreview(file, "csv").sheets.single()
        assertEquals(listOf(20, 20), sheet.rows.map { it.size })
        assertEquals("估算开始时间(UTC+8)", sheet.rows[0][0])
        assertEquals("32.649", sheet.rows[1][2])
        assertFalse(sheet.partial)
    }

    @Test fun escapedQuotesNewlinesTrailingEmptyAndTabArePreserved() {
        val sheet = delimitedPreview("\"a,b\",\"line\n\"\"two\"\"\",\r\n,=1+1,", ',', false)
        assertEquals(listOf(listOf("a,b", "line\n\"two\"", ""), listOf("", "=1+1", "")), sheet.rows)
        assertEquals(listOf("a,b", "c"), delimitedPreview("a,b\tc", '\t', false).rows.single())
    }

    @Test fun chineseExcelEncodings() {
        for (charset in listOf(Charsets.UTF_16, Charset.forName("GB18030"))) {
            val file = temp.newFile().apply { writeText("页面\t聊天", charset) }
            assertEquals(listOf("页面", "聊天"), readFileContentPreview(file, "tsv").sheets.single().rows.single())
        }
    }

    @Test fun boundedPrefixNeverPublishesHalfARecord() {
        val cut = delimitedPreview("a,b\n1,\"two", ',', true)
        assertEquals(listOf(listOf("a", "b")), cut.rows)
        assertTrue(cut.partial)
        val many = delimitedPreview("x,".repeat(80) + "\n0".repeat(600), ',', false)
        assertTrue(many.partial)
        assertEquals(PREVIEW_ROWS, many.rows.size)
        assertEquals(PREVIEW_COLUMNS, many.rows.first().size)
        assertTrue(delimitedPreview("a".repeat(5000), ',', false).partial)
    }

    @Test fun wordPreservesRunsParagraphsAndTabsWithoutMarkup() {
        val part = """<w:document xmlns:w="urn:w"><w:p><w:t>甲&amp;乙</w:t><w:tab/><w:t>一</w:t></w:p>
            <w:p><w:t>第二段</w:t></w:p></w:document>"""
        assertEquals("甲&乙\t一\n第二段", archive("docx", "word/document.xml" to part).sections.single().text)
    }

    @Test fun slidesFollowPresentationRelationshipsNotFilenameOrder() {
        val doc = archive("pptx", "ppt/presentation.xml" to
            """<p xmlns:r="urn:r"><sldId id="400" r:id="b"/><sldId id="401" r:id="a"/></p>""",
            "ppt/_rels/presentation.xml.rels" to """<Relationships><Relationship Id="a" Target="slides/slide1.xml"/>
                <Relationship Id="b" Target="slides/slide2.xml"/></Relationships>""",
            "ppt/slides/slide1.xml" to "<p><t>last</t></p>", "ppt/slides/slide2.xml" to "<p><t>first</t></p>")
        assertEquals(listOf("first", "last"), doc.sections.map { it.text })
    }

    @Test fun sheetsResolveRichSharedInlineSparseAndCachedValues() {
        val doc = archive("xlsx", "xl/workbook.xml" to """<sheets xmlns:r="urn:r"><sheet name="甲" r:id="a"/>
            <sheet name="隐藏" state="hidden" r:id="c"/><sheet name="乙" r:id="b"/></sheets>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships><Relationship Id="a" Target="/xl/worksheets/sheet2.xml"/>
                <Relationship Id="b" Target="worksheets/sheet1.xml"/></Relationships>""",
            "xl/sharedStrings.xml" to "<sst><si><r><t>姓</t></r><r><t>名</t></r></si></sst>",
            "xl/worksheets/sheet2.xml" to """<sheet><row r="1"><c r="A1" t="s"><v>0</v></c>
                <c r="C1" t="inlineStr"><is><t>测试</t></is></c></row>
                <row r="3"><c r="B3"><f>1+1</f><v>2</v></c><c r="D3"><f>1+2</f></c></row></sheet>""",
            "xl/worksheets/sheet1.xml" to """<sheet><row><c r="AA1" t="b"><v>1</v></c></row></sheet>""")
        assertEquals(listOf("甲", "乙"), doc.sheets.map { it.name })
        assertEquals(listOf("姓名", "", "测试"), doc.sheets[0].rows[0])
        assertTrue(doc.sheets[0].rows[1].isEmpty())
        assertEquals(listOf("", "2", "", "（公式无缓存值）"), doc.sheets[0].rows[2])
        assertEquals("TRUE", doc.sheets[1].rows.single()[26])
        assertFalse(doc.partial)
    }

    @Test fun archiveListsNamesOnly() {
        val doc = archive("zip", "子目录/一.txt" to "not shown", "二.csv" to "a,b")
        assertEquals(listOf("子目录/一.txt", "二.csv"), doc.sections.map { it.text })
    }

    @Test fun rejectsDtdCorruptAndOversizedParts() {
        for (part in listOf("<!DOCTYPE d><d/>", "<broken>", " ".repeat(4 * 1024 * 1024 + 1))) {
            assertThrows(Exception::class.java) { archive("docx", "word/document.xml" to part) }
        }
    }

    @Test fun structuredFormatsUseNameOnlyAndExcludeApks() {
        fun supports(filename: String) = object : NamedFile { override val name = filename }.structuredPreview
        for (ext in listOf("CSV", "tsv", "docx", "XLSX", "pptx", "Zip")) assertTrue(supports("a.$ext"))
        for (ext in listOf("apk", "html", "doc", "bin")) assertFalse(supports("a.$ext"))
    }
}
