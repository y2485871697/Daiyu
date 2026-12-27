package app.daiyu.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownSourceWindowTest {
    @Test fun delimitersRetainExactUnitsInLongNestedSlices() {
        for (middle in listOf("ab", "🙂")) {
            val trace = MarkdownSourceTrace("a".repeat(60) + middle + "**aa**" + "b".repeat(70))
            val part = trace.slice(trace.lines().single(), 10, 102)
            assertEquals(listOf(62, 63), trace.delimiterPositions(part, 52, 54).toList())
            assertEquals(trace.positions(part).slice(50..53), trace.delimiterPositions(part, 50, 54).toList())
        }
    }

    @Test fun lineOriginsStayExactWhenJoinsFirstBecomeIrregular() {
        for (sep in listOf("\n", "\r\n", "\r")) for (body in listOf("Q", "🙂", "", "文".repeat(41))) {
            val first = "x".repeat(71)
            val source = first + sep + body + sep + "a".repeat(45) + sep
            val trace = MarkdownSourceTrace(source)
            val lines = trace.lines()
            val joined = trace.join(lines)
            val expected = source.indices.filterNot { source[it] == '\r' && source.getOrNull(it + 1) == '\n' }
                .map { if (source[it].isHighSurrogate()) it + 1 else it }
            assertEquals(expected, trace.positions(joined).toList())
            assertEquals(source.length, trace.at(joined, joined.length))
            val part = trace.slice(trace.slice(joined, 4), 5, joined.length - 8)
            assertEquals(expected.subList(9, joined.length - 4), trace.positions(part).toList())
            assertEquals(expected[joined.length - 4], trace.at(part, part.length))
        }
    }

    @Test fun slicesOfLongContinuousTextKeepSourceGaps() {
        val source = "ab".repeat(256)
        val trace = MarkdownSourceTrace(source)
        val line = trace.lines().single()
        val first = trace.slice(line, 20, 90)
        val second = trace.slice(line, 200, 310)
        assertEquals((20..90).toList() + (200 until 310).toList(), trace.positions(trace.join(listOf(first,second))).toList())
        assertEquals(310, trace.at(second, second.length))
        assertEquals((200 until 310).toList(), trace.positions(second).toList())
    }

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

    @Test fun nestedSlicesKeepTheirOwnBoundariesAndEmptyLineIdentities() {
        val trace = MarkdownSourceTrace("xxab🙂cd!\r\n\r\nxxab🙂cd!\r\n")
        val lines = trace.lines()
        val first = trace.slice(trace.slice(lines[0], 1, 8), 1)
        val second = trace.slice(lines[2], 2, 8)
        val empty = trace.slice(first, 2, 2)
        assertEquals(5, trace.at(empty, 0))
        assertEquals(12, trace.at(lines[1], 0))
        assertEquals(24, trace.at(lines[3], 0))
        assertEquals(8, trace.at(first, first.length))
        assertEquals(10, trace.at(trace.slice(lines[0], 2), 7))
        assertEquals(listOf(2, 3, 5, 5, 6, 7, 8, 12, 15, 16, 18, 18, 19, 20),
            trace.positions(trace.join(listOf(first, lines[1], second))).toList())
        assertEquals(listOf(2, 3, 5, 5, 6, 7), trace.positions(first).toList())
    }

    @Test fun borrowedRangesJoinWithoutLeakingAdjacentText() {
        val trace = MarkdownSourceTrace("ab" + "x".repeat(96) + "cd\r\nZ")
        val lines = trace.lines()
        val outer = trace.slice(lines[0], 2, 98)
        val inner = trace.slice(outer, 32)
        assertEquals((34 until 98).toList(), trace.positions(inner).toList())
        assertEquals(98, trace.at(inner, 64))
        assertEquals((34 until 98).toList() + listOf(98, 102),
            trace.positions(trace.join(listOf(inner, lines[1]))).toList())
        val table = "left|right\n---|---\n| \t |　abc　|\n"
        val doc = MarkdownParser.parseDocument(table)
        val row = (doc.blocks.single() as MarkdownBlock.Table).rows.single()
        assertTrue(row.first().isEmpty())
        assertEquals(listOf(MarkdownInline.Text("abc")), row.last())
        val at = table.indexOf("abc")
        val cropped = doc.window(at, at + 1).single() as MarkdownBlock.Table
        assertEquals(listOf(MarkdownInline.Text("a")), cropped.rows.single().last())
    }
}
