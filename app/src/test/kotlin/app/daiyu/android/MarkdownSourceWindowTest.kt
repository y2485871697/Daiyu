package app.daiyu.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownSourceWindowTest {
    @Test fun oneLateRuleReadsOnlyItsGroup() {
        val count = 1024
        var reads = 0
        val blocks = object : AbstractList<MarkdownBlock>() {
            override val size = count
            override fun get(index: Int): MarkdownBlock {
                reads++
                return MarkdownBlock.Rule
            }
        }
        val source = "***\n".repeat(count)
        val trace = MarkdownSourceTrace(source)
        trace.lines().take(count).forEachIndexed { index, line ->
            trace.rootBlock(index, line)
            trace.rule(line)
        }
        val doc = trace.document(blocks)
        assertEquals(listOf(MarkdownBlock.Rule), doc.window(source.length - 4, source.length - 3))
        assertTrue("visited $reads blocks", reads in 1..8)
    }

    @Test fun skippingGroupsPreservesNestedRuleAndHardBreakCursorsAtEveryCut() {
        val prefix = "> 甲  \r\n> 乙\r\n>\r\n> ***\r\n\r\n".repeat(19)
        val body = "🙂**粗体** &amp;  \r\n下一行\r\n\r\n***\r\n\r\n- a\\\nb\n- b\n\n> ***\n\n> x  \n> y\n\n" +
            "```kt\nx🙂\ny\n```\n\nA|B\n-|-\na|b\n\n[链接](https://example.test)\n\n末尾"
        val source = prefix + body
        for (streaming in listOf(false, true)) {
            val doc = MarkdownParser.parseDocument(source, streaming)
            val local = MarkdownParser.parseDocument(body, streaming)
            assertSame(doc.blocks, doc.window(0, source.length))
            for (cut in 0..body.length) {
                val at = prefix.length + cut
                assertTrue(doc.window(at, at).isEmpty())
                for (end in listOf(minOf(cut + 1, body.length), minOf(cut + 17, body.length))) {
                    assertEquals("cut=$cut end=$end streaming=$streaming", local.window(cut, end),
                        doc.window(at, prefix.length + end))
                }
            }
        }
    }

    @Test fun groupBoundariesOwnExactUnitsAndPendingTablesEmitNothing() {
        val part = "🙂a  \r\nb\r\n\r\n***\r\n\r\n"
        val text = part.repeat(32)
        val source = text + "A|B\n--|"
        val doc = MarkdownParser.parseDocument(source, streaming = true)
        for (index in 0 until 32) {
            val start = index * part.length
            assertTrue(doc.window(start, start + 1).isEmpty())
            assertEquals(MarkdownParser.parse("🙂"), doc.window(start + 1, start + 2))
            assertEquals(MarkdownParser.parse(part), doc.window(start, start + part.length))
            if (index > 0) assertEquals(listOf(MarkdownBlock.Rule) + MarkdownParser.parse("🙂"),
                doc.window(start - 7, start + 2))
        }
        assertTrue(doc.window(text.length, source.length).isEmpty())
    }
}
